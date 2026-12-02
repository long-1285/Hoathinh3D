package com.hoathinh3d.donghua.player

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.hoathinh3d.donghua.data.model.ExtensionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Bộ điều phối Dịch & Thuyết minh Tiếng Việt thời gian thực (2 Tầng):
 * - Tầng 1: Đọc/dịch trực tiếp từ phụ đề `.srt`/`.vtt` hoặc track `onCues()` bằng Android TTS + Audio Ducking.
 * - Tầng 2: Khi không có sub mềm (Raw/Hardsub) và có AI Worker URL, gọi cuốn chiếu từng đoạn 40s từ FastAPI Worker.
 */
class AiDubManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val cacheDir: File,
    private val onStatusChanged: (String) -> Unit,
    private val onLiveSubtitleText: (String?) -> Unit,
    private val onDuckVolume: (Float) -> Unit,
    private val onNotifyMessage: (String) -> Unit
) {
    companion object {
        private const val CHUNK_DURATION_SEC = 40
        private val VI_LOCALE = Locale("vi", "VN")
    }

    private var config = ExtensionSettings()
    private var movieSlug = "movie"
    private var episodeNum = 1
    private var streamUrl = ""
    private var streamHeaders: Map<String, String> = emptyMap()

    private var subtitleCues: List<DubCue> = emptyList()
    private val workerChunkCues = ConcurrentHashMap<Long, List<DubCue>>()
    private val inFlightChunks = HashSet<Long>()
    private val failedChunkCooldown = ConcurrentHashMap<Long, Long>()

    private var currentActiveCueKey = ""
    private var lastLiveSubText: String? = null
    private var lastPositionMs = 0L
    private var statusText = "Đang tắt"

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsSupportsVi = false
    private var warnedMissingViTts = false

    private var mediaPlayer: MediaPlayer? = null
    private var isSpeaking = false
    private var activeWorkJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var restoreDuckRunnable: Runnable? = null

    fun currentStatusText(): String = statusText

    fun updateConfig(nextExt: ExtensionSettings) {
        val voiceChanged = config.aiDubVoice != nextExt.aiDubVoice
        val workerChanged = config.aiDubWorkerUrl != nextExt.aiDubWorkerUrl
        val enabledChanged = config.aiDubEnabled != nextExt.aiDubEnabled
        config = nextExt

        if (!nextExt.aiDubEnabled) {
            stopCurrentSpeech()
            setLiveSubtitle(null)
            updateStatus("Đang tắt")
            return
        }

        if (voiceChanged || workerChanged) {
            workerChunkCues.clear()
            inFlightChunks.clear()
            failedChunkCooldown.clear()
            currentActiveCueKey = ""
        }
        if (enabledChanged || subtitleCues.isEmpty()) {
            ensureTtsInitialized()
            maybeTranslateSubtitleCues()
        }
        refreshIdleStatus()
    }

    fun attachEpisodeContext(
        movieSlug: String,
        episodeNum: Int,
        streamUrl: String,
        streamHeaders: Map<String, String>,
        rawSubtitleText: String?
    ) {
        stopCurrentSpeech()
        activeWorkJob?.cancel()
        this.movieSlug = movieSlug.ifBlank { "movie" }
        this.episodeNum = episodeNum.coerceAtLeast(1)
        this.streamUrl = streamUrl
        this.streamHeaders = streamHeaders
        this.workerChunkCues.clear()
        this.inFlightChunks.clear()
        this.failedChunkCooldown.clear()
        this.currentActiveCueKey = ""
        setLiveSubtitle(null)

        subtitleCues = if (!rawSubtitleText.isNullOrBlank()) {
            SubtitleDubHelper.parseSrtOrVttCues(rawSubtitleText)
        } else {
            emptyList()
        }

        if (config.aiDubEnabled) {
            ensureTtsInitialized()
            maybeTranslateSubtitleCues()
            refreshIdleStatus()
        } else {
            updateStatus("Đang tắt")
        }
    }

    fun updateRawSubtitleText(rawSubtitleText: String?) {
        val parsed = if (!rawSubtitleText.isNullOrBlank()) {
            SubtitleDubHelper.parseSrtOrVttCues(rawSubtitleText)
        } else {
            emptyList()
        }
        subtitleCues = parsed
        currentActiveCueKey = ""
        if (config.aiDubEnabled) {
            maybeTranslateSubtitleCues()
            refreshIdleStatus()
        }
    }

    fun onLiveTrackCueText(rawLine: String, positionMs: Long, playbackSpeed: Float) {
        if (!config.aiDubEnabled || rawLine.isBlank()) return
        // Chỉ dùng nhánh live track khi chưa có danh sách sub rời & chưa có chunk Tầng 2
        if (subtitleCues.isNotEmpty() || workerChunkCues.isNotEmpty()) return
        val clean = SubtitleDubHelper.cleanSubtitleLine(rawLine)
        if (clean.isBlank()) return
        val key = "track_${positionMs / 2500L}_${clean.hashCode()}"
        if (key == currentActiveCueKey) return
        currentActiveCueKey = key

        if (SubtitleDubHelper.looksVietnamese(clean)) {
            setLiveSubtitle(clean)
            speakViaTts(clean, 2800L, playbackSpeed)
            return
        }
        if (config.aiDubLlmApiKey.isNotBlank() || config.aiDubWorkerUrl.isNotBlank()) {
            val cue = DubCue(id = 0, startMs = positionMs, endMs = positionMs + 3200L, sourceText = clean)
            scope.launch {
                val translated = AiDubWorkerClient.translateCueBatch(
                    cues = listOf(cue),
                    rawWorkerUrl = config.aiDubWorkerUrl,
                    llmApiKey = config.aiDubLlmApiKey,
                    llmModel = config.aiDubLlmModel
                ).firstOrNull()?.translatedText?.takeIf { it.isNotBlank() } ?: clean
                if (!config.aiDubEnabled || currentActiveCueKey != key) return@launch
                setLiveSubtitle(translated)
                speakViaTts(translated, 3200L, playbackSpeed)
            }
        }
    }

    fun onPlaybackTick(positionMs: Long, isPlaying: Boolean, playbackSpeed: Float) {
        lastPositionMs = positionMs
        if (!config.aiDubEnabled) return
        if (!isPlaying) {
            if (isSpeaking) stopCurrentSpeech()
            return
        }

        // Tầng 1: Ưu tiên đọc từ phụ đề `.srt`/`.vtt` nếu đã có
        if (subtitleCues.isNotEmpty()) {
            val cue = SubtitleDubHelper.findActiveCueAt(subtitleCues, positionMs)
            if (cue == null) {
                setLiveSubtitle(null)
                return
            }
            val textToSpeak = cue.translatedText?.takeIf { it.isNotBlank() } ?: cue.sourceText
            setLiveSubtitle(textToSpeak)
            val cueKey = "sub_${cue.id}_${cue.startMs}"
            if (cueKey != currentActiveCueKey) {
                currentActiveCueKey = cueKey
                val isVi = SubtitleDubHelper.looksVietnamese(textToSpeak)
                if (isVi) {
                    speakViaTts(textToSpeak, (cue.endMs - cue.startMs).coerceAtLeast(1000L), playbackSpeed)
                }
            }
            return
        }

        // Tầng 2: Gọi AI Dub Worker theo phân đoạn 40s cho phim Hardsub / Raw
        val workerBase = SubtitleDubHelper.normalizeWorkerBaseUrl(config.aiDubWorkerUrl)
        if (workerBase.isEmpty() || streamUrl.isBlank()) {
            refreshIdleStatus()
            return
        }

        val chunkStartSec = SubtitleDubHelper.computeChunkStartSec(positionMs, CHUNK_DURATION_SEC)
        ensureWorkerChunkRequested(chunkStartSec)

        // Prefetch đoạn kế tiếp khi đã phát qua ~65% đoạn hiện tại (25s)
        val chunkElapsedSec = (positionMs / 1000L) - chunkStartSec
        if (chunkElapsedSec >= 24L) {
            ensureWorkerChunkRequested(chunkStartSec + CHUNK_DURATION_SEC)
        }

        val cues = workerChunkCues[chunkStartSec] ?: return
        val cue = SubtitleDubHelper.findActiveCueAt(cues, positionMs, toleranceMs = 220L)
        if (cue == null) {
            setLiveSubtitle(null)
            return
        }
        val viText = cue.translatedText?.takeIf { it.isNotBlank() } ?: cue.sourceText
        setLiveSubtitle(viText)
        val cueKey = "wrk_${chunkStartSec}_${cue.id}_${cue.startMs}"
        if (cueKey != currentActiveCueKey) {
            currentActiveCueKey = cueKey
            val audioUrl = cue.audioUrl
            if (!audioUrl.isNullOrBlank()) {
                playWorkerAudioCue(audioUrl, viText, (cue.endMs - cue.startMs).coerceAtLeast(1000L), playbackSpeed, cueKey)
            } else if (viText.isNotBlank()) {
                speakViaTts(viText, (cue.endMs - cue.startMs).coerceAtLeast(1000L), playbackSpeed)
            }
        }
    }

    fun onSeek(targetMs: Long) {
        lastPositionMs = targetMs
        currentActiveCueKey = ""
        stopCurrentSpeech()
        setLiveSubtitle(null)
        if (config.aiDubEnabled && subtitleCues.isEmpty()) {
            val workerBase = SubtitleDubHelper.normalizeWorkerBaseUrl(config.aiDubWorkerUrl)
            if (workerBase.isNotEmpty() && streamUrl.isNotBlank()) {
                val targetChunk = SubtitleDubHelper.computeChunkStartSec(targetMs, CHUNK_DURATION_SEC)
                ensureWorkerChunkRequested(targetChunk)
            }
        }
    }

    fun onPauseOrStop() {
        stopCurrentSpeech()
    }

    fun release() {
        stopCurrentSpeech()
        activeWorkJob?.cancel()
        activeWorkJob = null
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        AiDubWorkerClient.clearClipCache(cacheDir)
    }

    private fun ensureTtsInitialized() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(VI_LOCALE) ?: TextToSpeech.LANG_NOT_SUPPORTED
                ttsSupportsVi = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        mainHandler.post { enterSpeechDuck() }
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post { scheduleExitSpeechDuck() }
                    }

                    @Deprecated("Deprecated in API 21")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { scheduleExitSpeechDuck() }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        mainHandler.post { scheduleExitSpeechDuck() }
                    }
                })
                ttsReady = true
            } else {
                ttsReady = false
                ttsSupportsVi = false
            }
        }
    }

    private fun maybeTranslateSubtitleCues() {
        val rawCues = subtitleCues
        if (rawCues.isEmpty()) return
        val sample = rawCues.take(8).joinToString(" ") { it.sourceText }
        if (SubtitleDubHelper.looksVietnamese(sample)) {
            updateStatus("Tầng 1: Đang thuyết minh từ phụ đề Việt (${rawCues.size} câu)")
            return
        }
        val canTranslate = SubtitleDubHelper.normalizeWorkerBaseUrl(config.aiDubWorkerUrl).isNotEmpty() ||
            config.aiDubLlmApiKey.isNotBlank()
        if (!canTranslate) {
            updateStatus("Phụ đề ngoại ngữ — hãy nhập LLM API Key hoặc URL AI Worker để dịch")
            return
        }
        activeWorkJob?.cancel()
        activeWorkJob = scope.launch {
            updateStatus("Tầng 1: Đang dịch phụ đề sang tiếng Việt...")
            val translated = ArrayList<DubCue>(rawCues.size)
            for (i in rawCues.indices step 35) {
                val batch = rawCues.subList(i, minOf(i + 35, rawCues.size))
                val outBatch = AiDubWorkerClient.translateCueBatch(
                    cues = batch,
                    rawWorkerUrl = config.aiDubWorkerUrl,
                    llmApiKey = config.aiDubLlmApiKey,
                    llmModel = config.aiDubLlmModel
                )
                translated.addAll(outBatch)
                if (!config.aiDubEnabled) return@launch
                subtitleCues = translated + rawCues.subList(translated.size, rawCues.size)
            }
            updateStatus("Tầng 1: Đã dịch & sẵn sàng thuyết minh (${subtitleCues.size} câu)")
        }
    }

    private fun ensureWorkerChunkRequested(chunkStartSec: Long) {
        if (workerChunkCues.containsKey(chunkStartSec) || inFlightChunks.contains(chunkStartSec)) return
        val lastFailAt = failedChunkCooldown[chunkStartSec] ?: 0L
        if (System.currentTimeMillis() - lastFailAt < 20_000L) return
        inFlightChunks.add(chunkStartSec)
        if (SubtitleDubHelper.computeChunkStartSec(lastPositionMs, CHUNK_DURATION_SEC) == chunkStartSec) {
            updateStatus("Tầng 2: Đang dịch & tạo giọng đoạn ${chunkStartSec}s–${chunkStartSec + CHUNK_DURATION_SEC}s...")
        }
        scope.launch {
            val res = AiDubWorkerClient.requestDubChunk(
                rawWorkerUrl = config.aiDubWorkerUrl,
                m3u8Url = streamUrl,
                headers = streamHeaders,
                movieSlug = movieSlug,
                episodeNum = episodeNum,
                startSec = chunkStartSec,
                durationSec = CHUNK_DURATION_SEC,
                voice = config.aiDubVoice,
                whisperApiKey = config.aiDubWhisperApiKey,
                llmApiKey = config.aiDubLlmApiKey,
                llmModel = config.aiDubLlmModel
            )
            inFlightChunks.remove(chunkStartSec)
            res.onSuccess { cues ->
                workerChunkCues[chunkStartSec] = cues
                updateStatus("Tầng 2: Sẵn sàng thuyết minh AI (${chunkStartSec}s • ${cues.size} câu)")
                // Tải trước nhẹ 3 clip đầu của chunk
                withContext(Dispatchers.IO) {
                    cues.take(3).forEach { c ->
                        c.audioUrl?.takeIf { it.isNotBlank() }?.let { url ->
                            AiDubWorkerClient.downloadAudioClipCached(url, cacheDir)
                        }
                    }
                }
            }.onFailure { err ->
                failedChunkCooldown[chunkStartSec] = System.currentTimeMillis()
                updateStatus("Lỗi AI Worker: ${err.message.orEmpty().take(70)}")
            }
        }
    }

    private fun playWorkerAudioCue(
        audioUrl: String,
        fallbackText: String,
        windowMs: Long,
        playbackSpeed: Float,
        cueKey: String
    ) {
        scope.launch {
            val file = AiDubWorkerClient.downloadAudioClipCached(audioUrl, cacheDir)
            if (!config.aiDubEnabled || currentActiveCueKey != cueKey) return@launch
            if (file == null || !file.exists()) {
                speakViaTts(fallbackText, windowMs, playbackSpeed)
                return@launch
            }
            withContext(Dispatchers.Main) {
                if (!config.aiDubEnabled || currentActiveCueKey != cueKey) return@withContext
                runCatching {
                    tts?.stop()
                    val mp = mediaPlayer ?: MediaPlayer().also { mediaPlayer = it }
                    mp.reset()
                    mp.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    mp.setDataSource(file.absolutePath)
                    mp.setOnPreparedListener { player ->
                        if (!config.aiDubEnabled || currentActiveCueKey != cueKey) {
                            player.stop()
                            scheduleExitSpeechDuck()
                            return@setOnPreparedListener
                        }
                        enterSpeechDuck()
                        player.start()
                    }
                    mp.setOnCompletionListener {
                        scheduleExitSpeechDuck()
                    }
                    mp.setOnErrorListener { _, _, _ ->
                        scheduleExitSpeechDuck()
                        true
                    }
                    mp.prepareAsync()
                }.onFailure {
                    scheduleExitSpeechDuck()
                    speakViaTts(fallbackText, windowMs, playbackSpeed)
                }
            }
        }
    }

    private fun speakViaTts(text: String, windowMs: Long, playbackSpeed: Float) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val engine = tts
        if (engine == null || !ttsReady) {
            ensureTtsInitialized()
            return
        }
        if (!ttsSupportsVi) {
            if (!warnedMissingViTts) {
                warnedMissingViTts = true
                onNotifyMessage("Thiết bị thiếu gói giọng Tiếng Việt (vào Cài đặt máy bật Google TTS hoặc nối AI Worker)")
            }
            return
        }
        runCatching {
            val rate = SubtitleDubHelper.computeSpeechRate(clean, windowMs, playbackSpeed)
            engine.setSpeechRate(rate)
            engine.setPitch(if (config.aiDubVoice == "male") 0.88f else 1.04f)
            engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "hh3d_${System.currentTimeMillis()}")
        }
    }

    private fun stopCurrentSpeech() {
        restoreDuckRunnable?.let { mainHandler.removeCallbacks(it) }
        restoreDuckRunnable = null
        runCatching { tts?.stop() }
        runCatching {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.reset()
            }
        }
        if (isSpeaking) {
            isSpeaking = false
            onDuckVolume(1.0f)
        }
    }

    private fun enterSpeechDuck() {
        restoreDuckRunnable?.let { mainHandler.removeCallbacks(it) }
        restoreDuckRunnable = null
        isSpeaking = true
        val target = (config.aiDubBgVolume / 100f).coerceIn(0.10f, 0.80f)
        onDuckVolume(target)
    }

    private fun scheduleExitSpeechDuck() {
        restoreDuckRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            isSpeaking = false
            onDuckVolume(1.0f)
        }
        restoreDuckRunnable = r
        mainHandler.postDelayed(r, 240L)
    }

    private fun setLiveSubtitle(text: String?) {
        val clean = text?.trim()?.takeIf { it.isNotEmpty() }
        if (clean == lastLiveSubText) return
        lastLiveSubText = clean
        onLiveSubtitleText(clean)
    }

    private fun refreshIdleStatus() {
        if (!config.aiDubEnabled) {
            updateStatus("Đang tắt")
            return
        }
        val hasWorker = SubtitleDubHelper.normalizeWorkerBaseUrl(config.aiDubWorkerUrl).isNotEmpty()
        val msg = when {
            subtitleCues.isNotEmpty() -> "Tầng 1: Thuyết minh từ phụ đề (${subtitleCues.size} câu)"
            hasWorker -> "Tầng 2: Sẵn sàng thuyết minh AI từ luồng phát"
            else -> "Chưa có sub mềm — nhập URL AI Worker để dịch phim Hardsub/Raw"
        }
        updateStatus(msg)
    }

    private fun updateStatus(msg: String) {
        if (statusText == msg) return
        statusText = msg
        onStatusChanged(msg)
    }
}
