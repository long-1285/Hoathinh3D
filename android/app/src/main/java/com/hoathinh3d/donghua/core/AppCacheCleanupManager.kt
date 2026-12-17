package com.hoathinh3d.donghua.core

import android.content.Context
import android.os.Looper
import com.bumptech.glide.Glide
import com.hoathinh3d.donghua.player.HlsCacheProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Trình dọn sạch RAM cache & Disk cache toàn diện mỗi khi thoát ứng dụng hoặc dọn thủ công.
 * - Bảo toàn tuyệt đối `filesDir` (Phim Offline HLS) và `shared_prefs` (Lịch sử, Yêu thích, Cài đặt, Nguồn Web).
 * - Bảo vệ tệp APK OTA đang chờ cài đặt khi `preserveUpdateApk = true`.
 */
object AppCacheCleanupManager {
    private const val PREF_LIFECYCLE = "hh3d_cache_lifecycle"
    private const val KEY_PENDING_EXIT_CLEANUP = "pending_exit_cleanup"

    private val isCleaningDisk = AtomicBoolean(false)

    @Volatile
    var preserveUpdateApk: Boolean = false

    fun markSessionActive(context: Context, autoClearEnabled: Boolean) {
        val appCtx = context.applicationContext
        runCatching {
            appCtx.getSharedPreferences(PREF_LIFECYCLE, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_PENDING_EXIT_CLEANUP, autoClearEnabled)
                .apply()
        }
    }

