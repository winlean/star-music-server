package com.zxhhyj.starmusic.maintenance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 内存执行器：记录执行过什么，模拟各种库状态。 */
private class FakeSchemaExecutor(
    private var hasTables: Boolean,
    private val applied: MutableSet<Int> = mutableSetOf(),
) : SchemaExecutor {

    val executed = mutableListOf<String>()
    val recorded = mutableListOf<Int>()
    var migrationTableCreated = false

    override suspend fun ensureMigrationTable() {
        migrationTableCreated = true
    }

    override suspend fun appliedVersions(): Set<Int> = applied.toSet()

    override suspend fun hasBaselineTables(): Boolean = hasTables

    override suspend fun execute(statement: String) {
        executed += statement
    }

    override suspend fun record(version: Int, name: String, now: Long) {
        applied += version
        recorded += version
    }

    fun markExisting() {
        hasTables = true
    }
}

class MigrationRunnerTest {

    private val now = 1_800_000_000_000L
    private fun runner(executor: SchemaExecutor) = MigrationRunner(executor, { now })

    /** 老库：有表、没迁移记录 → 认领基线，然后补齐基线之后的所有增量。 */
    @Test
    fun adoptsBaselineThenAppliesIncrements() = kotlinx.coroutines.runBlocking {
        val executor = FakeSchemaExecutor(hasTables = true)

        val report = runner(executor).run()

        assertTrue(report.adoptedBaseline)
        assertEquals(listOf(Migrations.BASELINE_VERSION) + report.applied, executor.recorded)
        val expected = Migrations.ALL.filter { it.version > Migrations.BASELINE_VERSION }.map { it.version }
        assertEquals(expected, report.applied)
        assertEquals(Migrations.CURRENT_VERSION, executor.appliedVersions().max())
    }

    /** 已纳管且是最新：什么都不做。 */
    @Test
    fun doesNothingWhenAlreadyCurrent() = kotlinx.coroutines.runBlocking {
        val executor = FakeSchemaExecutor(hasTables = true, applied = Migrations.ALL.map { it.version }.toMutableSet())

        val report = runner(executor).run()

        assertTrue(report.nothingToDo)
        assertTrue(executor.executed.isEmpty())
    }

    /** 中间状态：只跑缺的那几条，不重复执行已登记的。 */
    @Test
    fun appliesOnlyMissingVersions() = kotlinx.coroutines.runBlocking {
        val executor = FakeSchemaExecutor(hasTables = true, applied = mutableSetOf(1))

        val report = runner(executor).run()

        // 版本号会随迁移增加而变化，断言"等于除 1 以外的全部"，而不是写死某个数字。
        val expected = Migrations.ALL.filter { it.version != Migrations.BASELINE_VERSION }.map { it.version }
        assertEquals(expected, report.applied)
        assertEquals(
            Migrations.ALL.filter { it.version in expected }.flatMap { it.statements },
            executor.executed,
        )
    }

    /** 空库必须响亮地失败——建表不是运行时的职责。 */
    @Test
    fun failsOnEmptyDatabase() = kotlinx.coroutines.runBlocking {
        val executor = FakeSchemaExecutor(hasTables = false)

        val failure = runCatching { runner(executor).run() }

        assertTrue(failure.isFailure)
        assertTrue(
            failure.exceptionOrNull()!!.message!!.contains("schema.sql"),
            "报错要说清楚该跑哪个文件",
        )
    }

    /** 迁移表本身要先建出来，否则连"已登记版本"都读不到。 */
    @Test
    fun createsMigrationTableFirst() = kotlinx.coroutines.runBlocking {
        val executor = FakeSchemaExecutor(hasTables = true)
        runner(executor).run()
        assertTrue(executor.migrationTableCreated)
    }
}

class MigrationsTest {

