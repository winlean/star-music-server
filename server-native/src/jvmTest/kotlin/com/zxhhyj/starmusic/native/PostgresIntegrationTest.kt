@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.UserRecord
import com.zxhhyj.starmusic.library.AudioFormat
import com.zxhhyj.starmusic.library.AudioTags
import com.zxhhyj.starmusic.library.DeliveryGrant
import com.zxhhyj.starmusic.library.DeliveryUrlFactory
import com.zxhhyj.starmusic.library.ObjectCatalog
import com.zxhhyj.starmusic.library.ProbedAudio
import com.zxhhyj.starmusic.library.Track
import com.zxhhyj.starmusic.library.TrackCursor
import com.zxhhyj.starmusic.library.TransferError
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.library.Upload
import com.zxhhyj.starmusic.maintenance.LoggingObjectLister
import com.zxhhyj.starmusic.maintenance.LoggingObjectStorage
import com.zxhhyj.starmusic.maintenance.MaintenanceService
import com.zxhhyj.starmusic.maintenance.ReconcileService
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.error.UniqueConstraintViolation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * PostgreSQL 集成测试：连真实库，验证上传回读（1A）与同毫秒分页（1B）。
 *
 * 不依赖 Native 工具链：仓储代码在 `commonMain`，与生产共用同一套 Storm DSL / sqlx4k 驱动，
 * SQL 映射在 JVM 与 Native 上完全一致。
 *
 * 运行方式（库需先跑过 `docs/db/schema.sql`）：
 * ```
 * STAR_TEST_DATABASE_URL=postgresql://starmusic@127.0.0.1:55432/starmusic_test \
 *   ./gradlew :server-native:jvmTest
 * ```
 */
class PostgresIntegrationTest {

    private val url: String? = System.getenv("STAR_TEST_DATABASE_URL")
    private val dbUser: String = System.getenv("STAR_TEST_DATABASE_USER") ?: "starmusic"
    private val dbPassword: String = System.getenv("STAR_TEST_DATABASE_PASSWORD") ?: ""

    /** 每次都新开连接：回读必须来自数据库，而不是内存里那个 Track 对象。 */
    private fun connect(): ServerDatabase = openDatabase(url!!, dbUser, dbPassword, "migrate")

    private fun newUserId(prefix: String): String =
        "u_test_${prefix}_${Random.nextLong().toULong().toString(16)}"

    private suspend fun createUser(db: ServerDatabase, userId: String, now: Long) {
        val created = PgUserRepository(db.storm).insert(
            UserRecord(
                id = userId,
                email = "$userId@test.local",
                passwordHash = "test-hash",
                createdAt = now,
            ),
        )
        assertTrue(created, "测试用户应创建成功")
    }

    private suspend fun cleanup(db: ServerDatabase, userId: String) {
        for (sql in listOf(
            "DELETE FROM t_track WHERE user_id = ?",
            "DELETE FROM t_upload WHERE user_id = ?",
            "DELETE FROM t_usage_daily WHERE user_id = ?",
            "DELETE FROM t_session WHERE user_id = ?",
            "DELETE FROM t_identity WHERE user_id = ?",
            "DELETE FROM t_user WHERE id = ?",
        )) {
            db.storm.execSQL(sql, listOf(userId))
        }
    }

    private fun fakeService(
        db: ServerDatabase,
        sizeBytes: Long,
        tags: AudioTags?,
        now: Long,
        uploadTtlSeconds: Long = 15 * 60,
        orphanObject: suspend (String, String, String) -> Unit = { _, _, _ -> },
    ): TransferService = TransferService(
        tracks = PgTrackRepository(db.storm, db.postgres),
        uploads = PgUploadRepository(db.storm, db.postgres),
        quotas = PgUserQuotaRepository(db.storm),
        plans = PgPlanRepository(db.storm),
        catalog = object : ObjectCatalog {
            override suspend fun stat(objectKey: String): Long = sizeBytes
        },
        delivery = DeliveryUrlFactory { grant: DeliveryGrant -> "http://test.invalid/${grant.trackId}" },
        nowMillis = { now },
        uploadTtlSeconds = uploadTtlSeconds,
        orphanObject = orphanObject,
    )

