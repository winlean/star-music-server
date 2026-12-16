package com.zxhhyj.starmusic.auth

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AdminAuthTest {

    private val now = 1_800_000_000_000L
    private val secret = "admin-token-secret-0123456789abcdef"
    private val hasher = object : PasswordHasher {
        override suspend fun hash(raw: String): String = "h:$raw"
        override suspend fun verify(raw: String, stored: String): Boolean = stored == "h:$raw"
    }
    private var randomCounter = 0
    private val random = object : RandomSource {
        override fun bytes(size: Int) = ByteArray(size) { (++randomCounter).toByte() }
    }
    private val accounts = InMemoryAdminAccountRepository()
    private val service = AdminAuthService(
        accounts = accounts,
        hasher = hasher,
        access = AccessToken(secret, 8 * 60 * 60 * 1000),
        random = random,
    )

    private val email = "root@example.com"
    private val password = "a-very-strong-password"

    private suspend fun ownerLogin(): AdminSession {
        service.ensureBootstrap(email, password, now)
        return service.login(email, password, now)
    }

    @Test
    fun bootstrapCreatesOwnerAndLoginIssuesRole() = runBlocking<Unit> {
        assertTrue(service.ensureBootstrap(email, password, now))
        val session = service.login(email, password, now)
        assertEquals(AdminAccount.ROLE_OWNER, session.role)
        val principal = service.authenticate(session.accessToken, now)
        assertEquals(AdminAccount.ROLE_OWNER, principal.role)
        assertTrue(principal.canWrite)
        assertTrue(principal.canManageAdmins)
    }

    @Test
    fun logoutInvalidatesAllIssuedTokensImmediately() = runBlocking<Unit> {
        val session = ownerLogin()
        assertNotNull(service.authenticate(session.accessToken, now))
        service.logout(session.adminId)
        assertFailsWith<AuthError.InvalidSession> { service.authenticate(session.accessToken, now) }
    }

    @Test
    fun changePasswordInvalidatesOldTokenAndReturnsFreshOne() = runBlocking<Unit> {
        val session = ownerLogin()
        val fresh = service.changePassword(session.adminId, password, "another-strong-password-1", now + 1)
        assertFailsWith<AuthError.InvalidSession> { service.authenticate(session.accessToken, now + 1) }
        assertEquals(email, service.authenticate(fresh.accessToken, now + 1).email)
        assertFailsWith<AuthError.WrongPassword> {
            service.changePassword(session.adminId, password, "another-strong-password-2", now + 2)
        }
    }

    @Test
    fun loginLocksAfterFiveFailures() = runBlocking<Unit> {
        service.ensureBootstrap(email, password, now)
        repeat(5) {
            assertFailsWith<AuthError.WrongPassword> { service.login(email, "wrong-password-xx", now) }
        }
        assertFailsWith<AuthError.TooManyLoginAttempts> { service.login(email, password, now) }
        // 窗口过后恢复
        assertNotNull(service.login(email, password, now + 16 * 60 * 1000))
    }

    @Test
    fun totpMustBeEnabledWithValidCodeAndRequiredAtLogin() = runBlocking<Unit> {
        val session = ownerLogin()
        val (totpSecret, uri) = service.beginTotpSetup(session.adminId)
        assertTrue(uri.contains(totpSecret))
        assertFailsWith<AuthError.TotpInvalid> {
            service.enableTotp(session.adminId, totpSecret, "000000", now)
        }
        val code = Totp.code(totpSecret, now)
        assertTrue(service.enableTotp(session.adminId, totpSecret, code, now))
        assertFailsWith<AuthError.TotpInvalid> { service.login(email, password, now) }
        assertFailsWith<AuthError.TotpInvalid> { service.login(email, password, now, "111111") }
        val withTotp = service.login(email, password, now, code)
        assertTrue(withTotp.totpEnabled)
        assertTrue(service.disableTotp(session.adminId, password))
        assertNotNull(service.login(email, password, now))
    }

    @Test
    fun onlyOwnerCanManageAdminsAndLastOwnerIsProtected() = runBlocking<Unit> {
        val owner = service.authenticate(ownerLogin().accessToken, now)
        val admin = service.createAdmin(owner, "op@example.com", "operator-password-1", AdminAccount.ROLE_ADMIN, now)
        assertEquals(AdminAccount.ROLE_ADMIN, admin.role)
        val adminSession = service.login("op@example.com", "operator-password-1", now)
        val operator = service.authenticate(adminSession.accessToken, now)
        assertFalse(operator.canManageAdmins)
        assertFailsWith<AuthError.Forbidden> {
            service.createAdmin(operator, "x@example.com", "operator-password-2", AdminAccount.ROLE_VIEWER, now)
        }
        assertFailsWith<AuthError.Forbidden> { service.deleteAdmin(owner, owner.id) }
        assertFailsWith<AuthError.Forbidden> { service.updateAdmin(owner, owner.id, AdminAccount.ROLE_ADMIN, null) }
        // 再建一个 owner 后可以降级第一个 owner
        val second = service.createAdmin(owner, "owner2@example.com", "owner-two-password", AdminAccount.ROLE_OWNER, now)
        assertEquals(AdminAccount.ROLE_ADMIN, service.updateAdmin(owner, second.id, AdminAccount.ROLE_ADMIN, null).role)
        assertTrue(service.deleteAdmin(owner, second.id))
    }

    @Test
    fun disabledAdminCannotLoginOrUseToken() = runBlocking<Unit> {
        val session = ownerLogin()
        val owner = service.authenticate(session.accessToken, now)
        val admin = service.createAdmin(owner, "op@example.com", "operator-password-1", AdminAccount.ROLE_ADMIN, now)
        val adminSession = service.login("op@example.com", "operator-password-1", now)
        service.updateAdmin(owner, admin.id, null, disabled = true)
        assertFailsWith<AuthError.InvalidSession> { service.authenticate(adminSession.accessToken, now) }
        assertFailsWith<AuthError.UserDisabled> { service.login("op@example.com", "operator-password-1", now) }
        service.resetAdminPassword(owner, admin.id, "operator-password-2")
        assertTrue(service.adminAccounts().any { it.id == admin.id })
    }

    @Test
    fun passwordPolicyIsAppliedToAdminPasswords() = runBlocking<Unit> {
        val session = ownerLogin()
        assertFailsWith<AuthError.WeakPassword> {
            service.changePassword(session.adminId, password, "short", now)
        }
        val owner = service.authenticate(session.accessToken, now)
        assertFailsWith<AuthError.WeakPassword> {
            service.createAdmin(owner, "op@example.com", "123456789012", AdminAccount.ROLE_ADMIN, now)
        }
    }
}
