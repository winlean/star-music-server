package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.security.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlin.test.*

internal class GuardFixture : GuardStore {
    var policy = SecurityPolicy()
    var claimed = 0
    var mail = 0
    var denied = false
    var state = Pressure.NORMAL
    override suspend fun sample(sample: SecuritySample): GuardState {
        state = sample.level
        return GuardState(policy, state)
    }
    override suspend fun overview() = SecurityOverview(policy, 0, 0, mail, 0, 0, 0, state, 0)
    override suspend fun save(policy: SecurityPolicy, adminId: String): Boolean {
        if (policy.revision != this.policy.revision) return false
        this.policy = policy.copy(revision = policy.revision + 1)
        return true
    }
    override suspend fun count(subject: String, limit: Int, seconds: Int) = true
    override suspend fun reserveMail(recipient: String) { mail++ }
    override suspend fun claim(account: String, kind: TransferKind): String? {
        if (denied) return null
        claimed++
        return "lease"
    }
    override suspend fun renew(id: String) = true
    override suspend fun release(id: String) { claimed-- }
}

class SecurityGuardTest {
    @Test
    fun trustsOnlyTheConfiguredDirectProxy() {
        val peer = "192.0.2.10"
        val proxies = setOf(peer)
        val chain = "198.51.100.5, 203.0.113.11"
        assertEquals("203.0.113.11", clientAddress(peer, proxies, chain))
        assertEquals("192.0.2.3", clientAddress("192.0.2.3", proxies, chain))
        assertEquals(peer, clientAddress(peer, proxies, "invalid"))
        assertEquals(peer, clientAddress(peer, proxies, null))
    }

    @Test
    fun rejectsExcessBeforeRoutingButKeepsOtherBudgetAvailable() = testApplication {
        val guard = SecurityGuard(GuardFixture(), { 1L })
        application {
            installSecurity(guard)
            routing {
                get("/api/admin/test") { call.respondText("ok") }
                get("/api/test") { call.respondText("ok") }
            }
        }
        repeat(40) { assertEquals(200, client.get("/api/admin/test").status.value) }
        val response = client.get("/api/admin/test")
        assertEquals(429, response.status.value)
        assertEquals("1", response.headers["Retry-After"])
        assertEquals(200, client.get("/api/test").status.value)
    }

    @Test
    fun unavailableStoreRejectsNewWorkButPreservesCancellation() = runBlocking {
        val store = object : GuardStore by GuardFixture() {
            override suspend fun reserveMail(recipient: String) { error("store unavailable") }
            override suspend fun claim(account: String, kind: TransferKind): String? {
                if (account == "cancelled") throw CancellationException()
                error("store unavailable")
            }
        }
        val guard = SecurityGuard(store, { 0L }, maxStreams = 1)
        assertTrue(assertFailsWith<Limited> { guard.reserve("a@example.test") }.busy)
        assertTrue(assertFailsWith<Limited> { guard.transfer("a", TransferKind.PLAY) {} }.busy)
        assertFailsWith<CancellationException> { guard.transfer("cancelled", TransferKind.PLAY) {} }
        Unit
    }

    @Test
    fun ignoresUntrustedForwardingAndResetsWindow() = testApplication {
        var time = 50_000L
        val guard = SecurityGuard(GuardFixture(), { time })
        application {
            installSecurity(guard)
            routing {
                get("/login") {
                    guard.sensitive(call, "login", 1, 60)
                    call.respondText("ok")
                }
            }
        }
        assertEquals(200, client.get("/login") { header("X-Forwarded-For", "192.0.2.1") }.status.value)
        val limited = client.get("/login") { header("X-Forwarded-For", "192.0.2.2") }
        assertEquals(429, limited.status.value)
        assertEquals("60", limited.headers["Retry-After"])
        time += 60_000
        assertEquals(200, client.get("/login").status.value)
    }

    @Test
    fun searchAndOrdinaryWindowsAreIndependentPerAccount() = runBlocking {
        val guard = SecurityGuard(GuardFixture(), { 1L })
        repeat(30) { guard.account("a", true) }
        assertFailsWith<Limited> { guard.account("a", true) }
        repeat(89) { guard.account("a", false) }
        assertFailsWith<Limited> { guard.account("a", false) }
        guard.account("b", true)
    }

    @Test
    fun passwordWorkReservesAdminCapacityAndReleasesOnCancellation() = runBlocking {
        val guard = SecurityGuard(GuardFixture(), { 1L })
        val jobs = List(4) {
            launch(start = CoroutineStart.UNDISPATCHED) { guard.passwordWork(false) { awaitCancellation() } }
        }
        assertTrue(assertFailsWith<Limited> { guard.passwordWork(false) {} }.busy)
        assertEquals(1, guard.passwordWork(true) { 1 })
        jobs.forEach { it.cancelAndJoin() }
        assertEquals(2, guard.passwordWork(false) { 2 })
    }

    @Test
    fun cancellationReleasesNodeAndSharedPermits() = runBlocking {
        val store = GuardFixture()
        val guard = SecurityGuard(store, { 1L }, mediaBps = 1000, maxStreams = 1)
        val started = CompletableDeferred<Unit>()
        val first = launch {
            guard.transfer("a", TransferKind.PLAY) { started.complete(Unit); awaitCancellation() }
        }
        started.await()
        assertTrue(assertFailsWith<Limited> { guard.transfer("b", TransferKind.PLAY) {} }.busy)
        first.cancelAndJoin()
        assertEquals(0, store.claimed)
        store.denied = true
        assertFalse(assertFailsWith<Limited> { guard.transfer("b", TransferKind.DOWNLOAD) {} }.busy)
        store.denied = false
        guard.transfer("b", TransferKind.PLAY) {}
        assertEquals(0, store.claimed)
    }

    @Test
    fun automaticAndManualProtectionKeepPlaybackAvailable() = runBlocking {
        var time = 0L
        val store = GuardFixture()
        val guard = SecurityGuard(store, { time }, mediaBps = 8000)
        guard.bytes(4800)
        time += 5000
        guard.sync()
        assertEquals(Pressure.EMERGENCY, store.state)
        assertTrue(assertFailsWith<Limited> { guard.allow(TransferKind.UPLOAD) }.busy)
        guard.allow(TransferKind.PLAY)
        repeat(2) { time += 5000; guard.sync() }
        assertEquals(Pressure.EMERGENCY, store.state)
        repeat(7) { time += 5000; guard.sync() }
        assertEquals(Pressure.NORMAL, store.state)
        guard.allow(TransferKind.UPLOAD)
        store.policy = SecurityPolicy(emergency = true, automatic = false)
        guard.sync()
        assertFailsWith<Limited> { guard.registration() }
        assertFailsWith<Limited> { guard.reserve("user@example.test") }
        assertFailsWith<Limited> { guard.allow(TransferKind.DOWNLOAD) }
        guard.allow(TransferKind.PLAY)
        Unit
    }
}
