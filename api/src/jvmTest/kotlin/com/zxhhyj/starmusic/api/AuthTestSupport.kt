package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.InMemoryUserRepository
import com.zxhhyj.starmusic.auth.UserRecord
import kotlinx.coroutines.runBlocking

/** 受保护路由会回查账号状态；测试里直接签发的令牌也需要对应账号存在。 */
internal fun seededUsers(now: Long, vararg ids: String): InMemoryUserRepository {
    val repo = InMemoryUserRepository()
    runBlocking {
        ids.forEach { id ->
            repo.insert(UserRecord(id, "$id@example.com", "pw", UserRecord.STATUS_ACTIVE, now))
        }
    }
    return repo
}
