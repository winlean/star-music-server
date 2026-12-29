@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.Sha256
import com.zxhhyj.starmusic.security.*
import io.ktor.server.application.*
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference

enum class TransferKind(val perAccount: Int) { PLAY(3), DOWNLOAD(2), UPLOAD(2), COVER(12) }

data class SecuritySample(val requests: Long, val limited: Long, val level: Pressure, val data: Boolean)
data class GuardState(val policy: SecurityPolicy, val cluster: Pressure = Pressure.NORMAL)

interface GuardStore {
    suspend fun sample(sample: SecuritySample): GuardState
    suspend fun overview(): SecurityOverview
    suspend fun save(policy: SecurityPolicy, adminId: String): Boolean
    suspend fun count(subject: String, limit: Int, seconds: Int): Boolean
    suspend fun reserveMail(recipient: String)
    suspend fun claim(account: String, kind: TransferKind): String?
    suspend fun renew(id: String): Boolean
    suspend fun release(id: String)
}

class Limited(val seconds: Int, val busy: Boolean = false) : RuntimeException()

/** Only short-lived local counters are touched by ordinary requests. */
private class LocalWindows {
    private class Window(val until: Long, var hits: Int)
    private val lock = Mutex()
    private val entries = mutableMapOf<String, Window>()
    private var sweep = 0L

    suspend fun take(key: String, now: Long, limit: Int, duration: Long = 60_000) = lock.withLock {
        if (now >= sweep) {
            entries.entries.removeAll { it.value.until <= now }
            sweep = now + 15_000
        }
        var window = entries[key]
        if (window == null || window.until <= now) {
            if (window == null && entries.size >= 32_768) throw Limited(15, true)
            window = Window(now + duration, 0)
            entries[key] = window
        }
        if (window.hits >= limit) throw Limited(((window.until - now + 999) / 1000).toInt())
        window.hits++
    }
}

internal fun nextPressure(current: Pressure, load: Double): Pressure = when {
    load >= 0.95 || (current == Pressure.EMERGENCY && load >= 0.90) -> Pressure.EMERGENCY
    load >= 0.85 || (current >= Pressure.OVERLOADED && load >= 0.78) -> Pressure.OVERLOADED
    load >= 0.70 || (current > Pressure.NORMAL && load >= 0.60) -> Pressure.BUSY
    else -> Pressure.NORMAL
}

// Caddy appends its direct peer. Never trust client-controlled prefixes.
internal fun clientAddress(peer: String, trusted: Set<String>, forwarded: String?): String {
    if (peer !in trusted) return peer
    return forwarded?.substringAfterLast(',')?.trim()
        ?.takeIf { it.length in 2..45 && it.all { ch -> ch in "0123456789:.abcdefABCDEF" } } ?: peer
}

// Preserve quota refusals and caller cancellation. If the shared store is unavailable,
// refuse new work temporarily without starting a transfer or contacting the mail provider.
private suspend fun <T> admission(block: suspend () -> T): T = try {
    val result = withTimeoutOrNull(5_000) { Result.success(block()) } ?: throw Limited(5, true)
    result.getOrThrow()
} catch (e: Limited) {
    throw e
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    throw Limited(5, true)
}

