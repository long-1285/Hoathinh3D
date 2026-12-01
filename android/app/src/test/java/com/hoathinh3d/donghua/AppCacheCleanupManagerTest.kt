package com.hoathinh3d.donghua

import com.hoathinh3d.donghua.core.AppCacheCleanupManager
import com.hoathinh3d.donghua.core.AppCacheRegistry
import com.hoathinh3d.donghua.core.BoundedLruCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppCacheCleanupManagerTest {

    @Test
    fun cleanupCacheDirectories_clearsAllTempAndMediaCaches_whilePreservingOfflineAndPendingApk() {
        val sandbox = Files.createTempDirectory("hh3d_cache_test").toFile()
        try {
            val cacheDir = File(sandbox, "cache").apply { mkdirs() }
            val extCacheDir = File(sandbox, "ext_cache").apply { mkdirs() }
            val filesDir = File(sandbox, "files").apply { mkdirs() }

            // Tạo giả lập cache HLS, HTTP, Glide, WebView và APK tải dở
            val hlsFile = File(cacheDir, "media3_hls_cache_v2/seg1.exo").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(1024))
            }
            val httpFile = File(cacheDir, "http_cache/journal").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(512))
            }
            val glideFile = File(cacheDir, "image_manager_disk_cache/img.0").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(256))
            }
            val extWebCache = File(extCacheDir, "WebView/tmp.dat").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(128))
            }
            val pendingUpdateApk = File(extCacheDir, "updates/HoatHinh3d-update.apk").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(2048))
            }
            val offlineEpisode = File(filesDir, "offline_hls/ep1/index.m3u8").apply {
                parentFile?.mkdirs()
                writeText("#EXTM3U")
            }

            // Tổng kích thước chỉ tính cacheDir + extCacheDir (không tính filesDir)
            val totalBefore = AppCacheCleanupManager.calculateCacheRootsSize(cacheDir, extCacheDir)
            assertEquals(1024L + 512L + 256L + 128L + 2048L, totalBefore)

            // Khi đang chờ cài đặt APK OTA -> bảo toàn updates/, xóa sạch các cache khác, bảo toàn offline_hls
            AppCacheCleanupManager.cleanupCacheDirectories(cacheDir, extCacheDir, keepPendingUpdateApk = true)
            assertFalse(hlsFile.exists())
            assertFalse(httpFile.exists())
            assertFalse(glideFile.exists())
            assertFalse(extWebCache.exists())
            assertTrue(pendingUpdateApk.exists())
            assertTrue(offlineEpisode.exists())

            // Khi không giữ APK chờ cài -> dọn sạch hoàn toàn cả updates/, cache trở về 0 bytes, offline vẫn nguyên vẹn
            AppCacheCleanupManager.cleanupCacheDirectories(cacheDir, extCacheDir, keepPendingUpdateApk = false)
            assertFalse(pendingUpdateApk.exists())
            assertEquals(0L, AppCacheCleanupManager.calculateCacheRootsSize(cacheDir, extCacheDir))
            assertTrue(offlineEpisode.exists())
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun appCacheRegistry_clearsRegisteredRamCachesOnFullTrim() {
        val ramCache = BoundedLruCache<String, String>(8)
        ramCache.put("k1", "v1", ttlMs = 60_000L)
        ramCache.put("k2", "v2", ttlMs = 60_000L)
        AppCacheRegistry.register { clearAll ->
            if (clearAll) ramCache.clear() else ramCache.trimToFraction(0.5f)
        }
        assertEquals(2, ramCache.size())

        AppCacheRegistry.onTrimMemory(clearAll = true)
        assertEquals(0, ramCache.size())
    }
}
