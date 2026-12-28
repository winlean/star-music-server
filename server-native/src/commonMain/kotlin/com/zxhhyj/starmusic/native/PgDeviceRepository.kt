@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.DeviceRecorder
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq

/**
 * 设备记录（`t_device`）。
 *
 * **只记录，不拦截**：产品当前不启用设备数上限。这里做的是"留下痕迹"，
 * 将来把 `DEVICE_LIMIT_ENABLED` 打开时，库里已经有历史设备，不用从零开始判断。
 *
 * `id` 用 `user_id + device_id` 拼出来：同一台设备在不同账号下算不同行，
 * 同一账号重复登录只更新 `last_seen`，不会长出新行。
 */
class PgDeviceRepository(private val db: ReadWriteDatabase) : DeviceRecorder {

    override suspend fun record(userId: String, deviceId: String, now: Long) {
        if (deviceId.isBlank()) return
        val id = "$userId#$deviceId"
        val existing = db.form(DeviceTable)
            .select(DeviceTable.id)
            .where { DeviceTable.id eq id }
            .firstOrNull()
        if (existing != null) {
            db.execSQL("UPDATE t_device SET last_seen = ? WHERE id = ?", listOf(now, id))
        } else {
            db.execSQL(
                "INSERT INTO t_device (id, user_id, last_seen, created_at) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT (id) DO UPDATE SET last_seen = EXCLUDED.last_seen",
                listOf(id, userId, now, now),
            )
        }
    }
}
