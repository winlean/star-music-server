@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.AdminPasskeyRecord
import com.zxhhyj.starmusic.auth.AdminPasskeyRepository
import com.zxhhyj.starmusic.auth.AdminWebAuthnChallenge
import com.zxhhyj.storm.database.ReadWriteDatabase
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL

/** 管理员 Passkey 与一次性 WebAuthn 挑战的 PostgreSQL 实现（支持多实例负载均衡）。 */
class PgAdminPasskeyRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : AdminPasskeyRepository {

    override suspend fun saveChallenge(challenge: AdminWebAuthnChallenge) {
        db.execSQL(
            """
            INSERT INTO t_admin_webauthn_challenge (challenge, purpose, admin_id, expires_at, created_at)
            VALUES (?, ?, NULLIF(?, ''), ?, ?)
            ON CONFLICT (challenge) DO UPDATE
               SET purpose = EXCLUDED.purpose,
                   admin_id = EXCLUDED.admin_id,
                   expires_at = EXCLUDED.expires_at,
                   created_at = EXCLUDED.created_at
            """.trimIndent(),
            listOf(
                challenge.challenge,
                challenge.purpose,
                challenge.adminId ?: "",
                challenge.expiresAt,
                challenge.createdAt,
            ),
        )
    }

    override suspend fun consumeChallenge(
        challenge: String,
        purpose: String,
        now: Long,
    ): AdminWebAuthnChallenge? {
        val rows = postgres.fetchSql(
            """
            DELETE FROM t_admin_webauthn_challenge
             WHERE challenge = ? AND purpose = ? AND expires_at > ?
            RETURNING challenge, purpose, admin_id, expires_at, created_at
            """.trimIndent(),
            listOf(challenge, purpose, now),
        )
        return rows.firstOrNull()?.let { row ->
            AdminWebAuthnChallenge(
                challenge = row.adminString("challenge"),
                purpose = row.adminString("purpose"),
                adminId = row.adminStringOrNull("admin_id"),
                expiresAt = row.adminLong("expires_at"),
                createdAt = row.adminLong("created_at"),
            )
        }
    }

    override suspend fun purgeExpiredChallenges(now: Long): Int =
        db.execSQL(
            "DELETE FROM t_admin_webauthn_challenge WHERE expires_at <= ?",
            listOf(now),
        ).toInt()

    override suspend fun insert(passkey: AdminPasskeyRecord): Boolean =
        db.execSQL(
            """
            INSERT INTO t_admin_passkey (
                credential_id, admin_id, label, public_key, sign_count, transports, created_at, last_used_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, NULLIF(?, -1))
            ON CONFLICT (credential_id) DO NOTHING
            """.trimIndent(),
            listOf(
                passkey.credentialId,
                passkey.adminId,
                passkey.label,
                passkey.publicKey,
                passkey.signCount,
                passkey.transports,
                passkey.createdAt,
                passkey.lastUsedAt ?: -1L,
            ),
        ) > 0

    override suspend fun findByCredentialId(credentialId: String): AdminPasskeyRecord? =
        postgres.fetchSql(
            """
            SELECT credential_id, admin_id, label, public_key, sign_count, transports, created_at, last_used_at
              FROM t_admin_passkey
             WHERE credential_id = ?
            """.trimIndent(),
            listOf(credentialId),
        ).firstOrNull()?.toRecord()

    override suspend fun listByAdmin(adminId: String): List<AdminPasskeyRecord> =
        postgres.fetchSql(
            """
            SELECT credential_id, admin_id, label, public_key, sign_count, transports, created_at, last_used_at
              FROM t_admin_passkey
             WHERE admin_id = ?
             ORDER BY created_at DESC
            """.trimIndent(),
            listOf(adminId),
        ).map { it.toRecord() }

    override suspend fun updateUsage(credentialId: String, signCount: Long, lastUsedAt: Long): Boolean =
        db.execSQL(
            "UPDATE t_admin_passkey SET sign_count = ?, last_used_at = ? WHERE credential_id = ?",
            listOf(signCount, lastUsedAt, credentialId),
        ) > 0

    override suspend fun delete(adminId: String, credentialId: String): Boolean =
        db.execSQL(
            "DELETE FROM t_admin_passkey WHERE admin_id = ? AND credential_id = ?",
            listOf(adminId, credentialId),
        ) > 0

    private fun io.github.smyrgeorge.sqlx4k.ResultSet.Row.toRecord() = AdminPasskeyRecord(
        credentialId = adminString("credential_id"),
        adminId = adminString("admin_id"),
        label = adminString("label"),
        publicKey = adminString("public_key"),
        signCount = adminLong("sign_count"),
        transports = adminString("transports"),
        createdAt = adminLong("created_at"),
        lastUsedAt = adminLongOrNull("last_used_at"),
    )
}
