package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.MEDIA_MAX_OUTSTANDING_GRANTS
import com.zxhhyj.starmusic.library.MEDIA_NODE_LEASE_MILLIS
import com.zxhhyj.starmusic.library.MEDIA_RESERVATION_TTL_MILLIS
import com.zxhhyj.starmusic.library.MEDIA_UPLOAD_GRANT_TTL_MILLIS
import com.zxhhyj.starmusic.library.MediaDirection
import com.zxhhyj.starmusic.library.MediaNode
import com.zxhhyj.starmusic.library.MediaNodeCandidate
import com.zxhhyj.starmusic.library.MediaNodeLoad
import com.zxhhyj.starmusic.library.MediaNodeRegistry
import com.zxhhyj.starmusic.library.MediaUploadGrant
import com.zxhhyj.starmusic.library.mediaNode
import com.zxhhyj.starmusic.library.selectMediaNode
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.Transaction
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL

class PgMediaNodeRegistry(
    private val db: PostgreSQL,
    private val appBaseUrl: String,
) : MediaNodeRegistry {

    override suspend fun heartbeat(node: MediaNode, load: MediaNodeLoad) {
        val validated = mediaNode(node.id, node.origin, node.capacityBytesPerSecond, appBaseUrl)
        db.execute(
            Statement.create(
                """
                INSERT INTO t_media_node (
                    id, origin, capacity_bytes_per_second, lease_until,
                    active_uploads, active_streams, upload_bytes_per_second, download_bytes_per_second
                ) VALUES (
                    :id, :origin, :capacity, $DB_NOW + $MEDIA_NODE_LEASE_MILLIS,
                    :activeUploads, :activeStreams, :uploadRate, :downloadRate
                ) ON CONFLICT (id) DO UPDATE SET
                    origin = EXCLUDED.origin,
                    capacity_bytes_per_second = EXCLUDED.capacity_bytes_per_second,
                    lease_until = EXCLUDED.lease_until,
                    active_uploads = EXCLUDED.active_uploads,
                    active_streams = EXCLUDED.active_streams,
                    upload_bytes_per_second = EXCLUDED.upload_bytes_per_second,
                    download_bytes_per_second = EXCLUDED.download_bytes_per_second
                """.trimIndent(),
            ).bind("id", validated.id)
                .bind("origin", validated.origin)
                .bind("capacity", validated.capacityBytesPerSecond)
                .bind("activeUploads", load.activeUploads)
                .bind("activeStreams", load.activeStreams)
                .bind("uploadRate", load.uploadBytesPerSecond)
                .bind("downloadRate", load.downloadBytesPerSecond),
        ).getOrThrow()
    }

    override suspend fun withdraw(nodeId: String) {
        db.execute(
            Statement.create("UPDATE t_media_node SET lease_until = 0 WHERE id = :id")
                .bind("id", nodeId),
        ).getOrThrow()
    }

    override suspend fun select(direction: MediaDirection): MediaNode? = serializedSelection {
        reserveNode(direction)
    }

    override suspend fun reserveUploadGrant(userId: String, sizeBytes: Long, ticketDigest: String): MediaUploadGrant? {
        require(sizeBytes > 0)
        require(ticketDigest.length in 1..128)
        return serializedSelection {
            execute("DELETE FROM t_media_upload_grant WHERE expires_at <= $DB_NOW").getOrThrow()
            val outstanding = fetchAll(
                Statement.create(
                    """
                    SELECT CAST(COUNT(*) AS TEXT) AS outstanding FROM t_media_upload_grant
                    WHERE user_id = :userId AND claimed_at IS NULL AND expires_at > $DB_NOW
                    """.trimIndent(),
                ).bind("userId", userId),
            ).getOrThrow().rows.single().get("outstanding").asString().toLong()
            if (outstanding >= MEDIA_MAX_OUTSTANDING_GRANTS) return@serializedSelection null
            val node = reserveNode(MediaDirection.IN) ?: return@serializedSelection null
            val grant = fetchAll(
                Statement.create(
                    """
                    INSERT INTO t_media_upload_grant (ticket_digest, user_id, node_id, size_bytes, expires_at)
                    VALUES (:digest, :userId, :nodeId, :size, $DB_NOW + $MEDIA_UPLOAD_GRANT_TTL_MILLIS)
                    RETURNING CAST(expires_at AS TEXT) AS expires_at
                    """.trimIndent(),
                ).bind("digest", ticketDigest)
                    .bind("userId", userId)
                    .bind("nodeId", node.id)
                    .bind("size", sizeBytes),
            ).getOrThrow().rows.single()
            MediaUploadGrant(node, grant.get("expires_at").asString().toLong())
        }
    }

    override suspend fun claimUploadGrant(nodeId: String, sizeBytes: Long, ticketDigest: String): String? {
        if (sizeBytes <= 0 || ticketDigest.length !in 1..128) return null
        return db.fetchAll(
            Statement.create(
                """
                UPDATE t_media_upload_grant SET claimed_at = $CLAIM_NOW
                WHERE ticket_digest = :digest AND node_id = :nodeId AND size_bytes = :size
                  AND claimed_at IS NULL AND expires_at > $CLAIM_NOW
                RETURNING user_id
                """.trimIndent(),
            ).bind("digest", ticketDigest)
                .bind("nodeId", nodeId)
                .bind("size", sizeBytes),
        ).getOrThrow().rows.singleOrNull()?.get("user_id")?.asString()
    }

    // Only allocator transactions are serialized; no lock is held while media bytes are transferred.
    private suspend fun <T> serializedSelection(block: suspend Transaction.() -> T): T = db.transaction {
        execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED").getOrThrow()
        execute("SET LOCAL lock_timeout = '2s'").getOrThrow()
        execute("SET LOCAL statement_timeout = '5s'").getOrThrow()
        execute("LOCK TABLE t_media_node IN SHARE ROW EXCLUSIVE MODE").getOrThrow()
        block()
    }

    private suspend fun Transaction.reserveNode(direction: MediaDirection): MediaNode? {
        val candidates = fetchAll(
            """
            SELECT id, origin, CAST(capacity_bytes_per_second AS TEXT) AS capacity,
                   CAST(active_uploads AS TEXT) AS active_uploads,
                   CAST(active_streams AS TEXT) AS active_streams,
                   CAST(upload_bytes_per_second AS TEXT) AS upload_rate,
                   CAST(download_bytes_per_second AS TEXT) AS download_rate,
                   CAST(CASE WHEN upload_reserved_until > $DB_NOW THEN reserved_uploads ELSE 0 END AS TEXT) AS reserved_uploads,
                   CAST(CASE WHEN stream_reserved_until > $DB_NOW THEN reserved_streams ELSE 0 END AS TEXT) AS reserved_streams
            FROM t_media_node WHERE lease_until > $DB_NOW
            """.trimIndent(),
        ).getOrThrow().rows.mapNotNull(::candidate)
        val node = selectMediaNode(candidates, direction)?.node ?: return null
        val (count, until) = when (direction) {
            MediaDirection.IN -> "reserved_uploads" to "upload_reserved_until"
            MediaDirection.OUT -> "reserved_streams" to "stream_reserved_until"
        }
        val updated = execute(
            Statement.create(
                """
                UPDATE t_media_node
                SET $count = CASE WHEN $until > $DB_NOW THEN $count + 1 ELSE 1 END,
                    $until = CASE WHEN $until > $DB_NOW THEN $until ELSE $DB_NOW + $MEDIA_RESERVATION_TTL_MILLIS END
                WHERE id = :id AND lease_until > $DB_NOW
                """.trimIndent(),
            ).bind("id", node.id),
        ).getOrThrow()
        return node.takeIf { updated > 0 }
    }

    private fun candidate(row: ResultSet.Row): MediaNodeCandidate? {
        val node = try {
            mediaNode(row.get("id").asString(), row.get("origin").asString(), row.get("capacity").asString().toLong(), appBaseUrl)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return MediaNodeCandidate(
            node = node,
            load = MediaNodeLoad(
                activeUploads = row.get("active_uploads").asString().toInt(),
                activeStreams = row.get("active_streams").asString().toInt(),
                uploadBytesPerSecond = row.get("upload_rate").asString().toLong(),
                downloadBytesPerSecond = row.get("download_rate").asString().toLong(),
            ),
            reservedUploads = row.get("reserved_uploads").asString().toInt(),
            reservedStreams = row.get("reserved_streams").asString().toInt(),
        )
    }

    private companion object {
        const val DB_NOW = "CAST(FLOOR(EXTRACT(EPOCH FROM statement_timestamp()) * 1000) AS BIGINT)"
        const val CLAIM_NOW = "CAST(FLOOR(EXTRACT(EPOCH FROM clock_timestamp()) * 1000) AS BIGINT)"
    }
}
