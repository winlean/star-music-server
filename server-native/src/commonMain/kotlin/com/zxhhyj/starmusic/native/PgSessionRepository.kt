package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.SessionRecord
import com.zxhhyj.starmusic.auth.SessionRepository
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.isNull

/** 会话仓储。全部由 Storm 的 DSL 表达，没有手写 SQL。 */
class PgSessionRepository(private val db: ReadWriteDatabase) : SessionRepository {

    override suspend fun insert(session: SessionRecord) {
        val now = epochMillis()
        db.insert(SessionTable) {
            this[SessionTable.id] = session.id
            this[SessionTable.userId] = session.userId
            this[SessionTable.refreshHash] = session.refreshHash
            this[SessionTable.deviceId] = session.deviceId
            this[SessionTable.expiresAt] = session.expiresAt
            this[SessionTable.revokedAt] = session.revokedAt
            this[SessionTable.lastSeenAt] = now
            this[SessionTable.createdAt] = now
        }
    }

    override suspend fun findByHash(refreshHash: String): SessionRecord? =
        db.form(SessionTable).selectAll()
            .where { SessionTable.refreshHash eq refreshHash }
            .firstOrNull()
            ?.let { row ->
                SessionRecord(
                    id = row[SessionTable.id],
                    userId = row[SessionTable.userId],
                    refreshHash = row[SessionTable.refreshHash],
                    deviceId = row[SessionTable.deviceId],
                    expiresAt = row[SessionTable.expiresAt],
                    revokedAt = row.getOrNull(SessionTable.revokedAt),
                )
            }

    override suspend fun revoke(id: String, now: Long) {
        db.update(SessionTable).set {
            this[SessionTable.revokedAt] = now
        }.where {
            (SessionTable.id eq id) and SessionTable.revokedAt.isNull()
        }.execute()
    }

    override suspend fun revokeAll(userId: String, now: Long) {
        db.update(SessionTable).set {
            this[SessionTable.revokedAt] = now
        }.where {
            (SessionTable.userId eq userId) and SessionTable.revokedAt.isNull()
        }.execute()
    }
}
