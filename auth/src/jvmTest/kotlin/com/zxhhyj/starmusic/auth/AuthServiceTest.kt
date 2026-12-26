package com.zxhhyj.starmusic.auth

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private class FakeClock(var now: Long = 1_700_000_000_000) : Clock {
    override fun nowMillis(): Long = now
    fun advance(millis: Long) { now += millis }
}

/** 确定性随机源：每次调用产生不同的字节，但序列可复现。 */
private class FakeRandom : RandomSource {
    private var counter = 0
    override fun bytes(size: Int): ByteArray = ByteArray(size) { (counter++).toByte() }
}

/** 假哈希器：用 SHA-256 摘要模拟「不可逆」，这样测试才能验证服务层没有把明文存进去。 */
private class FakeHasher : PasswordHasher {
    private fun digest(raw: String) = "h:" + Sha256.hex(raw.encodeToByteArray())
    override suspend fun hash(raw: String): String = digest(raw)
    override suspend fun verify(raw: String, stored: String): Boolean = stored == digest(raw)
}

private class Fixture {
    val clock = FakeClock()
    val users = InMemoryUserRepository()
    val sessions = InMemorySessionRepository()
    val codes = InMemoryCodeRepository()
    val service = AuthService(
        users = users,
        sessions = sessions,
        codes = codes,
        hasher = FakeHasher(),
        clock = clock,
        random = FakeRandom(),
    )

    suspend fun registerUser(email: String = "a@b.com", password: String = "correct horse battery"): AuthResult {
        val code = service.requestCode(email, CodePurpose.REGISTER)
        return service.register(email, code, password, deviceId = "dev-1")
    }
}

class Sha256Test {

    @Test
    fun knownVectors() {
        // NIST 测试向量
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256.hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Sha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
    }

    @Test
    fun base64UrlHasNoPaddingOrUnsafeChars() {
        val encoded = Base64Url.encode(ByteArray(48) { it.toByte() })
        assertFalse(encoded.contains("="))
        assertFalse(encoded.contains("+"))
        assertFalse(encoded.contains("/"))
    }
}

class PasswordPolicyTest {

    private val policy = PasswordPolicy()

    @Test
    fun rejectsShort() {
        assertEquals(PasswordCheck.TooShort, policy.check("short"))
        assertEquals(PasswordCheck.TooShort, policy.check("12345678901"))
    }

    @Test
    fun rejectsCommon() {
        assertEquals(PasswordCheck.TooCommon, policy.check("passwordpassword"))
        assertEquals(PasswordCheck.TooCommon, policy.check("aaaaaaaaaaaaaa"))
    }

    @Test
    fun acceptsPassphrase() {
        assertEquals(PasswordCheck.Ok, policy.check("correct horse battery"))
        assertEquals(PasswordCheck.Ok, policy.check("今天天气不错我想听一整天的歌"))
    }
}

class AuthServiceRegisterTest {

    @Test
    fun registerSucceeds() = runBlocking<Unit> {
        val f = Fixture()
        val result = f.registerUser()
        assertTrue(result.userId.isNotEmpty())
        // 访问令牌现在是「payload.签名」：可校验、无状态，长度不再是固定 43
        assertTrue(result.accessToken.contains('.'), result.accessToken)
        assertEquals(result.userId, f.service.authenticate(result.accessToken))
        assertNotEquals(result.accessToken, result.refreshToken)
    }

    @Test
    fun registerStoresOnlyHash() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser(password = "correct horse battery")
        val stored = f.users.findByEmail("a@b.com")!!.passwordHash
        assertFalse(stored.contains("correct horse battery"))
    }

    @Test
    fun wrongCodeRejected() = runBlocking<Unit> {
        val f = Fixture()
        f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        assertFailsWith<AuthError.CodeWrong> {
            f.service.register("a@b.com", "000000", "correct horse battery", "dev-1")
        }
    }

    @Test
    fun expiredCodeRejected() = runBlocking<Unit> {
        val f = Fixture()
        val code = f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        f.clock.advance(11 * 60 * 1000)
        assertFailsWith<AuthError.CodeExpired> {
            f.service.register("a@b.com", code, "correct horse battery", "dev-1")
        }
    }

    @Test
    fun codeIsSingleUse() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser()
        f.clock.advance(61_000)
        val code = f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        // 第一次：验证码被消费，但邮箱已存在
        assertFailsWith<AuthError.EmailTaken> {
            f.service.register("a@b.com", code, "another good password", "dev-2")
        }
        // 第二次：同一个码不可复用
        assertFailsWith<AuthError.CodeMissing> {
            f.service.register("a@b.com", code, "another good password", "dev-3")
        }
    }

    @Test
    fun tooManyAttemptsBurnsCode() = runBlocking<Unit> {
        val f = Fixture()
        val code = f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        repeat(5) {
            assertFailsWith<AuthError.CodeWrong> {
                f.service.register("a@b.com", "999999", "correct horse battery", "dev-1")
            }
        }
        assertFailsWith<AuthError.CodeTooManyAttempts> {
            f.service.register("a@b.com", code, "correct horse battery", "dev-1")
        }
    }

    @Test
    fun weakPasswordRejected() = runBlocking<Unit> {
        val f = Fixture()
        val code = f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        assertFailsWith<AuthError.WeakPassword> {
            f.service.register("a@b.com", code, "abc", "dev-1")
        }
    }

    @Test
    fun duplicateEmailRejected() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser()
        f.clock.advance(61_000)
        assertFailsWith<AuthError.EmailTaken> {
            f.registerUser()
        }
    }

    @Test
    fun emailNormalized() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser(email = "  A@B.Com ")
        assertTrue(f.users.findByEmail("a@b.com") != null)
    }

    @Test
    fun invalidEmailRejected() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<AuthError.InvalidEmail> {
            f.service.requestCode("not-an-email", CodePurpose.REGISTER)
        }
    }
}

