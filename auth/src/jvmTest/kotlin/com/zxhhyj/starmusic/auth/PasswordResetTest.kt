package com.zxhhyj.starmusic.auth

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PasswordResetTest {

    private val email = "user@example.com"
    private val hasher = object : PasswordHasher {
        override suspend fun hash(raw: String): String = "h:$raw"
        override suspend fun verify(raw: String, stored: String): Boolean = stored == "h:$raw"
    }
    private val users = InMemoryUserRepository()
    private val sessions = InMemorySessionRepository()
    private val codes = InMemoryCodeRepository()
    private val service = AuthService(
        users = users,
        sessions = sessions,
        codes = codes,
        hasher = hasher,
        clock = object : Clock { override fun nowMillis(): Long = 1_800_000_000_000L },
        random = object : RandomSource { override fun bytes(size: Int) = ByteArray(size) { 3 } },
        config = AuthConfig(accessTokenSecret = "0123456789abcdef0123456789abcdef"),
    )

    @Test
    fun resetPasswordConsumesCodeAndRevokesExistingSessions() = runBlocking<Unit> {
        users.insert(UserRecord("u1", email, hasher.hash("old-password-123"), UserRecord.STATUS_ACTIVE, 1L))
        val oldSession = service.login(email, "old-password-123", "d1")
        val code = service.requestCode(email, CodePurpose.RESET)

        service.resetPassword(email, code, "new-password-456")

        assertFailsWith<AuthError.WrongPassword> { service.login(email, "old-password-123", "d1") }
        assertFailsWith<AuthError.InvalidSession> { service.refresh(oldSession.refreshToken) }
        assertEquals("u1", service.login(email, "new-password-456", "d1").userId)
        // 验证码一次性
        assertFailsWith<AuthError.CodeMissing> { service.resetPassword(email, code, "another-password-789") }
    }

    @Test
    fun resetRejectsWrongCodeAndWeakPasswordWithoutChangingPassword() = runBlocking<Unit> {
        users.insert(UserRecord("u1", email, hasher.hash("old-password-123"), UserRecord.STATUS_ACTIVE, 1L))
        val code = service.requestCode(email, CodePurpose.RESET)
        assertFailsWith<AuthError.CodeWrong> { service.resetPassword(email, "000000", "new-password-456") }
        // 输错验证码不会消费它；校验密码策略也不消费，原密码保持可用
        assertFailsWith<AuthError.WeakPassword> { service.resetPassword(email, code, "short") }
        assertEquals("u1", service.login(email, "old-password-123", "d1").userId)
        assertTrue(code.isNotEmpty())
    }

    @Test
    fun disabledUserCannotAuthenticateWithExistingAccessToken() = runBlocking<Unit> {
        users.insert(UserRecord("u1", email, hasher.hash("old-password-123"), UserRecord.STATUS_ACTIVE, 1L))
        val session = service.login(email, "old-password-123", "d1")
        users.updateStatus("u1", UserRecord.STATUS_DISABLED)
        assertFailsWith<AuthError.UserDisabled> { service.authenticate(session.accessToken) }
        assertFailsWith<AuthError.UserDisabled> { service.refresh(session.refreshToken) }
    }
}
