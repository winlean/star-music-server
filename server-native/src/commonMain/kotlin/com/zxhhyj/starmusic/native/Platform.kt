package com.zxhhyj.starmusic.native

/**
 * 当前时刻（epoch 毫秒）。
 *
 * 服务端仓储在写 `created_at` / `updated_at` 时用它；放在 commonMain 是为了
 * PostgreSQL 仓储能被 JVM 集成测试直接复用，不把 Native 的 POSIX 依赖带进业务代码。
 */
internal expect fun epochMillis(): Long