class AuthServiceLoginTest {

    @Test
    fun loginSucceeds() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser()
        val result = f.service.login("a@b.com", "correct horse battery", "dev-2")
        assertTrue(result.refreshToken.isNotEmpty())
    }

    @Test
    fun wrongPasswordRejected() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser()
        assertFailsWith<AuthError.WrongPassword> {
            f.service.login("a@b.com", "wrong password here", "dev-2")
        }
    }

    @Test
    fun unknownEmailGivesSameError() = runBlocking<Unit> {
        val f = Fixture()
        // 不暴露「邮箱是否存在」
        assertFailsWith<AuthError.WrongPassword> {
            f.service.login("nobody@b.com", "correct horse battery", "dev-2")
        }
    }

    @Test
    fun locksAfterFiveFailures() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser()
        repeat(5) {
            assertFailsWith<AuthError.WrongPassword> {
                f.service.login("a@b.com", "wrong password here", "dev-2")
            }
        }
        assertFailsWith<AuthError.TooManyLoginAttempts> {
            f.service.login("a@b.com", "correct horse battery", "dev-2")
        }
    }

    @Test
    fun lockExpires() = runBlocking<Unit> {
        val f = Fixture()
        f.registerUser()
        repeat(5) {
            assertFailsWith<AuthError.WrongPassword> {
                f.service.login("a@b.com", "wrong password here", "dev-2")
            }
        }
        f.clock.advance(16 * 60 * 1000)
        val result = f.service.login("a@b.com", "correct horse battery", "dev-2")
        assertTrue(result.refreshToken.isNotEmpty())
    }
}

class SessionTest {

    @Test
    fun refreshRotatesToken() = runBlocking<Unit> {
        val f = Fixture()
        val first = f.registerUser()
        val second = f.service.refresh(first.refreshToken)
        assertNotEquals(first.refreshToken, second.refreshToken)
        // 旧令牌立即失效
        assertFailsWith<AuthError.InvalidSession> {
            f.service.refresh(first.refreshToken)
        }
    }

    @Test
    fun expiredSessionRejected() = runBlocking<Unit> {
        val f = Fixture()
        val result = f.registerUser()
        f.clock.advance(31L * 24 * 60 * 60 * 1000)
        assertFailsWith<AuthError.InvalidSession> {
            f.service.refresh(result.refreshToken)
        }
    }

    @Test
    fun logoutRevokes() = runBlocking<Unit> {
        val f = Fixture()
        val result = f.registerUser()
        f.service.logout(result.refreshToken)
        assertFailsWith<AuthError.InvalidSession> {
            f.service.refresh(result.refreshToken)
        }
    }

    @Test
    fun logoutWithUnknownTokenIsNoop() = runBlocking<Unit> {
        val f = Fixture()
        val a = f.registerUser(email = "a@b.com")
        f.service.logout("not-a-real-token")
        // 别的会话不受影响
        val refreshed = f.service.refresh(a.refreshToken)
        assertTrue(refreshed.refreshToken.isNotEmpty())
    }

    @Test
    fun disabledUserCannotRefresh() = runBlocking<Unit> {
        val f = Fixture()
        val result = f.registerUser()
        f.users.updateStatus(result.userId, UserRecord.STATUS_DISABLED)
        assertFailsWith<AuthError.UserDisabled> {
            f.service.refresh(result.refreshToken)
        }
    }

    @Test
    fun revokeAllSessions() = runBlocking<Unit> {
        val f = Fixture()
        val a = f.registerUser()
        val b = f.service.login("a@b.com", "correct horse battery", "dev-2")
        f.service.revokeAllSessions(a.userId)
        assertFailsWith<AuthError.InvalidSession> { f.service.refresh(a.refreshToken) }
        assertFailsWith<AuthError.InvalidSession> { f.service.refresh(b.refreshToken) }
    }

    @Test
    fun codeResendRateLimited() = runBlocking<Unit> {
        val f = Fixture()
        f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        assertFailsWith<AuthError.CodeTooFrequent> {
            f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        }
        f.clock.advance(61_000)
        val second = f.service.requestCode("a@b.com", CodePurpose.REGISTER)
        assertTrue(second.isNotEmpty())
    }
}
