package com.agent2api.data.store

import androidx.room.withTransaction
import com.agent2api.core.VoucherKvStore
import com.agent2api.core.VoucherKvWrite

/**
 * 合作福利 KV 的 Room 适配：复用现有 `kv` 表（SettingEntity / SettingDao），不新增表、不动 schema。
 * [update] 在单个 Room 事务里完成读-改-写，保证 `voucherClaimedMap` 的领取写入原子（并发领取不丢记录）。
 */
class RoomVoucherKvStore(private val db: AppDatabase) : VoucherKvStore {
    override suspend fun get(key: String): String? = db.settings().get(key)?.value

    override suspend fun put(key: String, value: String) {
        db.settings().put(SettingEntity(key = key, value = value))
    }

    override suspend fun <T> update(key: String, transform: (String?) -> VoucherKvWrite<T>): T =
        db.withTransaction {
            val dao = db.settings()
            val current = dao.get(key)?.value
            val write = transform(current)
            val newValue = write.value
            if (newValue != null) {
                dao.put(SettingEntity(key = key, value = newValue))
            }
            write.result
        }
}
