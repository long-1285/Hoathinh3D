package com.hoathinh3d.donghua.data.source

import com.hoathinh3d.donghua.core.AppCacheRegistry
import com.hoathinh3d.donghua.core.BoundedLruCache
import java.net.URI

/**
 * Theo dõi độ ổn định và độ trễ (EWMA) gần nhất của từng máy chủ phát & từng CDN host trong phiên dùng app
 * để tự động né máy chủ/CDN vừa gặp sự cố mạng hoặc phản hồi chậm trong cửa sổ 5 phút.
 */
object SourceHealthTracker {
    private const val HEALTH_TTL_MS = 5L * 60L * 1000L

    data class HealthSnapshot(
        val consecutiveFailures: Int,
        val lastLatencyMs: Long
    )

    private val healthLock = Any()
    private val cache = BoundedLruCache<String, HealthSnapshot>(64)
    private val hostCache = BoundedLruCache<String, HealthSnapshot>(64)

    init {
        AppCacheRegistry.register { clearAll ->
            if (clearAll) {
                cache.clear()
                hostCache.clear()
            } else {
                cache.trimToFraction(0.5f)
                hostCache.trimToFraction(0.5f)
            }
        }
    }

    internal fun normalizeKey(serverName: String?): String {
        return (serverName ?: "")
            .trim()
            .lowercase()
            .replace(Regex("""\s+"""), " ")
    }

    fun extractHostKey(url: String?): String {
        val clean = url?.trim().orEmpty()
        if (clean.isEmpty()) return ""
        return runCatching {
            URI(clean).host?.lowercase().orEmpty()
        }.getOrDefault("")
    }

    private fun recordSnapshotSuccess(
        targetCache: BoundedLruCache<String, HealthSnapshot>,
        key: String,
        latencyMs: Long,
        nowMs: Long
    ) {
        if (key.isEmpty()) return
        val clamped = latencyMs.coerceAtLeast(0L)
        synchronized(healthLock) {
            val prev = targetCache.get(key, nowMs)?.lastLatencyMs
            val ewmaLatency = if (prev != null && prev > 0L && prev < Long.MAX_VALUE && clamped > 0L) {
                (prev * 7L + clamped * 3L) / 10L
            } else {
                clamped
            }
            targetCache.put(
                key,
                HealthSnapshot(consecutiveFailures = 0, lastLatencyMs = ewmaLatency),
                ttlMs = HEALTH_TTL_MS,
                nowMs = nowMs
            )
        }
    }

    private fun recordSnapshotFailure(
        targetCache: BoundedLruCache<String, HealthSnapshot>,
        key: String,
        nowMs: Long
    ) {
        if (key.isEmpty()) return
        synchronized(healthLock) {
            val prev = targetCache.get(key, nowMs)?.consecutiveFailures ?: 0
            targetCache.put(
                key,
                HealthSnapshot(consecutiveFailures = (prev + 1).coerceAtMost(10), lastLatencyMs = Long.MAX_VALUE),
                ttlMs = HEALTH_TTL_MS,
                nowMs = nowMs
            )
        }
    }

    fun recordSuccess(serverName: String?, latencyMs: Long = 0L, nowMs: Long = System.currentTimeMillis()) {
        recordSnapshotSuccess(cache, normalizeKey(serverName), latencyMs, nowMs)
    }

    fun recordFailure(serverName: String?, nowMs: Long = System.currentTimeMillis()) {
        recordSnapshotFailure(cache, normalizeKey(serverName), nowMs)
    }

    fun failurePenalty(serverName: String?, nowMs: Long = System.currentTimeMillis()): Int {
        val key = normalizeKey(serverName)
        if (key.isEmpty()) return 0
        return cache.get(key, nowMs)?.consecutiveFailures ?: 0
    }

    fun latencyPenalty(serverName: String?, nowMs: Long = System.currentTimeMillis()): Int {
        val key = normalizeKey(serverName)
        if (key.isEmpty()) return 0
        val lat = cache.get(key, nowMs)?.lastLatencyMs ?: return 0
        if (lat <= 0L || lat == Long.MAX_VALUE) return 0
        return when {
            lat >= 4500L -> 3
            lat >= 2500L -> 2
            lat >= 1200L -> 1
            else -> 0
        }
    }

    fun recordHostSuccess(url: String?, latencyMs: Long = 0L, nowMs: Long = System.currentTimeMillis()) {
        recordSnapshotSuccess(hostCache, extractHostKey(url), latencyMs, nowMs)
    }

    fun recordHostFailure(url: String?, nowMs: Long = System.currentTimeMillis()) {
        recordSnapshotFailure(hostCache, extractHostKey(url), nowMs)
    }

    fun hostFailurePenalty(url: String?, nowMs: Long = System.currentTimeMillis()): Int {
        val key = extractHostKey(url)
        if (key.isEmpty()) return 0
        return hostCache.get(key, nowMs)?.consecutiveFailures ?: 0
    }

    fun clear() {
        cache.clear()
        hostCache.clear()
    }
}
