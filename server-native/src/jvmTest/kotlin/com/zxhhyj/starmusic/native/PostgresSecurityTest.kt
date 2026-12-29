package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.api.*
import com.zxhhyj.starmusic.security.*
import kotlinx.coroutines.*
import kotlin.test.*
import org.junit.Assume.assumeTrue

class PostgresSecurityTest {
    @Test
    fun replicasShareLimitsControlAndMetrics() = runBlocking<Unit> {
        val url = System.getenv("STAR_TEST_DATABASE_URL")
        assumeTrue(!url.isNullOrBlank())
        val database = openDatabase(url!!, System.getenv("STAR_TEST_DATABASE_USER") ?: "starmusic",
            System.getenv("STAR_TEST_DATABASE_PASSWORD") ?: "", "migrate")
        val db = database.postgres
        val a = PgGuardStore(db)
        val b = PgGuardStore(db)
        val tables = listOf("t_security_policy", "t_security_rate", "t_security_mail", "t_security_transfer", "t_security_sample")
        suspend fun reset() {
            for (name in tables) db.execute("DELETE FROM $name").getOrThrow()
            db.execute("DELETE FROM t_audit WHERE admin_id='guard-test'").getOrThrow()
        }
        for (name in tables) {
            check(db.fetchAll("SELECT 1 FROM $name LIMIT 1").getOrThrow().rows.isEmpty()) {
                "PostgresSecurityTest requires an empty, disposable test database"
            }
        }
        try {
            val policy = SecurityPolicy(mailMinute = 2)
            assertTrue(a.save(policy, "guard-test"))
            assertFalse(b.save(policy, "guard-test"))
            assertEquals(1, b.overview().policy.revision)
            assertTrue(a.count("login", 1, 60))
            assertFalse(b.count("login", 1, 60))
            suspend fun attempt(i: Int) = try {
                (if (i % 2 == 0) a else b).reserveMail("mail-$i")
                true
            } catch (_: Limited) { false }
            val results = (1..8).map { async(Dispatchers.Default) { attempt(it) } }.awaitAll()
            assertEquals(2, results.count { it })
            val recipient = "mail-${results.indexOfFirst { it } + 1}"
            assertFalse(assertFailsWith<Limited> { b.reserveMail(recipient) }.busy)
            assertTrue(assertFailsWith<Limited> { a.reserveMail("new") }.busy)
            // Test the rolling hour independently of the minute window and UTC day.
            db.execute("UPDATE t_security_mail SET sent_at = sent_at - 120000").getOrThrow()
            assertTrue(b.save(a.overview().policy.copy(mailHour = 2), "guard-test"))
            assertTrue(assertFailsWith<Limited> { a.reserveMail("new") }.busy)
            db.execute("DELETE FROM t_security_mail").getOrThrow()
            a.reserveMail("recipient1")
            b.reserveMail("recipient2")
            assertTrue(a.save(b.overview().policy.copy(mailDay = 2), "guard-test"))
            assertTrue(b.overview().mailWarning)
            assertTrue(assertFailsWith<Limited> { b.reserveMail("recipient3") }.busy)
            val ids = (1..6).map { async(Dispatchers.Default) {
                (if (it % 2 == 0) a else b).claim("user", TransferKind.DOWNLOAD)
            } }.awaitAll().filterNotNull()
            assertEquals(2, ids.size)
            assertTrue(a.renew(ids.first()))
            a.sample(SecuritySample(20, 3, Pressure.BUSY, true))
            b.sample(SecuritySample(5, 1, Pressure.NORMAL, false))
            val overview = a.overview()
            assertEquals(25, overview.requests)
            assertEquals(4, overview.limited)
            assertEquals(2, overview.mailToday)
            assertEquals(2, overview.downloading)
            assertEquals(1, overview.dataInstances)
            assertEquals(Pressure.BUSY, overview.pressure)
            b.release(ids.first())
            assertFalse(a.renew(ids.first()))
            assertNotNull(a.claim("user", TransferKind.DOWNLOAD))
            db.execute("UPDATE t_security_transfer SET expires = 0").getOrThrow()
            assertEquals(0, a.overview().downloading)
            assertTrue(a.save(overview.policy.copy(emergency = true), "guard-test"))
            assertTrue(b.sample(SecuritySample(0, 0, Pressure.NORMAL, false)).policy.emergency)
            assertFailsWith<Limited> { b.reserveMail("new") }
        } finally { reset() }
    }
}
