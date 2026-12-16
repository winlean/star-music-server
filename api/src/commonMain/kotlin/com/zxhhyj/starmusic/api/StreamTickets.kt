package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.Base64Url
import com.zxhhyj.starmusic.auth.Hmac
import com.zxhhyj.starmusic.auth.constantTimeEquals
import com.zxhhyj.starmusic.library.DeliveryGrant
import com.zxhhyj.starmusic.library.DeliveryKind
import com.zxhhyj.starmusic.library.DeliveryUrlFactory
import com.zxhhyj.starmusic.library.MediaDirection
import com.zxhhyj.starmusic.library.MediaNodeRegistry
import kotlinx.coroutines.CancellationException

/**
 * 取流票据的编解码。
 *
 * 格式：`base64url(payload).base64url(hmac-sha256)`
 * payload：`userId|trackId|kind|maxKbps|expiresAtMillis`
 *
 * 为什么自带签名而不是复用用户 access token：播放器拿到的是一条**裸 URL**，
 * 很多播放内核加不了 `Authorization` 头；而把用户令牌塞进 URL 又会进日志、进 Referer。
 * 单独签发一张 20 分钟、只对一首歌有效的票，泄露面小得多。
 */
class StreamTicketCodec(private val secret: String) {

    init {
        require(secret.length >= 32) { "stream ticket secret must be at least 32 chars" }
    }

    fun encode(grant: DeliveryGrant): String {
        val payload = "${grant.userId}|${grant.trackId}|${grant.kind.wireName}|" +
                "${grant.maxKbps}|${grant.expiresAtMillis}" + (grant.nodeId?.let { "|$it" } ?: "")
        val encoded = Base64Url.encode(payload.encodeToByteArray())
        val signature = Base64Url.encode(Hmac.sha256(secret.encodeToByteArray(), encoded.encodeToByteArray()))
        return "$encoded.$signature"
    }

    /** 校验失败、格式不对、已过期都返回 null——调用方统一当成"没有权限取流"。 */
    fun decode(token: String, now: Long): DeliveryGrant? {
        if (token.length !in 1..2048) return null
        val parts = token.split('.')
        if (parts.size != 2) return null
        val expected = Hmac.sha256(secret.encodeToByteArray(), parts[0].encodeToByteArray())
        val actual = runCatching { Base64Url.decode(parts[1]) }.getOrNull() ?: return null
        if (!constantTimeEquals(expected, actual)) return null

        val text = runCatching { Base64Url.decode(parts[0]).decodeToString() }.getOrNull() ?: return null
        val fields = text.split('|')
        if (fields.size !in 5..6) return null
        val nodeId = if (fields.size == 6) fields[5].takeIf { it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,55}[a-z0-9])?")) } ?: return null else null
        val kind = DeliveryKind.fromWire(fields[2]) ?: return null
        val maxKbps = fields[3].toIntOrNull() ?: return null
        val expiresAt = fields[4].toLongOrNull() ?: return null
        if (expiresAt <= now) return null
        if (fields[0].isEmpty() || fields[1].isEmpty()) return null
        return DeliveryGrant(fields[0], fields[1], kind, maxKbps, expiresAt, nodeId)
    }
}

/**
 * 把票据变成"指向本服务"的地址。
 *
 * [baseUrl] 是外部可访问的本站根地址（`APP_BASE_URL`）。
 */
class SignedDeliveryUrls(
    private val baseUrl: String,
    private val codec: StreamTicketCodec,
) : DeliveryUrlFactory {

    override suspend fun url(grant: DeliveryGrant): String =
        "${baseUrl.trimEnd('/')}/api/v1/stream?ticket=${codec.encode(grant)}"
}

class BalancedDeliveryUrls(
    private val nodes: MediaNodeRegistry,
    private val codec: StreamTicketCodec,
    private val legacy: DeliveryUrlFactory,
) : DeliveryUrlFactory {
    override suspend fun url(grant: DeliveryGrant): String {
        val node = try {
            nodes.select(MediaDirection.OUT)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return legacy.url(grant)
        return "${node.origin}/api/v1/stream?ticket=${codec.encode(grant.copy(nodeId = node.id))}"
    }
}
