package com.hoathinh3d.donghua.core

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Bộ nhớ đệm LRU giới hạn số phần tử + TTL thuần Kotlin (chạy ổn định cả trên JVM test lẫn Android API 23+).
 */
class BoundedLruCache<K, V>(
    private val maxEntries: Int
) {
    private data class Entry<V>(val value: V, val expiresAtMs: Long)

    private val lock = Any()
    private val map = object : LinkedHashMap<K, Entry<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean {
            return size > maxEntries.coerceAtLeast(1)
        }
    }

    fun get(key: K, nowMs: Long = System.currentTimeMillis()): V? {
        synchronized(lock) {
            val hit = map[key] ?: return null
            if (hit.expiresAtMs > 0L && hit.expiresAtMs <= nowMs) {
                map.remove(key)
                return null
            }
            return hit.value
        }
    }

    fun put(key: K, value: V, ttlMs: Long = 0L, nowMs: Long = System.currentTimeMillis()) {
        val expiresAt = if (ttlMs > 0L) nowMs + ttlMs else Long.MAX_VALUE
        synchronized(lock) {
            map[key] = Entry(value, expiresAt)
        }
    }

    fun remove(key: K) {
        synchronized(lock) {
            map.remove(key)
        }
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
        }
    }

    fun trimToFraction(keepRatio: Float) {
        synchronized(lock) {
            if (map.isEmpty()) return
            val targetSize = (map.size * keepRatio.coerceIn(0f, 1f)).toInt()
            val it = map.entries.iterator()
            while (map.size > targetSize && it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }

    fun size(): Int = synchronized(lock) { map.size }
}

/**
 * Trung tâm quản lý các cache trong RAM để tự động thu gọn khi thiết bị yếu (MiTV4) báo thiếu RAM.
 */
object AppCacheRegistry {
    private val trimHandlers = CopyOnWriteArrayList<(clearAll: Boolean) -> Unit>()

    fun register(handler: (clearAll: Boolean) -> Unit) {
        trimHandlers.addIfAbsent(handler)
    }

    fun onTrimMemory(clearAll: Boolean) {
        for (handler in trimHandlers) {
            runCatching { handler(clearAll) }
        }
    }
}