    @Test
    fun versionsAreUniqueAndAscending() {
        val versions = Migrations.ALL.map { it.version }
        assertEquals(versions.distinct(), versions, "版本号不能重复")
        assertEquals(versions.sorted(), versions, "清单必须按版本升序")
        assertEquals(versions.max(), Migrations.CURRENT_VERSION)
    }

    /** 除基线外，每条迁移都必须至少有一条语句，否则等于占位空跑。 */
    @Test
    fun everyIncrementHasStatements() {
        Migrations.ALL
            .filter { it.version > Migrations.BASELINE_VERSION }
            .forEach { assertTrue(it.statements.isNotEmpty(), "迁移 ${it.version} 没有语句") }
    }

    /** 幂等性靠 SQL 关键字保证：迁移里只允许 IF EXISTS / IF NOT EXISTS 这类写法。 */
    @Test
    fun statementsAreIdempotent() {
        Migrations.ALL.forEach { migration ->
            migration.statements.forEach { sql ->
                val keywordIdempotent = sql.contains("IF EXISTS", ignoreCase = true) ||
                        sql.contains("IF NOT EXISTS", ignoreCase = true)
                assertTrue(
                    keywordIdempotent || migration.allowsGuardedBackfill,
                    "迁移 ${migration.version} 的语句既没有 IF [NOT] EXISTS、也没声明带条件回填：$sql",
                )
            }
        }
    }

    /** 带条件回填必须真的带条件，否则打开开关就等于放行任意语句。 */
    @Test
    fun guardedBackfillIsActuallyGuarded() {
        val keywordIdempotent = { sql: String ->
            sql.contains("IF EXISTS", ignoreCase = true) || sql.contains("IF NOT EXISTS", ignoreCase = true)
        }
        Migrations.ALL.filter { it.allowsGuardedBackfill }.forEach { migration ->
            migration.statements.filterNot(keywordIdempotent).forEach { raw ->
                val sql = raw.trimStart()
                val ok = when {
                    sql.startsWith("UPDATE", ignoreCase = true) -> sql.contains("WHERE", ignoreCase = true)
                    sql.startsWith("DELETE", ignoreCase = true) -> sql.contains("WHERE", ignoreCase = true)
                    // INSERT 靠 ON CONFLICT 保证可重放
                    sql.startsWith("INSERT", ignoreCase = true) -> sql.contains("ON CONFLICT", ignoreCase = true)
                    else -> false
                }
                assertTrue(ok, "带条件回填只允许 UPDATE/DELETE 带 WHERE，或 INSERT 带 ON CONFLICT：$sql")
            }
        }
    }

    @Test
    fun pendingSkipsApplied() {
        // 用「已登记 1 与 2」构造，断言剩下的是 2 之后的所有版本，不写死具体数字。
        assertEquals(
            Migrations.ALL.filter { it.version > 2 }.map { it.version },
            Migrations.pending(setOf(1, 2)).map { it.version },
        )
        assertEquals(
            emptyList(),
            Migrations.pending(Migrations.ALL.map { it.version }.toSet()),
        )
    }

    @Test
    fun mediaNodeMigrationAddsOnlyNewTablesAndIndexes() {
        val migration = requireNotNull(Migrations.of(7))
        assertTrue(Migrations.pending((1..6).toSet()).map { it.version }.contains(7))
        assertTrue(migration.statements.all { it.startsWith("CREATE TABLE IF NOT EXISTS") || it.startsWith("CREATE INDEX IF NOT EXISTS") })
        val ddl = migration.statements.joinToString("\n")
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS t_media_node"))
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS t_media_upload_grant"))
        assertTrue(ddl.contains("ticket_digest TEXT PRIMARY KEY"))
        assertTrue(ddl.contains("idx_media_grant_expiry ON t_media_upload_grant (expires_at)"))
        assertTrue(ddl.contains("WHERE claimed_at IS NULL"))
    }

    @Test
    fun unknownVersionIsNull() {
        assertEquals(null, Migrations.of(999))
    }
}
