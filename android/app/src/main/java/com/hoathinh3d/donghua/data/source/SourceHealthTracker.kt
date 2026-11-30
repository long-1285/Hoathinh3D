package com.hoathinh3d.donghua.data.source

import com.hoathinh3d.donghua.core.AppCacheRegistry
import com.hoathinh3d.donghua.core.BoundedLruCache

/**
 * Theo dõi độ ổn định và độ trễ gần nhất của từng máy chủ phát trong phiên dùng app
 * để tự động né máy chủ vừa gặp sự cố mạng/CDN trong cửa sổ 5 phút.
 */
object SourceHealthTracker {
    private const val HEALTH_TTL_MS = 5L * 60L * 1000L

    data class HealthSnapshot(
        val consecutiveFailures: Int,
        val lastLatencyMs: Long
    )

    private val cache = BoundedLruCache<String, HealthSnapshot>(64)

    init {
        AppCacheRegistry.register { clearAll ->
            if (clearAll) cache.clear() else cache.trimToFraction(0.5f)
        }
    }

    internal fun normalizeKey(serverName: String?): String {
        return (serverName ?: "")
            .trim()
            .lowercase()
            .replace(Regex("""\s+"""), " ")
    }

    fun recordSuccess(serverName: String?, latencyMs: Long = 0L, nowMs: Long = System.currentTimeMillis()) {
        val key = normalizeKey(serverName)
        if (key.isEmpty()) return
        cache.put(
            key,
            HealthSnapshot(consecutiveFailures = 0, lastLatencyMs = latencyMs.coerceAtLeast(0L)),
            ttlMs = HEALTH_TTL_MS,
            nowMs = nowMs
        )
    }

    fun recordFailure(serverName: String?, nowMs: Long = System.currentTimeMillis()) {
        val key = normalizeKey(serverName)
        if (key.isEmpty()) return
        val prev = cache.get(key, nowMs)?.consecutiveFailures ?: 0
        cache.put(
            key,
            HealthSnapshot(consecutiveFailures = (prev + 1).coerceAtMost(10), lastLatencyMs = Long.MAX_VALUE),
            ttlMs = HEALTH_TTL_MS,
            nowMs = nowMs
        )
    }

    fun failurePenalty(serverName: String?, nowMs: Long = System.currentTimeMillis()): Int {
        val key = normalizeKey(serverName)
        if (key.isEmpty()) return 0
        return cache.get(key, nowMs)?.consecutiveFailures ?: 0
    }

    fun clear() {
        cache.clear()
    }
}