    @Test
    fun `upload keeps parsed tags and reads back from a new connection`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_000_000L
        val size = 4_321L
        val userId = newUserId("tags")
        val tags = AudioTags(
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            coverBytes = byteArrayOf(0x01, 0x02),
            coverMime = "image/jpeg",
            durationMs = 269_000L,
            lyrics = "[00:01.00]故事的小黄花",
        )
        val db = connect()
        try {
            createUser(db, userId, now)
            val service = fakeService(db, size, tags, now)
            val written = service.relayUpload(
                userId = userId,
                sizeBytes = size,
                now = now,
                newId = { "trk_tags_$userId" },
                writeObject = { },
                deleteObject = { true },
                readTags = { ProbedAudio(AudioFormat.MP3, tags) },
                declaredMime = "audio/mpeg",
                writeCover = { upload, _ -> "cover/${upload.id}" },
            )
            assertEquals("晴天", written.title)
            assertEquals("cover/trk_tags_$userId", written.coverKey)

            // 新连接回读：证明标签真的落库，而不是响应里那个内存对象。
            val rereadDb = connect()
            try {
                val tracks = PgTrackRepository(rereadDb.storm, rereadDb.postgres)
                val read = assertNotNull(tracks.find(userId, written.id), "重连后应能查到刚上传的曲目")
                assertEquals("晴天", read.title)
                assertEquals("周杰伦", read.artist)
                assertEquals("叶惠美", read.album)
                assertEquals(269_000, read.durationMs)
                assertEquals(size, read.sizeBytes)
                assertEquals("audio/mpeg", read.mime)
                assertEquals(now, read.createdAt)
                assertEquals("cover/${written.id}", read.coverKey)
                assertEquals("[00:01.00]故事的小黄花", read.lyrics)

                // 列表投影不返回歌词全文，但元数据必须齐全。
                val listed = tracks.page(userId, null, 10)
                assertEquals(1, listed.size)
                assertEquals("晴天", listed.single().title)
                assertNull(listed.single().lyrics)

                // 搜索走标题 / 艺人 / 专辑，中文必须命中。
                assertEquals(written.id, tracks.search(userId, "周杰伦", 10).single().id)
                assertEquals(written.id, tracks.search(userId, "晴天", 10).single().id)
                assertEquals(written.id, tracks.search(userId, "叶惠美", 10).single().id)
            } finally {
                rereadDb.storm.close()
            }
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `upload without optional tags stores nulls instead of empty strings`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_100_000L
        val userId = newUserId("notags")
        val db = connect()
        try {
            createUser(db, userId, now)
            val service = fakeService(db, 1_000L, null, now)
            val written = service.relayUpload(
                userId = userId,
                sizeBytes = 1_000L,
                now = now,
                newId = { "trk_notags_$userId" },
                writeObject = { },
                deleteObject = { true },
                readTags = { ProbedAudio(AudioFormat.FLAC, null) },
                declaredMime = "audio/flac",
                writeCover = { _, _ -> null },
            )
            val rereadDb = connect()
            try {
                val read = assertNotNull(
                    PgTrackRepository(rereadDb.storm, rereadDb.postgres).find(userId, written.id),
                )
                assertNull(read.title)
                assertNull(read.artist)
                assertNull(read.album)
                assertNull(read.durationMs)
                assertNull(read.lyrics)
                assertNull(read.coverKey)
                assertEquals("audio/flac", read.mime)
            } finally {
                rereadDb.storm.close()
            }
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `composite cursor visits every same-millisecond track exactly once`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val createdAt = 1_760_000_200_000L
        val userId = newUserId("page")
        val total = 205
        val db = connect()
        try {
            createUser(db, userId, createdAt)
            val tracks = PgTrackRepository(db.storm, db.postgres)
            val ids = (1..total).map { n -> "trk_page_${n.toString().padStart(3, '0')}_$userId" }
            for ((index, id) in ids.withIndex()) {
                tracks.insert(
                    Track(
                        id = id,
                        userId = userId,
                        objectKey = "u/$userId/$id",
                        title = "曲目 ${index + 1}",
                        artist = "测试艺人",
                        album = "同毫秒专辑",
                        durationMs = 1_000,
                        sizeBytes = 100,
                        // 全部同一个 created_at：这是复现旧实现漏行的关键条件。
                        createdAt = createdAt,
                        mime = "audio/mpeg",
                    ),
                )
            }

            suspend fun traverse(pageSize: Int): List<String> {
                val seen = mutableListOf<String>()
                var cursor: TrackCursor? = null
                while (true) {
                    val rows = tracks.page(userId, cursor, pageSize)
                    if (rows.isEmpty()) break
                    assertTrue(rows.size <= pageSize)
                    seen += rows.map { it.id }
                    cursor = TrackCursor(rows.last().createdAt, rows.last().id)
                }
                return seen
            }

            for (pageSize in listOf(1, 50, 200)) {
                val seen = traverse(pageSize)
                assertEquals(total, seen.size, "pageSize=$pageSize 应遍历全部 $total 条")
                assertEquals(total, seen.toSet().size, "pageSize=$pageSize 不应重复")
                assertEquals(ids.toSet(), seen.toSet(), "pageSize=$pageSize 不应漏行")
            }

            // 翻页期间插入更新的曲目：不应让旧游标重复返回第一页的行。
            val firstPage = tracks.page(userId, null, 10)
            val newer = Track(
                id = "trk_page_newer_$userId",
                userId = userId,
                objectKey = "u/$userId/newer",
                title = "翻页期间新增",
                artist = null,
                album = null,
                durationMs = null,
                sizeBytes = 100,
                mime = "audio/mpeg",
                createdAt = createdAt + 1,
            )
            tracks.insert(newer)
            val rest = mutableListOf<Track>()
            var cursor: TrackCursor? = TrackCursor(firstPage.last().createdAt, firstPage.last().id)
            while (true) {
                val rows = tracks.page(userId, cursor, 10)
                if (rows.isEmpty()) break
                rest += rows
                cursor = TrackCursor(rows.last().createdAt, rows.last().id)
            }
            val restIds = rest.map { it.id }
            assertEquals(total - 10, restIds.size)
            assertTrue(firstPage.map { it.id }.none { it in restIds }, "续页不应重复第一页")
            assertTrue(newer.id !in restIds, "游标之后的新歌不属于这一轮分页")

            // 搜索必须能到达最后一条（旧实现会在同毫秒边界丢记录）。
            val last = ids.last()
            assertEquals(last, tracks.search(userId, "曲目 $total", 10).single().id)
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `failed object write releases reservation and leaves no visible track`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_300_000L
        val userId = newUserId("failwrite")
        val db = connect()
        try {
            createUser(db, userId, now)
            val service = fakeService(db, 500L, null, now)
            assertFailsWith<IllegalStateException> {
                service.relayUpload(
                    userId = userId,
                    sizeBytes = 500L,
                    now = now,
                    newId = { "trk_failwrite_$userId" },
                    writeObject = { throw IllegalStateException("storage down") },
                    deleteObject = { true },
                    declaredMime = "audio/mpeg",
                )
            }
            val quotas = PgUserQuotaRepository(db.storm)
            assertEquals(0L, quotas.quota(userId).pendingBytes, "失败后预占必须释放")
            assertEquals(0L, quotas.quota(userId).usedBytes, "失败的上传不能计入已用")
            assertNull(PgTrackRepository(db.storm, db.postgres).find(userId, "trk_failwrite_$userId"))
            assertEquals(0, uploadRows(db, userId), "取消且回收成功的占位行必须删除")
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `cover write failure still saves the track without a cover`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_400_000L
        val userId = newUserId("nocover")
        val db = connect()
        try {
            createUser(db, userId, now)
            val tags = AudioTags(
                title = "有封面",
                coverBytes = byteArrayOf(0x09),
                coverMime = "image/png",
            )
            val service = fakeService(db, 700L, tags, now)
            val track = service.relayUpload(
                userId = userId,
                sizeBytes = 700L,
                now = now,
                newId = { "trk_nocover_$userId" },
                writeObject = { },
                deleteObject = { true },
                readTags = { ProbedAudio(AudioFormat.MP3, tags) },
                declaredMime = "audio/mpeg",
                writeCover = { _, _ -> throw IllegalStateException("cover store down") },
            )
            assertNull(track.coverKey)
            val read = assertNotNull(
                PgTrackRepository(db.storm, db.postgres).find(userId, track.id),
                "封面失败不应否决已完成的曲目",
            )
            assertEquals("有封面", read.title)
            assertNull(read.coverKey)
            assertEquals(700L, PgUserQuotaRepository(db.storm).quota(userId).usedBytes)
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `size mismatch aborts before commit and releases reservation`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_500_000L
        val userId = newUserId("mismatch")
        val db = connect()
        try {
            createUser(db, userId, now)
            // 声明 100 字节，存储里实际 999 字节：必须中止，不能按声明值入库。
            val service = TransferService(
                tracks = PgTrackRepository(db.storm, db.postgres),
                uploads = PgUploadRepository(db.storm, db.postgres),
                quotas = PgUserQuotaRepository(db.storm),
                plans = PgPlanRepository(db.storm),
                catalog = object : ObjectCatalog {
                    override suspend fun stat(objectKey: String): Long = 999L
                },
                delivery = DeliveryUrlFactory { "http://test.invalid" },
                nowMillis = { now },
            )
            assertFailsWith<TransferError.SizeMismatch> {
                service.relayUpload(
                    userId = userId,
                    sizeBytes = 100L,
                    now = now,
                    newId = { "trk_mismatch_$userId" },
                    writeObject = { },
                    deleteObject = { true },
                    declaredMime = "audio/mpeg",
                )
            }
            assertEquals(0L, PgUserQuotaRepository(db.storm).quota(userId).pendingBytes)
            assertNull(PgTrackRepository(db.storm, db.postgres).find(userId, "trk_mismatch_$userId"))
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `completing the same upload twice meters the original size only once`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_600_000L
        val userId = newUserId("dedupe")
        val db = connect()
        try {
            createUser(db, userId, now)
            val uploads = PgUploadRepository(db.storm, db.postgres)
            val quotas = PgUserQuotaRepository(db.storm)
            val upload = Upload(
                id = "up_dedupe_$userId",
                userId = userId,
                objectKey = "u/$userId/up_dedupe",
                sizeBytes = 900L,
                expiresAt = now + 60_000,
                createdAt = now,
            )
            uploads.reserve(upload, false, Long.MAX_VALUE)
            assertEquals(900L, quotas.quota(userId).pendingBytes)

            val track = Track(
                id = "trk_dedupe_$userId",
                userId = userId,
                objectKey = upload.objectKey,
                title = "只结算一次",
                artist = null,
                album = null,
                durationMs = null,
                sizeBytes = 900L,
                mime = "audio/mpeg",
                createdAt = now,
            )
            assertTrue(uploads.complete(upload, track, now + 1), "首次完成应成功")
            // 回包丢失后客户端重试：只能命中一次，不能重复计量。
            assertTrue(!uploads.complete(upload, track, now + 2), "同一上传不能二次结算")
            val quota = quotas.quota(userId)
            assertEquals(900L, quota.usedBytes)
            assertEquals(0L, quota.pendingBytes)
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `new account gets current free plan quota and plan edits do not rewrite existing users`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_700_000L
        val firstUser = newUserId("quota1")
        val secondUser = newUserId("quota2")
        val db = connect()
        try {
            val plans = PgPlanRepository(db.storm)
            val free = assertNotNull(
                plans.plans().firstOrNull { it.code == "free" },
                "测试库需要 t_plan.free 种子数据",
            )
            val quotas = PgUserQuotaRepository(db.storm)

            createUser(db, firstUser, now)
            assertEquals(
                free.quotaBytes,
                quotas.quota(firstUser).quotaBytes,
                "新账号容量必须等于当前 free 套餐，而不是列默认值",
            )

            // 改免费档后：新注册跟着变，已有账号不被批量改写。
            val raised = free.copy(quotaBytes = free.quotaBytes + 512L * 1024 * 1024)
            try {
                assertTrue(plans.updatePlan(raised), "免费档应可更新")
                createUser(db, secondUser, now)
                assertEquals(raised.quotaBytes, quotas.quota(secondUser).quotaBytes)
                assertEquals(free.quotaBytes, quotas.quota(firstUser).quotaBytes, "历史账号容量不应被改写")
            } finally {
                plans.updatePlan(free)
            }
        } finally {
            cleanup(db, firstUser)
            cleanup(db, secondUser)
            db.storm.close()
        }
    }

    @Test
    fun `tag parsing failure falls back to file name and still commits`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_800_000L
        val userId = newUserId("tagsfail")
        val db = connect()
        try {
            createUser(db, userId, now)
            val service = fakeService(db, 300L, null, now)
            val track = service.relayUpload(
                userId = userId,
                sizeBytes = 300L,
                now = now,
                newId = { "trk_tagsfail_$userId" },
                writeObject = { },
                deleteObject = { true },
                readTags = { throw IllegalStateException("taglib exploded") },
                fallbackTitle = "兜底文件名",
                declaredMime = "audio/mpeg",
            )
            assertEquals("兜底文件名", track.title)
            val read = assertNotNull(PgTrackRepository(db.storm, db.postgres).find(userId, track.id))
            assertEquals("兜底文件名", read.title)
            assertEquals(300L, PgUserQuotaRepository(db.storm).quota(userId).usedBytes)
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `concurrent reservations cannot oversell the same quota`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_000_900_000L
        val userId = newUserId("concurrent")
        val db = connect()
        // 第二条独立连接：只有真并发（不同连接、同时提交）才能证明条件 UPDATE 不超卖。
        val other = connect()
        try {
            createUser(db, userId, now)
            db.storm.execSQL("UPDATE t_user SET quota_bytes = 100 WHERE id = ?", listOf(userId))
            val first = PgUserQuotaRepository(db.storm)
            val second = PgUserQuotaRepository(other.storm)
            coroutineScope {
                val a = async(Dispatchers.IO) { first.reserve(userId, 60) }
                val b = async(Dispatchers.IO) { second.reserve(userId, 60) }
                val results = listOf(a.await(), b.await())
                assertEquals(1, results.count { it }, "100 字节额度下两笔 60 字节只能成一笔：$results")
            }
            val quota = first.quota(userId)
            assertEquals(60L, quota.pendingBytes, "只有成功那笔进入预占")
            assertEquals(0L, quota.usedBytes)
            first.releasePending(userId, 60)
            assertEquals(0L, first.quota(userId).pendingBytes)
        } finally {
            cleanup(db, userId)
            db.storm.close()
            other.storm.close()
        }
    }

    @Test
    fun `global capacity limit rejects reservation without touching quotas`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_001_000_000L
        val userId = newUserId("capacity")
        val db = connect()
        try {
            createUser(db, userId, now)
            val uploads = PgUploadRepository(db.storm, db.postgres)
            val upload = Upload(
                id = "up_capacity_$userId",
                userId = userId,
                objectKey = "u/$userId/up_capacity",
                sizeBytes = 1_000L,
                expiresAt = now + 60_000,
                createdAt = now,
            )
            // 全站只剩 999 字节：必须拒绝，不能只靠单用户额度。
            val exhausted = runCatching { uploads.reserve(upload, false, totalCapacityBytes = 999L) }
            assertEquals(TransferError.CapacityExhausted, exhausted.exceptionOrNull())
            assertEquals(0L, PgUserQuotaRepository(db.storm).quota(userId).pendingBytes)
            assertEquals(0, uploadRows(db, userId))
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `failed commit removes the cover object written before completion`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_001_100_000L
        val userId = newUserId("orphancover")
        val db = connect()
        try {
            createUser(db, userId, now)
            val deleted = mutableListOf<String>()
            // TTL 设为 0：complete 的 `expires_at > now` 不成立，模拟「对象与封面都写好了但提交失败」。
            val service = fakeService(
                db = db,
                sizeBytes = 800L,
                tags = AudioTags(title = "带封面", coverBytes = byteArrayOf(1), coverMime = "image/png"),
                now = now,
                uploadTtlSeconds = 0,
            )
            assertFailsWith<TransferError.UploadNotFound> {
                service.relayUpload(
                    userId = userId,
                    sizeBytes = 800L,
                    now = now,
                    newId = { "trk_orphancover_$userId" },
                    writeObject = { },
                    deleteObject = { key -> deleted += key; true },
                    readTags = { ProbedAudio(AudioFormat.MP3, AudioTags(title = "带封面", coverBytes = byteArrayOf(1))) },
                    declaredMime = "audio/mpeg",
                    writeCover = { upload, _ -> "cover/${upload.id}" },
                )
            }
            assertTrue(deleted.any { it.startsWith("u/$userId/") }, "原件对象应被回收：$deleted")
            assertTrue("cover/trk_orphancover_$userId" in deleted, "封面对象也应被回收：$deleted")
            assertNull(PgTrackRepository(db.storm, db.postgres).find(userId, "trk_orphancover_$userId"))
            assertEquals(0L, PgUserQuotaRepository(db.storm).quota(userId).pendingBytes)
            assertEquals(0, uploadRows(db, userId))
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `constraint failure inside complete rolls back the whole transaction`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_001_200_000L
        val userId = newUserId("rollback")
        val db = connect()
        try {
            createUser(db, userId, now)
            val tracks = PgTrackRepository(db.storm, db.postgres)
            val uploads = PgUploadRepository(db.storm, db.postgres)
            val quotas = PgUserQuotaRepository(db.storm)
            val existing = Track(
                id = "trk_existing_$userId",
                userId = userId,
                objectKey = "u/$userId/existing",
                title = "已存在",
                artist = null,
                album = null,
                durationMs = null,
                sizeBytes = 100,
                mime = "audio/mpeg",
                createdAt = now,
            )
            tracks.insert(existing)
            val upload = Upload(
                id = "up_rollback_$userId",
                userId = userId,
                objectKey = "u/$userId/up_rollback",
                sizeBytes = 500,
                expiresAt = now + 60_000,
                createdAt = now,
            )
            uploads.reserve(upload, false, Long.MAX_VALUE)
            assertEquals(500L, quotas.quota(userId).pendingBytes)

            // 主键冲突发生在事务中间：曲目插入、配额结算、状态置 done 必须整体回滚。
            assertFailsWith<UniqueConstraintViolation> {
                uploads.complete(upload, existing.copy(objectKey = upload.objectKey), now + 1)
            }
            val quota = quotas.quota(userId)
            assertEquals(500L, quota.pendingBytes, "回滚后预占不能被结算")
            assertEquals(0L, quota.usedBytes)
            assertEquals(1, uploadRows(db, userId), "占位行仍应保持 pending，便于重试或清理")

            // 清理：取消并回收，避免影响同一用户的后续用例。
            assertTrue(uploads.cancel(upload))
            assertTrue(uploads.releaseCancelled(upload))
            assertEquals(0L, quotas.quota(userId).pendingBytes)
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }

    @Test
    fun `worker without object storage keeps used bytes and database rows`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_001_300_000L
        val day = 24L * 60 * 60 * 1000
        val userId = newUserId("nostorage")
        val db = connect()
        try {
            createUser(db, userId, now)
            // 复现事故现场：用户已用 1 MiB，另有一条软删曲目和一条过期 pending 上传。
            db.storm.execSQL("UPDATE t_user SET used_bytes = 1048576 WHERE id = ?", listOf(userId))
            db.storm.execSQL(
                """
                INSERT INTO t_track (id, user_id, object_key, title, size_bytes, mime, created_at, deleted_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                listOf("trk_nostorage_$userId", userId, "u/$userId/trk_nostorage", "旧歌", 1048576L, "audio/mpeg", now - 30 * day, now - 8 * day),
            )
            db.storm.execSQL(
                """
                INSERT INTO t_upload (id, user_id, object_key, size_bytes, status, expires_at, created_at)
                VALUES (?, ?, ?, ?, 'pending', ?, ?)
                """.trimIndent(),
                listOf("up_nostorage_$userId", userId, "u/$userId/up_nostorage", 100L, now - day, now - 2 * day),
            )

            val repo = PgMaintenanceRepository(db.storm)
            val maintenance = MaintenanceService(repo, LoggingObjectStorage())
            // 没有 COS：对象删除全部失败，因此不允许删任何数据库行。
            val tracks = maintenance.purgeDeletedTracks(now)
            assertEquals(0, tracks.rowsDeleted)
            assertEquals(1, tracks.objectsFailed)
            val uploads = maintenance.purgeStaleUploads(now)
            assertEquals(0, uploads.rowsDeleted)

            val trackRows = db.postgres
                .fetchAll(
                    io.github.smyrgeorge.sqlx4k.Statement.create("SELECT count(*) AS c FROM t_track WHERE id = ?")
                        .also { st -> st.bind(0, "trk_nostorage_$userId") },
                ).getOrThrow().rows
            assertEquals("1", trackRows.single().get(0).asString())

            // 对账必须直接失败，不能把 1048576 归零。
            assertFailsWith<IllegalStateException> {
                ReconcileService(repo, LoggingObjectLister()).reconcileUser(userId)
            }
            assertEquals(1_048_576L, PgUserQuotaRepository(db.storm).quota(userId).usedBytes)
        } finally {
            db.storm.execSQL("DELETE FROM t_upload WHERE user_id = ?", listOf(userId))
            cleanup(db, userId)
            db.storm.close()
        }
    }

    private suspend fun uploadRows(db: ServerDatabase, userId: String): Int =
        db.storm.form(UploadTable)
            .select(UploadTable.id)
            .where { UploadTable.userId eq userId }
            .toList()
            .size

    @Test
    fun `cover delete failure is queued and reclaimed by the worker`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val now = 1_760_001_400_000L
        val userId = newUserId("gccover")
        val db = connect()
        try {
            createUser(db, userId, now)
            val gc = PgObjectGcRepository(db.storm)
            val service = fakeService(
                db = db,
                sizeBytes = 600L,
                tags = AudioTags(title = "封面删不掉", coverBytes = byteArrayOf(1)),
                now = now,
                uploadTtlSeconds = 0,
                orphanObject = { key, owner, reason -> gc.enqueue(key, owner, reason, now) },
            )
            // 封面删除失败：必须落 GC 队列，而不是静默丢掉。
            assertFailsWith<TransferError.UploadNotFound> {
                service.relayUpload(
                    userId = userId,
                    sizeBytes = 600L,
                    now = now,
                    newId = { "trk_gccover_$userId" },
                    writeObject = { },
                    deleteObject = { key -> !key.startsWith("cover/") },
                    readTags = { ProbedAudio(AudioFormat.MP3, AudioTags(title = "封面删不掉", coverBytes = byteArrayOf(1))) },
                    declaredMime = "audio/mpeg",
                    writeCover = { upload, _ -> "cover/${upload.id}" },
                )
            }
            val queued = gc.due(10)
            assertEquals(listOf("cover/trk_gccover_$userId"), queued.map { it.key })

            // worker 下一轮用可用的存储重试：删成功后队列清空。
            val maintenance = com.zxhhyj.starmusic.maintenance.MaintenanceService(
                repository = PgMaintenanceRepository(db.storm),
                storage = object : com.zxhhyj.starmusic.maintenance.ObjectStorage {
                    override suspend fun delete(keys: List<String>): Set<String> = emptySet()
                },
            )
            val report = maintenance.purgeOrphanObjects(gc)
            assertEquals(1, report.deleted)
            assertTrue(gc.due(10).isEmpty(), "回收成功后队列必须清空")
        } finally {
            cleanup(db, userId)
            db.storm.close()
        }
    }
}
