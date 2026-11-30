package com.hoathinh3d.donghua.data.offline

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hoathinh3d.donghua.R
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.StreamResult
import com.hoathinh3d.donghua.data.source.KKPhimSourceProvider
import com.hoathinh3d.donghua.data.source.NguonCSourceProvider
import com.hoathinh3d.donghua.data.source.Phim500SourceProvider
import com.hoathinh3d.donghua.data.source.VsmovSourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.Serializable
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Service tải HLS Offline chạy nền bền bỉ (không bị hủy khi người dùng thoát MovieDetailActivity).
 * Hỗ trợ xếp hàng tải 1 tập hoặc tải hàng loạt nhiều tập liên tiếp trên mọi nguồn hỗ trợ HLS.
 */
class OfflineDownloadService : Service() {

    data class DownloadTaskPayload(
        val donghuaId: String,
        val title: String,
        val poster: String,
        val episodeNum: Int,
        val serverName: String,
        val episode: EpisodeItem
    ) : Serializable

    data class DownloadUiState(
        val activeDonghuaId: String = "",
        val activeEpisodeNum: Int = -1,
        val progressPct: Int = 0,
        val queuedCount: Int = 0,
        val statusText: String = "",
        val lastError: String? = null
    )

    companion object {
        private const val CHANNEL_ID = "hh3d_offline_download"
        private const val NOTIF_ID = 3501
        private const val EXTRA_TASKS = "extra_tasks"
        private const val ACTION_CANCEL_ALL = "com.hoathinh3d.donghua.action.CANCEL_OFFLINE_DOWNLOADS"

        private val _progressState = MutableStateFlow(DownloadUiState())
        val progressState: StateFlow<DownloadUiState> = _progressState

        fun enqueue(context: Context, tasks: List<DownloadTaskPayload>) {
            if (tasks.isEmpty()) return
            val intent = Intent(context, OfflineDownloadService::class.java).apply {
                putExtra(EXTRA_TASKS, ArrayList(tasks))
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                runCatching { context.startService(intent) }
            }
        }

        fun cancelAll(context: Context) {
            val intent = Intent(context, OfflineDownloadService::class.java).apply {
                action = ACTION_CANCEL_ALL
            }
            runCatching { context.startService(intent) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ConcurrentLinkedQueue<DownloadTaskPayload>()
    private val pendingKeys: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private var workerJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_ALL) {
            queue.clear()
            pendingKeys.clear()
            workerJob?.cancel()
            workerJob = null
            updateProgressState(DownloadUiState(statusText = "Đã hủy hàng đợi tải offline"))
            stopForegroundSafe()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        promoteForegroundSafe("Đang chuẩn bị tải tập phim offline...", 0)

        @Suppress("DEPRECATION", "UNCHECKED_CAST")
        val tasks = intent?.getSerializableExtra(EXTRA_TASKS) as? ArrayList<DownloadTaskPayload>
        if (!tasks.isNullOrEmpty()) {
            for (t in tasks) {
                val key = HlsOfflineManager.buildEpisodeKey(t.donghuaId, t.episodeNum)
                if (pendingKeys.add(key)) {
                    queue.add(t)
                }
            }
        }
        startWorkerIfNeeded()
        return START_NOT_STICKY
    }

    private suspend fun resolveEpisodeStream(ep: EpisodeItem): StreamResult {
        if (ep.linkM3u8.contains(".m3u8", ignoreCase = true) || ep.linkM3u8.contains("/stream-plain", ignoreCase = true)) {
            return StreamResult(linkM3u8 = ep.linkM3u8)
        }
        val playUrl = ep.wpPageUrl.orEmpty().ifBlank { ep.linkEmbed }
        return when {
            ep.wpServerType == Phim500SourceProvider.SERVER_TYPE_500PHIM -> {
                Phim500SourceProvider.resolveStreamResult(playUrl, context = applicationContext)
            }
            ep.wpServerType == NguonCSourceProvider.SERVER_TYPE_NGUONC -> {
                NguonCSourceProvider.resolveStreamResult(playUrl, context = applicationContext)
            }
            ep.wpServerType == KKPhimSourceProvider.SERVER_TYPE_KKPHIM -> {
                KKPhimSourceProvider.resolveStreamResult(playUrl, context = applicationContext)
            }
            ep.wpServerType == VsmovSourceProvider.SERVER_TYPE_VSMOV -> {
                val embedUrl = ep.linkEmbed.ifBlank { ep.wpPageUrl.orEmpty() }
                VsmovSourceProvider.resolveStreamResult(embedUrl, context = applicationContext)
            }
            ep.wpServerType?.startsWith("now:") == true && !ep.wpPageUrl.isNullOrBlank() -> {
                YanHh3dNowScraper.resolveStream(
                    watchPageUrl = ep.wpPageUrl,
                    serverKey = ep.wpServerType,
                    refererBase = ep.wpBaseUrl ?: YanHh3dNowScraper.YAN_NOW_BASE
                )
            }
            !ep.wpServerType.isNullOrBlank() && ep.wpPostId != null -> {
                YanHh3dScraper.resolveStream(
                    baseUrl = ep.wpBaseUrl ?: YanHh3dScraper.YAN_BASE,
                    postId = ep.wpPostId,
                    epSlug = ep.slug,
                    serverType = ep.wpServerType
                )
            }
            else -> StreamResult(linkM3u8 = ep.linkM3u8)
        }
    }

    private fun startWorkerIfNeeded() {
        if (workerJob?.isActive == true) {
            updateProgressState(_progressState.value.copy(queuedCount = queue.size))
            return
        }
        workerJob = scope.launch {
            var lastErrorMsg: String? = null
            while (true) {
                val task = queue.poll() ?: break
                val key = HlsOfflineManager.buildEpisodeKey(task.donghuaId, task.episodeNum)
                var lastNotifPct = -10
                updateProgressState(
                    DownloadUiState(
                        activeDonghuaId = task.donghuaId,
                        activeEpisodeNum = task.episodeNum,
                        progressPct = 5,
                        queuedCount = queue.size,
                        statusText = "Đang tải ${task.title} - Tập ${task.episodeNum}",
                        lastError = null
                    )
                )
                promoteForegroundSafe("Đang tải ${task.title} • Tập ${task.episodeNum}", 5)

                try {
                    val ep = task.episode
                    val resolved = resolveEpisodeStream(ep)
                    require(resolved.linkM3u8.isNotBlank()) {
                        "Tập ${task.episodeNum} chưa hỗ trợ tải trực tiếp (.m3u8)."
                    }
                    HlsOfflineManager.cacheHlsEpisode(
                        context = applicationContext,
                        donghuaId = task.donghuaId,
                        title = task.title,
                        poster = task.poster,
                        episodeNum = task.episodeNum,
                        episodeName = ep.name.ifBlank { "Tập ${task.episodeNum}" },
                        serverName = task.serverName,
                        streamUrl = resolved.linkM3u8,
                        headers = resolved.headers
                    ) { pct, _ ->
                        updateProgressState(
                            DownloadUiState(
                                activeDonghuaId = task.donghuaId,
                                activeEpisodeNum = task.episodeNum,
                                progressPct = pct,
                                queuedCount = queue.size,
                                statusText = "Đang lưu Tập ${task.episodeNum}: $pct%",
                                lastError = null
                            )
                        )
                        if (pct - lastNotifPct >= 5 || pct >= 100) {
                            lastNotifPct = pct
                            promoteForegroundSafe("${task.title} • Tập ${task.episodeNum} ($pct%)", pct)
                        }
                    }
                } catch (ce: CancellationException) {
                    pendingKeys.remove(key)
                    throw ce
                } catch (t: Throwable) {
                    lastErrorMsg = t.message ?: "Lỗi lưu Tập ${task.episodeNum}"
                    AppDiagnostics.log("OfflineSvc", lastErrorMsg)
                } finally {
                    pendingKeys.remove(key)
                }
            }
            updateProgressState(DownloadUiState(lastError = lastErrorMsg))
            stopForegroundSafe()
            stopSelf()
        }
    }

    private fun updateProgressState(next: DownloadUiState) {
        _progressState.value = next
    }

    private fun canPostNotifications(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Lưu phim xem Offline",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Hiển thị tiến trình lưu tập Hoạt Hình 3D offline"
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun promoteForegroundSafe(content: String, progress: Int) {
        if (!canPostNotifications() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("HoatHinh3D • Lưu Offline")
                .setContentText(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, progress.coerceIn(0, 100), progress <= 0)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    private fun stopForegroundSafe() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    override fun onDestroy() {
        queue.clear()
        pendingKeys.clear()
        workerJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
