@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.api.BalancedDeliveryUrls
import com.zxhhyj.starmusic.api.CodeSender
import com.zxhhyj.starmusic.api.SignedDeliveryUrls
import com.zxhhyj.starmusic.api.StreamTicketCodec
import com.zxhhyj.starmusic.api.authModule
import com.zxhhyj.starmusic.api.libraryExtrasModule
import com.zxhhyj.starmusic.api.libraryModule
import com.zxhhyj.starmusic.api.mediaGrantModule
import com.zxhhyj.starmusic.api.streamModule
import com.zxhhyj.starmusic.api.transferModule
import com.zxhhyj.starmusic.api.uploadModule
import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.Pbkdf2PasswordHasher
import com.zxhhyj.starmusic.auth.SecureRandomSource
import com.zxhhyj.starmusic.billing.Entitlements
import com.zxhhyj.starmusic.library.AudioProbe
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.MediaNode
import com.zxhhyj.starmusic.library.ObjectCatalog
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.library.toEntitlementPlan
import com.zxhhyj.starmusic.maintenance.ObjectLister
import com.zxhhyj.starmusic.maintenance.ObjectStorage
import com.zxhhyj.starmusic.maintenance.StoredObject
import com.zxhhyj.starmusic.storage.ObjectPayload
import com.zxhhyj.starmusic.storage.ObjectReader
import com.zxhhyj.starmusic.storage.ObjectWriteSizeMismatch
import com.zxhhyj.starmusic.storage.ObjectWriter
import io.ktor.server.application.Application
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** SDK 集成测试使用实际服务端模块，仅替换邮件、对象存储和原生标签读取。 */
internal class CloudTestServer(private val origin: String, private val now: () -> Long) {
    private val accessTokenSecret = UUID.randomUUID().toString()
    val codes = ConcurrentHashMap<String, String>()
    val objects = TestObjects()
    val node = MediaNode("it-" + UUID.randomUUID(), origin, 1_000_000L)
    val tickets = StreamTicketCodec(UUID.randomUUID().toString())

    private fun auth(db: ServerDatabase) = AuthService(
        users = PgUserRepository(db.storm),
        sessions = PgSessionRepository(db.storm),
        codes = PgCodeRepository(db.storm),
        devices = PgDeviceRepository(db.storm),
        hasher = Pbkdf2PasswordHasher(iterations = 10_000),
        clock = object : Clock { override fun nowMillis() = now() },
        random = SecureRandomSource,
        config = AuthConfig(accessTokenSecret = accessTokenSecret),
    )

    fun install(app: Application, db: ServerDatabase, nodes: PgMediaNodeRegistry) = with(app) {
        val auth = auth(db)
        val tracks = PgTrackRepository(db.storm, db.postgres)
        val quotas = PgUserQuotaRepository(db.storm)
        val plans = PgPlanRepository(db.storm)
        val library = LibraryService(tracks, quotas, plans)
        val delivery = SignedDeliveryUrls(origin, tickets)
        val transfer = TransferService(
            tracks, PgUploadRepository(db.storm, db.postgres), quotas, plans, objects, delivery,
            entitlements = { Entitlements(plans.plans().map { it.toEntitlementPlan() }) },
            nowMillis = now,
        )
        authModule(auth, codeSender = CodeSender { email, _, code -> codes[email] = code })
        libraryModule(library, auth, now, { DAY }, trackCoverUrl = transfer::coverUrl)
        libraryExtrasModule(library, auth, now, { UUID.randomUUID().toString() }, trackCoverUrl = transfer::coverUrl)
        transferModule(transfer, auth, { DAY }, BalancedDeliveryUrls(nodes, tickets, delivery))
        mediaGrantModule(auth, nodes)
        uploadModule(
            transfer, auth::authenticate, objects, quotas, now, { DAY },
            newId = { "trk_" + UUID.randomUUID() },
            mediaNode = node, nodes = nodes, corsOrigin = origin,
            readTags = { key -> AudioProbe.probe(objects.bytes.getValue(key)) },
        )
        streamModule(tickets, tracks, quotas, objects, { DAY }, now, nodeId = node.id, corsOrigin = origin)
    }

    class TestObjects : ObjectCatalog, ObjectWriter, ObjectReader, ObjectStorage, ObjectLister {
        val bytes = ConcurrentHashMap<String, ByteArray>()

        override suspend fun put(
            objectKey: String, sizeBytes: Long, channel: ByteReadChannel, contentType: String?, onBytesRead: (Long) -> Unit,
        ) {
            // Match CosObjectWriter: count chunks even if the client disconnects before EOF.
            val data = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = channel.readAvailable(buffer, 0, buffer.size)
                if (count < 0) break
                if (count == 0) continue
                onBytesRead(count.toLong())
                if (data.size().toLong() + count > sizeBytes) throw ObjectWriteSizeMismatch()
                data.write(buffer, 0, count)
            }
            if (data.size().toLong() != sizeBytes) throw ObjectWriteSizeMismatch()
            bytes[objectKey] = data.toByteArray()
        }

        override suspend fun open(objectKey: String, rangeHeader: String?): ObjectPayload? {
            val data = bytes[objectKey] ?: return null
            val range = rangeHeader?.let {
                val (start, end) = it.removePrefix("bytes=").split("-")
                start.toInt()..(end.toIntOrNull() ?: data.lastIndex).coerceAtMost(data.lastIndex)
            }
            val body = range?.let { data.sliceArray(it) } ?: data
            return ObjectPayload(
                status = if (range == null) 200 else 206,
                contentLength = body.size.toLong(),
                contentType = if (objectKey.endsWith(".cover")) "image/png" else "audio/flac",
                contentRange = range?.let { "bytes ${it.first}-${it.last}/${data.size}" },
                acceptRanges = "bytes", etag = null, channel = ByteReadChannel(body),
            )
        }

        override suspend fun stat(objectKey: String) = bytes[objectKey]?.size?.toLong()
        override suspend fun delete(objectKey: String): Boolean {
            // COS also treats 404 as success when an interrupted upload never wrote an object.
            bytes.remove(objectKey)
            return true
        }

        override suspend fun delete(keys: List<String>) = keys.filterNot { delete(it) }.toSet()
        override suspend fun list(prefix: String) =
            bytes.filterKeys { it.startsWith(prefix) }.map { StoredObject(it.key, it.value.size.toLong()) }
    }

    companion object {
        const val DAY = "2026-01-01"
    }
}
