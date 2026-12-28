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
import com.zxhhyj.starmusic.storage.ObjectWriter
import io.ktor.server.application.Application
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readRemaining
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.io.readByteArray

/** SDK 和 Android 模拟器共用相同的服务端模块，仅替换邮件、对象存储和原生标签读取。 */
internal class CloudTestServer(private val origin: String) {
    val codes = ConcurrentHashMap<String, String>()
    val objects = TestObjects()
    val node = MediaNode("it-" + UUID.randomUUID(), origin, 1_000_000L)
    val tickets = StreamTicketCodec(UUID.randomUUID().toString())

    fun auth(db: ServerDatabase) = AuthService(
        users = PgUserRepository(db.storm),
        sessions = PgSessionRepository(db.storm),
        codes = PgCodeRepository(db.storm),
        devices = PgDeviceRepository(db.storm),
        hasher = Pbkdf2PasswordHasher(iterations = 10_000),
        clock = object : Clock { override fun nowMillis() = epochMillis() },
        random = SecureRandomSource,
        config = AuthConfig(accessTokenSecret = UUID.randomUUID().toString()),
    )

    fun install(app: Application, db: ServerDatabase, nodes: PgMediaNodeRegistry, auth: AuthService = auth(db)) = with(app) {
        val tracks = PgTrackRepository(db.storm, db.postgres)
        val quotas = PgUserQuotaRepository(db.storm)
        val plans = PgPlanRepository(db.storm)
        val library = LibraryService(tracks, quotas, plans)
        val delivery = SignedDeliveryUrls(origin, tickets)
        val transfer = TransferService(
            tracks, PgUploadRepository(db.storm, db.postgres), quotas, plans, objects, delivery,
            entitlements = { Entitlements(plans.plans().map { it.toEntitlementPlan() }) },
            nowMillis = ::epochMillis,
        )
        authModule(auth, codeSender = CodeSender { email, _, code -> codes[email] = code })
        libraryModule(library, auth, ::epochMillis, { DAY }, transfer::coverUrl)
        libraryExtrasModule(library, auth, ::epochMillis, { UUID.randomUUID().toString() }, transfer::coverUrl)
        transferModule(transfer, auth, { DAY }, BalancedDeliveryUrls(nodes, tickets, delivery))
        mediaGrantModule(auth, nodes)
        uploadModule(
            transfer, auth::authenticate, objects, quotas, ::epochMillis, { DAY },
            newId = { "trk_" + UUID.randomUUID() },
            mediaNode = node, nodes = nodes, corsOrigin = origin,
            readTags = { key -> AudioProbe.probe(objects.bytes.getValue(key)) },
        )
        streamModule(tickets, tracks, quotas, objects, { DAY }, ::epochMillis, nodeId = node.id, corsOrigin = origin)
    }

    class TestObjects : ObjectCatalog, ObjectWriter, ObjectReader, ObjectStorage, ObjectLister {
        val bytes = ConcurrentHashMap<String, ByteArray>()

        override suspend fun put(
            objectKey: String, sizeBytes: Long, channel: ByteReadChannel, contentType: String?, onBytesRead: (Long) -> Unit,
        ) {
            val data = channel.readRemaining().readByteArray()
            check(data.size.toLong() == sizeBytes)
            bytes[objectKey] = data
            onBytesRead(sizeBytes)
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
        override suspend fun delete(objectKey: String) = bytes.remove(objectKey) != null
        override suspend fun delete(keys: List<String>) = keys.filterNot { delete(it) }.toSet()
        override suspend fun list(prefix: String) =
            bytes.filterKeys { it.startsWith(prefix) }.map { StoredObject(it.key, it.value.size.toLong()) }
    }

    companion object {
        const val DAY = "2026-01-01"
    }
}
