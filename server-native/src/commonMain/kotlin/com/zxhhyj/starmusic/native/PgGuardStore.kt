package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.api.*
import com.zxhhyj.starmusic.auth.Base64Url
import com.zxhhyj.starmusic.auth.SecureRandomSource
import com.zxhhyj.starmusic.security.*
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.Transaction
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL
import kotlinx.serialization.json.Json

/** All instances share PostgreSQL time, UTC day boundaries and the same admission rules. */
class PgGuardStore(private val db: PostgreSQL) : GuardStore {
    private val instance = newId()
    private var cleanupAt = 0L
    private fun newId() = Base64Url.encode(SecureRandomSource.bytes(18))

    private suspend fun <T> bounded(block: suspend Transaction.() -> T): T = db.transaction {
        execute("SET LOCAL lock_timeout = '1s'").getOrThrow()
        execute("SET LOCAL statement_timeout = '3s'").getOrThrow()
        block()
    }

    private suspend fun Transaction.policy(): SecurityPolicy {
        val raw = fetchAll("SELECT policy FROM t_security_policy WHERE id = 1").getOrThrow().rows.singleOrNull()
        return raw?.let { json.decodeFromString<SecurityPolicy>(it.get("policy").asString()) } ?: SecurityPolicy()
    }

    override suspend fun save(policy: SecurityPolicy, adminId: String): Boolean = bounded {
        require(policy.valid())
        val next = policy.copy(revision = policy.revision + 1)
        val raw = json.encodeToString(SecurityPolicy.serializer(), next)
        execute("INSERT INTO t_security_policy VALUES (1, 0, '{}') ON CONFLICT DO NOTHING").getOrThrow()
        val saved = execute(Statement.create(
            "UPDATE t_security_policy SET policy = :body, revision = revision + 1 WHERE id = 1 AND revision = :revision"
        ).bind("body", raw).bind("revision", policy.revision)).getOrThrow()
        if (saved == 0L) return@bounded false
        execute(Statement.create(
            "INSERT INTO t_audit (admin_id, action, target, detail, created_at) VALUES (:admin, 'security.update', 'security', :body, $NOW)"
        ).bind("admin", adminId).bind("body", raw)).getOrThrow()
        true
    }

    override suspend fun count(subject: String, limit: Int, seconds: Int): Boolean {
        val result = db.execute(Statement.create(
            """
            INSERT INTO t_security_rate AS r (subject, hits, expires)
            VALUES (:subject, 1, $NOW + :period)
            ON CONFLICT (subject) DO UPDATE SET
                hits = CASE WHEN r.expires <= $NOW THEN 1 ELSE r.hits + 1 END,
                expires = CASE WHEN r.expires <= $NOW THEN EXCLUDED.expires ELSE r.expires END
            WHERE r.hits < :maximum OR r.expires <= $NOW
            """.trimIndent()
        ).bind("subject", subject).bind("period", seconds * 1000L).bind("maximum", limit)).getOrThrow()
        return result > 0
    }

    // Only mail reservations serialize. No lock is held during delivery. An ambiguous
    // delivery result still consumes the reservation, so retries cannot overspend.
    override suspend fun reserveMail(recipient: String) = bounded {
        execute("SELECT pg_advisory_xact_lock(9182, 0)").getOrThrow()
        val p = policy()
        if (!p.mail || p.emergency) throw Limited(60, true)
        val counts = fetchAll(Statement.create(
            """
            SELECT COUNT(*) FILTER (WHERE sent_at >= $DAY) AS today,
                   COUNT(*) FILTER (WHERE sent_at > $NOW - 3600000) AS hourly,
                   COUNT(*) FILTER (WHERE sent_at > $NOW - 60000) AS recent,
                   COUNT(*) FILTER (WHERE recipient = :email AND sent_at > $NOW - 3600000) AS personal,
                   COUNT(*) FILTER (WHERE recipient = :target AND sent_at > $NOW - 60000) AS cooldown
            FROM t_security_mail WHERE sent_at >= LEAST($DAY, $NOW - 3600000)
            """.trimIndent()
        ).bind("email", recipient).bind("target", recipient)).getOrThrow().rows.single()
        if (counts.adminLong("cooldown") > 0 || counts.adminLong("personal") >= 5) throw Limited(60)
        val today = counts.adminLong("today")
        if (today >= p.mailDay || counts.adminLong("hourly") >= p.mailHour ||
            counts.adminLong("recent") >= p.mailMinute) throw Limited(60, true)
        execute(Statement.create("INSERT INTO t_security_mail (recipient, sent_at) VALUES (:email, $NOW)")
            .bind("email", recipient)).getOrThrow()
        if (today * 100 < p.mailDay * p.warnPercent && (today + 1) * 100 >= p.mailDay * p.warnPercent) {
            println("[security] mail warning: ${today + 1}/${p.mailDay} reserved today (UTC)")
        }
        Unit
    }