class SecurityGuard(
    val store: GuardStore,
    private val now: () -> Long,
    private val trustedProxies: Set<String> = emptySet(),
    private val mediaBps: Long? = null,
    private val maxStreams: Int = 160,
) {
    init {
        require(maxStreams in 1..100_000)
        require(mediaBps == null || mediaBps > 0)
    }

    private val local = LocalWindows()
    private val state = AtomicReference(GuardState(SecurityPolicy()))
    private val requests = AtomicLong(0)
    private val limited = AtomicLong(0)
    private val active = TransferKind.entries.associateWith { AtomicInt(0) }
    private val streams = AtomicInt(0)
    private val sent = AtomicLong(0)
    private var sampled = now()
    private var pressure = Pressure.NORMAL
    private var recovering = 0
    private val level = AtomicReference(Pressure.NORMAL)
    private val update = Mutex()
    private val passwords = Semaphore(4)
    private val adminPasswords = Semaphore(1)

    // Bound concurrent password work independently of how many addresses are active.
    internal suspend fun <T> passwordWork(admin: Boolean, block: suspend () -> T): T {
        val pool = if (admin) adminPasswords else passwords
        if (!pool.tryAcquire()) throw Limited(3, true)
        try {
            return block()
        } finally {
            pool.release()
        }
    }

    fun recordLimit() { limited.fetchAndAdd(1) }
    fun bytes(count: Long) { sent.fetchAndAdd(count) }

    // One sampler per process. Hold a lower level for three samples before recovering.
    suspend fun sync() = update.withLock {
        val time = now()
        if (mediaBps != null && time > sampled) {
            val load = maxOf(sent.exchange(0L) * 8000.0 / (time - sampled) / mediaBps, streams.load().toDouble() / maxStreams)
            val next = nextPressure(pressure, load)
            if (next >= pressure || ++recovering >= 3) {
                pressure = if (next < pressure) Pressure.entries[pressure.ordinal - 1] else next
                recovering = 0
            }
            level.store(pressure)
            sampled = time
        }
        val snapshot = SecuritySample(requests.load(), limited.load(), pressure, mediaBps != null)
        state.store(store.sample(snapshot))
        requests.fetchAndAdd(-snapshot.requests)
        limited.fetchAndAdd(-snapshot.limited)
    }

    private fun pressure(s: GuardState): Pressure = when {
        s.policy.emergency -> Pressure.EMERGENCY
        !s.policy.automatic -> Pressure.NORMAL
        mediaBps == null -> s.cluster
        else -> level.load()
    }

    suspend fun ingress(call: ApplicationCall) {
        val path = call.request.path()
        if (path == "/api/health" || path == MEDIA_HEALTH_PATH) return
        requests.fetchAndAdd(1)
        val time = now()
        // Reserve a separate budget for management and recovery.
        if (path.startsWith("/api/admin/")) local.take("admin", time, 40, 1000)
        else local.take("all", time, 400, 1000)
        local.take("ip:" + source(call), time, if (mediaBps == null) 600 else 1800)
    }

    private fun source(call: ApplicationCall): String = clientAddress(
        call.request.local.remoteAddress, trustedProxies, call.request.headers.getAll("X-Forwarded-For")?.lastOrNull(),
    )

    suspend fun sensitive(call: ApplicationCall, action: String, limit: Int, seconds: Int) {
        val key = action + ":" + Sha256.hex(source(call).encodeToByteArray())
        local.take(key, now(), limit, seconds * 1000L)
        if (!admission { store.count(key, limit, seconds) }) throw Limited(seconds)
    }

    suspend fun account(id: String, search: Boolean) {
        local.take("user:$id", now(), 120)
        if (search) local.take("search:$id", now(), 30)
    }

    fun registration() {
        val s = state.load()
        if (!s.policy.registration || pressure(s) == Pressure.EMERGENCY) throw Limited(60, true)
    }

    suspend fun reserve(email: String) {
        val s = state.load()
        if (!s.policy.mail || pressure(s) == Pressure.EMERGENCY) throw Limited(60, true)
        admission { store.reserveMail(Sha256.hex(email.encodeToByteArray())) }
    }

    fun allow(kind: TransferKind) {
        val s = state.load()
        if (kind == TransferKind.DOWNLOAD && !s.policy.downloads ||
            kind == TransferKind.UPLOAD && !s.policy.uploads ||
            (kind == TransferKind.DOWNLOAD || kind == TransferKind.UPLOAD) && pressure(s) >= Pressure.OVERLOADED
        ) throw Limited(15, true)
    }

    suspend fun <T> transfer(account: String, kind: TransferKind, work: suspend () -> T): T {
        allow(kind)
        val audio = kind == TransferKind.PLAY || kind == TransferKind.DOWNLOAD
        val counter = active.getValue(kind)
        val current = counter.fetchAndAdd(1) + 1
        val total = if (audio) streams.fetchAndAdd(1) + 1 else 0
        try {
            val busy = pressure(state.load()) >= Pressure.BUSY
            val cap = when (kind) {
                TransferKind.UPLOAD -> if (busy) 4 else 8
                TransferKind.DOWNLOAD -> (maxStreams / if (busy) 8 else 4).coerceAtLeast(1)
                TransferKind.PLAY -> maxStreams
                TransferKind.COVER -> 64
            }
            if (current > cap || total > maxStreams) throw Limited(5, true)
            // Allow a previous seek/track to finish cancellation, never exceed the hard limit.
            val id = admission { store.claim(account, kind) } ?: if (kind == TransferKind.PLAY) {
                delay(200)
                admission { store.claim(account, kind) }
            } else null
            if (id == null) throw Limited(2)
            try {
                return coroutineScope {
                    val heartbeat = launch {
                        while (true) {
                            delay(20_000)
                            if (withTimeoutOrNull(5_000) { store.renew(id) } != true) error("Transfer lease expired")
                        }
                    }
                    try { work() } finally { heartbeat.cancel() }
                }
            } finally {
                withContext(NonCancellable) {
                    try { withTimeoutOrNull(2_000) { store.release(id) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { println("[security] transfer lease will expire") }
                }
            }
        } finally {
            if (audio) streams.fetchAndAdd(-1)
            counter.fetchAndAdd(-1)
        }
    }
}

private val guardKey = AttributeKey<SecurityGuard>("star-security")
internal val ApplicationCall.guard get() = application.attributes.getOrNull(guardKey)

internal suspend fun <T> ApplicationCall.passwordWork(admin: Boolean = false, block: suspend () -> T): T {
    val security = guard ?: return block()
    return security.passwordWork(admin, block)
}

internal suspend fun <T> ApplicationCall.protect(account: String, kind: TransferKind, work: suspend () -> T): T {
    val security = guard ?: return work()
    return security.transfer(account, kind, work)
}

fun Application.installSecurity(guard: SecurityGuard) {
    installApiPlugins()
    attributes.put(guardKey, guard)
    intercept(ApplicationCallPipeline.Plugins) { guard.ingress(call) }
    launch {
        while (true) {
            delay(5_000)
            try { guard.sync() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { println("[security] unable to refresh policy and metrics") }
        }
    }
}
