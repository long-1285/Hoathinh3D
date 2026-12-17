package com.hoathinh3d.donghua

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.MemoryCategory
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.cache.InternalCacheDiskCacheFactory
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.request.RequestOptions
import com.hoathinh3d.donghua.core.AppCacheCleanupManager
import com.hoathinh3d.donghua.core.AppCacheRegistry
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.GlideOkHttpUrlLoader
import com.hoathinh3d.donghua.core.HttpClientProvider
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.player.HlsCacheProvider
import java.io.InputStream

class HoatHinhApp : Application() {
    private var startedActivityCount = 0

    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)
        installCrashRecorder()
        PrefsStore.init(this)
        com.hoathinh3d.donghua.core.RemoteSourceConfig.applySavedConfig()
        HttpClientProvider.init(this)
        val isUltraLow = DeviceProfileResolver.isUltraLowRamDevice(this)
        val isLow = DeviceProfileResolver.isLowRamDevice(this)
        com.hoathinh3d.donghua.data.source.MovieRepository.prefer1080pOnUltraLowRam = isUltraLow
        HlsCacheProvider.isUltraLowRamProfile = isUltraLow
        HlsCacheProvider.isLowRamProfile = isLow
        val autoClear = runCatching { PrefsStore.getSettings().autoClearCacheOnExit }.getOrDefault(true)
        AppCacheCleanupManager.runStartupCleanupIfNeeded(this, autoClear)
        registerAppLifecycleCallbacks()

        runCatching {
            initGlideWithCaps(isUltraLow, isLow)
            val glide = Glide.get(this)
            if (isLow) {
                glide.setMemoryCategory(MemoryCategory.LOW)
            }
            glide.registry.replace(
                GlideUrl::class.java,
                InputStream::class.java,
                GlideOkHttpUrlLoader.Factory(HttpClientProvider.okHttpClient)
            )
        }.onFailure { err ->
            AppDiagnostics.log("Glide", "Init error: ${err.message}")
        }
    }

    @SuppressLint("VisibleForTests")
    private fun initGlideWithCaps(isUltraLow: Boolean, isLow: Boolean) {
        val maxDiskBytes = when {
            isUltraLow -> 24L * 1024L * 1024L
            isLow -> 48L * 1024L * 1024L
            else -> 96L * 1024L * 1024L
        }
        val builder = GlideBuilder()
            .setDiskCache(InternalCacheDiskCacheFactory(this, maxDiskBytes))
            .setDefaultRequestOptions(
                RequestOptions().format(
                    if (isLow) DecodeFormat.PREFER_RGB_565 else DecodeFormat.PREFER_ARGB_8888
                )
            )
        Glide.init(this, builder)
    }

    private fun installCrashRecorder() {
        val prefs = getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
        val prev = prefs.getString(KEY_LAST_CRASH, null)
        if (!prev.isNullOrBlank()) {
            AppDiagnostics.log("PrevCrash", prev)
            prefs.edit().remove(KEY_LAST_CRASH).apply()
        }
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val root = throwable.cause ?: throwable
                val topFrame = root.stackTrace.firstOrNull()?.let {
                    "${it.className.substringAfterLast('.')}:${it.lineNumber}"
                }.orEmpty()
                val summary = "${throwable.javaClass.simpleName}: ${throwable.message.orEmpty().take(120)} @ $topFrame"
                prefs.edit().putString(KEY_LAST_CRASH, summary).commit()
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val clearAll = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        if (clearAll) {
            PrefsStore.flushPendingWrites()
        }
        AppCacheRegistry.onTrimMemory(clearAll)
        runCatching {
            Glide.get(this).trimMemory(level)
            if (clearAll) {
                Glide.get(this).clearMemory()
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AppCacheRegistry.onTrimMemory(clearAll = true)
        runCatching { Glide.get(this).clearMemory() }
    }

    private fun registerAppLifecycleCallbacks() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivityCount++
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0 && !activity.isChangingConfigurations) {
                    PrefsStore.flushPendingWrites()
                    val autoClear = runCatching { PrefsStore.getSettings().autoClearCacheOnExit }.getOrDefault(true)
                    if (autoClear) {
                        AppCacheRegistry.onTrimMemory(clearAll = true)
                        runCatching { Glide.get(this@HoatHinhApp).clearMemory() }
                    }
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    override fun onTerminate() {
        super.onTerminate()
        PrefsStore.flushPendingWrites(sync = true)
        val autoClear = runCatching { PrefsStore.getSettings().autoClearCacheOnExit }.getOrDefault(true)
        if (autoClear) {
            AppCacheCleanupManager.clearOnAppExit(this, waitShortMs = 450L)
        } else {
            HlsCacheProvider.release()
        }
    }

    companion object {
        private const val CRASH_PREFS = "hh3d_diag_crash"
        private const val KEY_LAST_CRASH = "last_crash_summary"
    }
}