    override suspend fun claim(account: String, kind: TransferKind): String? = bounded {
        val id = newId()
        execute(Statement.create("SELECT pg_advisory_xact_lock(9183, hashtext(:key))")
            .bind("key", account)).getOrThrow()
        val inserted = execute(Statement.create(
            """
            INSERT INTO t_security_transfer (id, account, kind, expires)
            SELECT :id, :account, :kind, $NOW + 60000
            WHERE (SELECT COUNT(*) FROM t_security_transfer WHERE account = :owner AND kind = :type AND expires > $NOW) < :maximum
            """.trimIndent()
        ).bind("id", id).bind("account", account).bind("kind", kind.name)
            .bind("owner", account).bind("type", kind.name).bind("maximum", kind.perAccount)).getOrThrow()
        id.takeIf { inserted > 0 }
    }

    override suspend fun renew(id: String): Boolean = db.execute(
        Statement.create("UPDATE t_security_transfer SET expires = $NOW + 60000 WHERE id = :id AND expires > $NOW")
            .bind("id", id)
    ).getOrThrow() > 0

    override suspend fun release(id: String) {
        db.execute(Statement.create("DELETE FROM t_security_transfer WHERE id = :id").bind("id", id)).getOrThrow()
    }

    override suspend fun sample(sample: SecuritySample): GuardState = bounded {
        execute(Statement.create(
            """
            INSERT INTO t_security_sample AS s (instance, day_start, requests, limited, pressure, is_data, sampled)
            VALUES (:instance, $DAY, :requests, :limited, :level, :data, $NOW)
            ON CONFLICT (instance, day_start) DO UPDATE SET requests = s.requests + EXCLUDED.requests,
            limited = s.limited + EXCLUDED.limited, pressure = EXCLUDED.pressure, sampled = EXCLUDED.sampled
            """.trimIndent()
        ).bind("instance", instance).bind("requests", sample.requests).bind("limited", sample.limited)
            .bind("level", sample.level.ordinal).bind("data", sample.data)).getOrThrow()
        if (epochMillis() >= cleanupAt) {
            execute("DELETE FROM t_security_mail WHERE sent_at < $NOW - 86400000").getOrThrow()
            execute("DELETE FROM t_security_rate WHERE expires <= $NOW").getOrThrow()
            execute("DELETE FROM t_security_transfer WHERE expires <= $NOW").getOrThrow()
            execute("DELETE FROM t_security_sample WHERE day_start < $DAY - 86400000").getOrThrow()
            cleanupAt = epochMillis() + 60_000
        }
        // Only throttle all grants when every live data instance is under pressure.
        val row = fetchAll("SELECT CAST(COALESCE(MIN(pressure), 0) AS BIGINT) AS level FROM t_security_sample WHERE $LIVE")
            .getOrThrow().rows.single()
        GuardState(policy(), Pressure.entries[row.adminLong("level").toInt()])
    }

    override suspend fun overview(): SecurityOverview = bounded {
        val p = policy()
        val row = fetchAll(
            """
            SELECT CAST(COALESCE(SUM(requests), 0) AS BIGINT) AS requests,
                   CAST(COALESCE(SUM(limited), 0) AS BIGINT) AS limited,
                   CAST(COALESCE(MAX(pressure) FILTER (WHERE $LIVE), 0) AS BIGINT) AS level,
                   COUNT(*) FILTER (WHERE $LIVE) AS nodes,
                   (SELECT COUNT(*) FROM t_security_mail WHERE sent_at >= $DAY) AS mail
            FROM t_security_sample WHERE day_start = $DAY
            """.trimIndent()
        ).getOrThrow().rows.single()
        val media = fetchAll(
            """
            SELECT COUNT(*) FILTER (WHERE kind = 'PLAY') AS plays,
                   COUNT(*) FILTER (WHERE kind = 'DOWNLOAD') AS downloads,
                   COUNT(*) FILTER (WHERE kind = 'UPLOAD') AS uploads
            FROM t_security_transfer WHERE expires > $NOW
            """.trimIndent()
        ).getOrThrow().rows.single()
        SecurityOverview(p, row.adminLong("requests"), row.adminLong("limited"), row.adminLong("mail").toInt(),
            media.adminLong("plays").toInt(), media.adminLong("downloads").toInt(), media.adminLong("uploads").toInt(),
            if (p.emergency) Pressure.EMERGENCY else Pressure.entries[row.adminLong("level").toInt()],
            row.adminLong("nodes").toInt())
    }

    private companion object {
        val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        const val NOW = "CAST(FLOOR(EXTRACT(EPOCH FROM statement_timestamp()) * 1000) AS BIGINT)"
        const val DAY = "(($NOW / 86400000) * 86400000)"
        const val LIVE = "is_data AND sampled > $NOW - 20000"
    }
}
