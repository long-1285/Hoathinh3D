package com.hoathinh3d.donghua.core

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Service nhẹ (không phải foreground service, không hiện thông báo) dùng để bắt sự kiện
 * người dùng vuốt tắt ứng dụng khỏi màn hình Đa nhiệm (Recent Apps -> `onTaskRemoved`)
 * và dọn sạch toàn bộ cache/bộ nhớ đệm ngay lập tức nếu `autoClearCacheOnExit` đang bật.
 */
class AppExitCleanupService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        runCatching {
            PrefsStore.init(applicationContext)
            PrefsStore.flushPendingWrites(sync = true)
            val settings = PrefsStore.getSettings()
            if (settings.autoClearCacheOnExit) {
                AppCacheCleanupManager.clearOnAppExit(applicationContext, waitShortMs = 1200L)
            }
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        fun syncState(context: Context, enabled: Boolean) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, AppExitCleanupService::class.java)
            if (enabled) {
                runCatching { appCtx.startService(intent) }
            } else {
                runCatching { appCtx.stopService(intent) }
            }
        }
    }
}
