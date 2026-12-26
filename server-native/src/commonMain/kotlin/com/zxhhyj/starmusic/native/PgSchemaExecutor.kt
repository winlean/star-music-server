@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.maintenance.SchemaExecutor
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.coroutines.cancellation.CancellationException

/** 迁移登记表。由 [PgSchemaExecutor.ensureMigrationTable] 建出来。 */
object SchemaMigrationTable : com.zxhhyj.storm.schema.Table("schema_migrations") {
    val version = int("version").primaryKey()
    val name = varchar("name").notNull()
    val appliedAt = long("applied_at").notNull()
}

/**
 * 迁移执行器的 PostgreSQL 实现。
 *
 * 只跑 DDL，不碰业务数据；每条语句单独执行、单独登记，
 * 中途失败时已成功的版本留在表里，下一轮从断点继续（迁移本身要求幂等，见 `Migrations`）。
 */
class PgSchemaExecutor(private val db: ReadWriteDatabase) : SchemaExecutor {

    override suspend fun ensureMigrationTable() {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS schema_migrations (
                version    INT PRIMARY KEY,
                name       TEXT   NOT NULL,
                applied_at BIGINT NOT NULL
            )
            """.trimIndent(),
            emptyList(),
        )
    }

    override suspend fun appliedVersions(): Set<Int> =
        db.form(SchemaMigrationTable)
            .select(SchemaMigrationTable.version)
            .toList()
            .map { it[SchemaMigrationTable.version] }
            .toSet()

    /**
     * 用"能不能查 t_user"判断库是不是空的。
     *
     * 不查 `information_schema` 是因为 Storm 没有裸查询接口；退一步用 DSL 试一次，
     * 表不存在会抛异常，正好当成 false。
     */
    override suspend fun hasBaselineTables(): Boolean = try {
        db.form(UserTable).select(UserTable.id).limit(1).toList()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    override suspend fun execute(statement: String) {
        db.execSQL(statement, emptyList())
    }

    override suspend fun record(version: Int, name: String, now: Long) {
        db.insert(SchemaMigrationTable) {
            this[SchemaMigrationTable.version] = version
            this[SchemaMigrationTable.name] = name
            this[SchemaMigrationTable.appliedAt] = now
        }
    }
}
