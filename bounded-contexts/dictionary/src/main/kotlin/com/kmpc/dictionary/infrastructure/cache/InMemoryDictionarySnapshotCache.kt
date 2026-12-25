package com.kmpc.dictionary.infrastructure.cache

import com.kmpc.dictionary.application.DictionarySnapshotCache
import com.kmpc.dictionary.domain.ResolvedDictItem
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程内线程安全字典快照缓存。
 *
 * 使用 `platformEpoch` 实现平台基线变更时的 O(1) 全局逻辑失效；
 * 租户变更时仅移除对应 tenantId 前缀的缓存条目。
 */
class InMemoryDictionarySnapshotCache : DictionarySnapshotCache {

    private val platformEpoch = AtomicLong(0L)
    private val store = ConcurrentHashMap<String, Map<String, List<ResolvedDictItem>>>()

    private fun key(tenantId: Long?, locale: String): String =
        "${platformEpoch.get()}:${tenantId ?: "platform"}:$locale"

    override fun get(tenantId: Long?, locale: String): Map<String, List<ResolvedDictItem>>? =
        store[key(tenantId, locale)]

    override fun put(tenantId: Long?, locale: String, snapshot: Map<String, List<ResolvedDictItem>>) {
        store[key(tenantId, locale)] = snapshot
    }

    override fun evictTenant(tenantId: Long) {
        val marker = ":$tenantId:"
        store.keys.removeIf { it.contains(marker) }
    }

    override fun evictAll() {
        platformEpoch.incrementAndGet()
        store.clear()
    }
}
