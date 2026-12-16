package com.zxhhyj.starmusic.library

const val MEDIA_NODE_HEARTBEAT_MILLIS = 5_000L
const val MEDIA_NODE_LEASE_MILLIS = 20_000L
const val MEDIA_RESERVATION_TTL_MILLIS = 5_000L
const val MEDIA_UPLOAD_GRANT_TTL_MILLIS = 60_000L
const val MEDIA_MAX_OUTSTANDING_GRANTS = 4
const val MEDIA_MAX_ACTIVE_UPLOADS = 8

private val nodeIdPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,55}[a-z0-9])?")
private val hostLabelPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val loopbackOriginPattern = Regex("https?://(?:localhost|127\\.0\\.0\\.1|\\[::1])(?::([0-9]{1,5}))?")

enum class MediaDirection { IN, OUT }

data class MediaNode(
    val id: String,
    val origin: String,
    val capacityBytesPerSecond: Long,
) {
    init {
        require(nodeIdPattern.matches(id)) { "invalid media node id" }
        require(capacityBytesPerSecond > 0) { "media node capacity must be positive" }
    }
}

fun mediaNode(id: String, origin: String, capacityBytesPerSecond: Long, appBaseUrl: String): MediaNode {
    val root = appBaseUrl.removeSuffix("/")
    val canonicalOrigin = origin.removeSuffix("/")
    val node = MediaNode(id, canonicalOrigin, capacityBytesPerSecond)
    val loopback = loopbackOriginPattern.matchEntire(root)
    if (loopback != null) {
        val port = loopback.groupValues[1]
        require(port.isEmpty() || port.toInt() in 1..65535) { "invalid loopback port" }
        require(canonicalOrigin == root) { "loopback media origin must match API origin" }
    } else {
        require(root.startsWith("https://")) { "public media origin requires HTTPS API origin" }
        val domain = root.removePrefix("https://")
        val labels = domain.split('.')
        require(labels.size >= 2 && labels.all(hostLabelPattern::matches) && labels.last().any { it in 'a'..'z' }) {
            "API origin must be a DNS hostname without port or path"
        }
        val expectedHost = "media-$id.$domain"
        require(expectedHost.length <= 253 && canonicalOrigin == "https://$expectedHost") {
            "media origin must match configured node and API hostname"
        }
    }
    return node
}

data class MediaNodeLoad(
    val activeUploads: Int = 0,
    val activeStreams: Int = 0,
    val uploadBytesPerSecond: Long = 0,
    val downloadBytesPerSecond: Long = 0,
) {
    init {
        require(activeUploads >= 0 && activeStreams >= 0)
        require(uploadBytesPerSecond >= 0 && downloadBytesPerSecond >= 0)
    }
}

data class MediaNodeCandidate(
    val node: MediaNode,
    val load: MediaNodeLoad,
    val reservedUploads: Int = 0,
    val reservedStreams: Int = 0,
) {
    init {
        require(reservedUploads >= 0 && reservedStreams >= 0)
    }

    fun score(direction: MediaDirection): Double {
        val (active, sampledRate, reserved) = when (direction) {
            MediaDirection.IN -> Triple(load.activeUploads, load.uploadBytesPerSecond, reservedUploads)
            MediaDirection.OUT -> Triple(load.activeStreams, load.downloadBytesPerSecond, reservedStreams)
        }
        val estimate = when (direction) {
            MediaDirection.IN -> 1024.0 * 1024
            MediaDirection.OUT -> 64.0 * 1024
        }
        return (maxOf(sampledRate.toDouble(), active * estimate) + reserved * estimate) / node.capacityBytesPerSecond
    }

    fun canAccept(direction: MediaDirection): Boolean =
        direction == MediaDirection.OUT || load.activeUploads.toLong() + reservedUploads < MEDIA_MAX_ACTIVE_UPLOADS
}

fun selectMediaNode(candidates: Iterable<MediaNodeCandidate>, direction: MediaDirection): MediaNodeCandidate? =
    candidates.filter { it.canAccept(direction) }
        .minWithOrNull(compareBy<MediaNodeCandidate> { it.score(direction) }.thenBy { it.node.id })

data class MediaUploadGrant(val node: MediaNode, val expiresAt: Long)

interface MediaNodeRegistry {
    suspend fun heartbeat(node: MediaNode, load: MediaNodeLoad)
    suspend fun withdraw(nodeId: String)

    /** Selects a fresh node and reserves a short scheduling hint across API instances. */
    suspend fun select(direction: MediaDirection): MediaNode?

    suspend fun reserveUploadGrant(userId: String, sizeBytes: Long, ticketDigest: String): MediaUploadGrant?

    /** Consumes a matching grant once and returns its user ID; invalid or spent grants return null. */
    suspend fun claimUploadGrant(nodeId: String, sizeBytes: Long, ticketDigest: String): String?
}