    fun clearPendingFlag(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            appCtx.getSharedPreferences(PREF_LIFECYCLE, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_PENDING_EXIT_CLEANUP, false)
                .apply()
        }
    }

    fun hasPendingExitCleanup(context: Context): Boolean {
        val appCtx = context.applicationContext
        return runCatching {
            appCtx.getSharedPreferences(PREF_LIFECYCLE, Context.MODE_PRIVATE)
                .getBoolean(KEY_PENDING_EXIT_CLEANUP, false)
        }.getOrDefault(false)
    }

    /**
     * Tổng dung lượng cache thực tế trên ổ đĩa (HLS SimpleCache + OkHttp HTTP cache + Glide disk cache + WebView/temp).
     * Không tính dữ liệu Offline trong `filesDir`.
     */
    fun getTotalCacheSizeBytes(context: Context): Long {
        val appCtx = context.applicationContext
        return calculateCacheRootsSize(appCtx.cacheDir, appCtx.externalCacheDir) +
            webViewCacheDirs(appCtx).sumOf { dirSizeBytes(it) }
    }

    private fun webViewCacheDirs(context: Context): List<File> {
        val dataRoot = context.filesDir.parentFile ?: return emptyList()
        val wvDir = File(dataRoot, "app_webview")
        if (!wvDir.exists() || !wvDir.isDirectory) return emptyList()
        return listOf(
            File(wvDir, "Cache"),
            File(wvDir, "Code Cache"),
            File(wvDir, "GPUCache"),
            File(wvDir, "Default/Cache"),
            File(wvDir, "Default/Code Cache"),
            File(wvDir, "Default/GPUCache")
        )
    }

    internal fun calculateCacheRootsSize(cacheDir: File?, externalCacheDir: File?): Long {
        var total = dirSizeBytes(cacheDir)
        if (externalCacheDir != null &&
            (cacheDir == null || externalCacheDir.absolutePath != cacheDir.absolutePath)
        ) {
            total += dirSizeBytes(externalCacheDir)
        }
        return total
    }

    private fun dirSizeBytes(root: File?): Long {
        if (root == null || !root.exists()) return 0L
        return runCatching {
            root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    fun clearRamCaches(context: Context) {
        val appCtx = context.applicationContext
        runCatching { AppCacheRegistry.onTrimMemory(clearAll = true) }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { Glide.get(appCtx).clearMemory() }
        }
        runCatching { HlsCacheProvider.release() }
    }

    fun clearDiskCachesBlocking(
        context: Context,
        keepPendingUpdateApk: Boolean = preserveUpdateApk,
        excludeLiveCacheDirs: Boolean = false
    ): Boolean {
        if (!isCleaningDisk.compareAndSet(false, true)) return true
        val appCtx = context.applicationContext
        return try {
            runCatching { HlsCacheProvider.clearCache(appCtx) }
            runCatching { HttpClientProvider.clearHttpDiskCache() }
            if (Looper.myLooper() != Looper.getMainLooper()) {
                runCatching { Glide.get(appCtx).clearDiskCache() }
            }
            if (!keepPendingUpdateApk) {
                runCatching { AppUpdateChecker.cleanupOldUpdates(appCtx) }
            }
            cleanupCacheDirectories(
                appCtx.cacheDir,
                appCtx.externalCacheDir,
                keepPendingUpdateApk,
                excludeLiveCacheDirs = excludeLiveCacheDirs
            )
            for (wvCache in webViewCacheDirs(appCtx)) {
                runCatching { if (wvCache.exists()) wvCache.deleteRecursively() }
            }
            clearPendingFlag(appCtx)
            true
        } catch (_: Throwable) {
            false
        } finally {
            isCleaningDisk.set(false)
        }
    }

    internal fun cleanupCacheDirectories(
        cacheDir: File?,
        externalCacheDir: File?,
        keepPendingUpdateApk: Boolean,
        excludeLiveCacheDirs: Boolean = false
    ) {
        purgeDirectoryChildren(cacheDir, preserveUpdatesDir = keepPendingUpdateApk, excludeLiveCacheDirs = excludeLiveCacheDirs)
        if (externalCacheDir != null &&
            (cacheDir == null || externalCacheDir.absolutePath != cacheDir.absolutePath)
        ) {
            purgeDirectoryChildren(externalCacheDir, preserveUpdatesDir = keepPendingUpdateApk, excludeLiveCacheDirs = excludeLiveCacheDirs)
        }
    }

    private fun purgeDirectoryChildren(
        dir: File?,
        preserveUpdatesDir: Boolean,
        excludeLiveCacheDirs: Boolean = false
    ) {
        if (dir == null || !dir.exists() || !dir.isDirectory) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            val name = child.name
            if (preserveUpdatesDir && name.equals("updates", ignoreCase = true)) {
                continue
            }
            if (excludeLiveCacheDirs &&
                (name.equals("http_cache", ignoreCase = true) || name.equals("image_manager_disk_cache", ignoreCase = true))
            ) {
                continue
            }
            runCatching {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
        }
    }

    /**
     * Gọi khi thoát App (`MainActivity.onDestroy`, bấm nút Thoát, hoặc `AppExitCleanupService.onTaskRemoved`).
     * Dọn RAM ngay lập tức và đợi luồng IO dọn đĩa tối đa [waitShortMs] ms để tránh bị hệ điều hành cắt ngang.
     */
    fun clearOnAppExit(context: Context, waitShortMs: Long = 450L) {
        val appCtx = context.applicationContext
        clearRamCaches(appCtx)
        val latch = CountDownLatch(1)
        val keepApk = preserveUpdateApk
        Thread({
            try {
                clearDiskCachesBlocking(appCtx, keepPendingUpdateApk = keepApk)
            } finally {
                latch.countDown()
            }
        }, "hh3d-exit-cache-cleanup").start()
        if (waitShortMs > 0L) {
            runCatching { latch.await(waitShortMs, TimeUnit.MILLISECONDS) }
        }
    }

    /**
     * Nếu phiên trước thoát đột ngột (OS kill / nguồn TV tắt ngang) khi đang bật `autoClearCacheOnExit`,
     * cô lập tức thì (`renameTo` O(1)) các thư mục cache cũ sang `.hh3d_stale_*` trước khi OkHttp/Glide/SimpleCache
     * khởi tạo bản mới, rồi mới xóa đệ quy ở luồng nền để tránh race condition xóa đè cache đang dùng.
     */
    fun runStartupCleanupIfNeeded(context: Context, autoClearEnabled: Boolean) {
        val appCtx = context.applicationContext
        if (!autoClearEnabled) {
            clearPendingFlag(appCtx)
            return
        }
        val wasPending = hasPendingExitCleanup(appCtx)
        markSessionActive(appCtx, true)
        if (wasPending) {
            val staleTargets = ArrayList<File>()
            val stamp = System.currentTimeMillis()
            fun quarantineChildren(dir: File?) {
                if (dir == null || !dir.exists() || !dir.isDirectory) return
                val children = dir.listFiles() ?: return
                for ((idx, child) in children.withIndex()) {
                    if (child.name.startsWith(".hh3d_stale_")) {
                        staleTargets.add(child)
                        continue
                    }
                    val renamed = File(dir, ".hh3d_stale_${stamp}_$idx")
                    if (child.renameTo(renamed)) {
                        staleTargets.add(renamed)
                    } else {
                        runCatching {
                            if (child.isDirectory) child.deleteRecursively() else child.delete()
                        }
                    }
                }
            }
            quarantineChildren(appCtx.cacheDir)
            if (appCtx.externalCacheDir != null &&
                appCtx.externalCacheDir?.absolutePath != appCtx.cacheDir?.absolutePath
            ) {
                quarantineChildren(appCtx.externalCacheDir)
            }
            if (staleTargets.isNotEmpty()) {
                Thread({
                    for (stale in staleTargets) {
                        runCatching {
                            if (stale.isDirectory) stale.deleteRecursively() else stale.delete()
                        }
                    }
                }, "hh3d-startup-cleanup").apply {
                    priority = Thread.MIN_PRIORITY
                }.start()
            }
        }
    }
}
