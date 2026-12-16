package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.CodePurpose
import com.zxhhyj.starmusic.auth.CodeRecord
import com.zxhhyj.starmusic.auth.CodeRepository
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.SortOrder

/** 验证码仓储。`t_verify_code` 的查询与更新都由 DSL 表达。 */
class PgCodeRepository(private val db: ReadWriteDatabase) : CodeRepository {

    override suspend fun insert(code: CodeRecord) {
        db.insert(CodeTable) {
            this[CodeTable.id] = code.id
            this[CodeTable.kind] = KIND_EMAIL
            this[CodeTable.target] = code.target
            this[CodeTable.purpose] = code.purpose.stored
            this[CodeTable.codeHash] = code.codeHash
            this[CodeTable.expiresAt] = code.expiresAt
            this[CodeTable.attempts] = code.attempts
            this[CodeTable.consumedAt] = code.consumedAt
            this[CodeTable.createdAt] = epochMillis()
        }
    }

    override suspend fun findLatest(target: String, purpose: CodePurpose): CodeRecord? =
        db.form(CodeTable).selectAll()
            .where {
                (CodeTable.target eq target) and (CodeTable.purpose eq purpose.stored)
            }
            .orderBy(CodeTable.createdAt, SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.let { row ->
                CodeRecord(
                    id = row[CodeTable.id],
                    target = row[CodeTable.target],
                    purpose = CodePurpose.valueOf(row[CodeTable.purpose].uppercase()),
                    codeHash = row[CodeTable.codeHash],
                    expiresAt = row[CodeTable.expiresAt],
                    attempts = row[CodeTable.attempts],
                    consumedAt = row.getOrNull(CodeTable.consumedAt),
                )
            }

    override suspend fun update(code: CodeRecord) {
        db.update(CodeTable).set {
            this[CodeTable.attempts] = code.attempts
            this[CodeTable.consumedAt] = code.consumedAt
        }.where {
            CodeTable.id eq code.id
        }.execute()
    }

    private companion object {
        const val KIND_EMAIL = "email"
    }
}

/** 表里 `purpose` 存小写名（`register` / `login` / `reset` / `bind`）。 */
private val CodePurpose.stored: String get() = name.lowercase()
