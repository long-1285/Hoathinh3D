package com.hoathinh3d.donghua.player

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import com.hoathinh3d.donghua.R
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.HttpClientProvider
import com.hoathinh3d.donghua.core.MovieTransferCache
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.core.ThemeManager
import com.hoathinh3d.donghua.core.ThemePalette
import com.hoathinh3d.donghua.data.model.AppSettings
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.model.StreamResult
import com.hoathinh3d.donghua.data.model.WatchProgress
import com.hoathinh3d.donghua.data.source.HtmlStreamExtractor
import com.hoathinh3d.donghua.data.source.KKPhimSourceProvider
import com.hoathinh3d.donghua.data.source.MovieRepository
import com.hoathinh3d.donghua.data.source.NguonCSourceProvider
import com.hoathinh3d.donghua.data.source.Phim500SourceProvider
import com.hoathinh3d.donghua.data.source.SourceHealthTracker
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
import com.hoathinh3d.donghua.databinding.ActivityPlayerBinding
import com.hoathinh3d.donghua.databinding.LayoutPlayerAutonextOverlayBinding
import com.hoathinh3d.donghua.databinding.LayoutPlayerDrawerBinding
import com.hoathinh3d.donghua.databinding.LayoutPlayerErrorOverlayBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_MOVIE = "extra_movie"
        private const val EXTRA_MOVIE_TRANSFER_KEY = "extra_movie_transfer_key"
        private const val EXTRA_EPISODE = "extra_episode"
        private const val EXTRA_SERVER_IDX = "extra_server_idx"
        private const val EXTRA_RESUME_SEC = "extra_resume_sec"
        private const val EXTRA_STORYBOARD_URL = "extra_storyboard_url"
        private const val MAX_AUTO_FAILOVER_HOPS = 5

        fun createIntent(
            context: Context,
            movie: DonghuaMovie,
            episode: Int = 1,
            serverIdx: Int = -1,
            resumeTimeSec: Double = -1.0,
            storyboardUrl: String? = null
        ): Intent {
            val (lightMovie, transferKey) = MovieTransferCache.pack(movie)
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_MOVIE, lightMovie)
                if (transferKey != null) {
                    putExtra(EXTRA_MOVIE_TRANSFER_KEY, transferKey)
                }
                putExtra(EXTRA_EPISODE, episode)
                putExtra(EXTRA_SERVER_IDX, serverIdx)
                putExtra(EXTRA_RESUME_SEC, resumeTimeSec)
                if (!storyboardUrl.isNullOrBlank()) {
                    putExtra(EXTRA_STORYBOARD_URL, storyboardUrl)
                }
            }
        }
    }

    private val viewModel: PlayerViewModel by viewModels()
    private lateinit var binding: ActivityPlayerBinding
    private var drawerBinding: LayoutPlayerDrawerBinding? = null
    private var errorOverlayBinding: LayoutPlayerErrorOverlayBinding? = null
    private var autoNextOverlayBinding: LayoutPlayerAutonextOverlayBinding? = null
    private var drawerController: PlayerDrawerController? = null
    private lateinit var settings: AppSettings
    private lateinit var deviceProfile: ResolvedDeviceProfile
    private lateinit var audioManager: AudioManager

    private var movie: DonghuaMovie
        get() = viewModel.current.movie
        set(value) = viewModel.setMovie(value)
    private var serverGroups: List<ServerGroup>
        get() = viewModel.current.serverGroups
        set(value) = viewModel.setServerGroups(value)
    private var activeServerIdx: Int
        get() = viewModel.current.activeServerIdx
        set(value) = viewModel.setActiveServerIdx(value)
    private var currentEpIdx: Int
        get() = viewModel.current.currentEpIdx
        set(value) = viewModel.setCurrentEpIdx(value)
    private var epRangeIdx: Int
        get() = viewModel.current.epRangeIdx
        set(value) = viewModel.setEpRangeIdx(value)
    private var initialEpisode: Int = 1
    private var initialServerIdx: Int = -1
    private var initialResumeSec: Double = -1.0
    private var pendingResumeSeekMs: Long = -1L
    private var suppressAutoSkipForResume: Boolean = false

    private var exoPlayer: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var hlsMediaSourceFactory: androidx.media3.exoplayer.hls.HlsMediaSource.Factory? = null
    private var seekCoalescer: ZeroDelaySeekCoalescer? = null

    private var isTvProfile = false
    private var isLocked: Boolean
        get() = viewModel.current.isLocked
        set(value) = viewModel.setLocked(value)
    private var isPortraitLocked: Boolean
        get() = viewModel.current.isPortraitLocked
        set(value) = viewModel.setPortraitLocked(value)
    private var isFullscreen: Boolean
        get() = viewModel.current.isFullscreen
        set(value) = viewModel.setFullscreen(value)
    private var showHud: Boolean
        get() = viewModel.current.showHud
        set(value) = viewModel.setShowHud(value)
    private var activeDrawer: PlayerDrawerType
        get() = viewModel.current.activeDrawer
        set(value) = viewModel.setActiveDrawer(value)
    private var aspectMode: AspectMode
        get() = viewModel.current.aspectMode
        set(value) = viewModel.setAspectMode(value)
    private var playbackSpeed: Float
        get() = viewModel.current.playbackSpeed
        set(value) = viewModel.setPlaybackSpeed(value)
    private var seekStep = 10
    private var hasSkippedIntro = false
    private var autoSkippedEpKey: String? = null
    private var skipIntroShownEpKey: String? = null
    private var outroTriggeredEpKey: String? = null
    private var outroCancelledEpKey: String? = null
    private var brightness = 1.0f
    private var lastSeekBarCommitMs = 0L
    private var isUserDraggingSeekBar = false
    private var currentActiveM3u8 = ""
    private var currentStreamMatchedExactServer = true
    private var currentResolvedServerLabel: String? = null
    private var hasCurrentSessionReachedReady = false
    private var retriedCurrentStreamOnce = false
    private var steppedDownCodecOnError = false
    private var autoFailoverHops = 0
    private var activeToast: Toast? = null
    private var skipIntroSec: Int
        get() = viewModel.current.skipIntroSec
        set(value) = viewModel.setSkipIntroSec(value)
    private var skipOutroSec: Int
        get() = viewModel.current.skipOutroSec
        set(value) = viewModel.setSkipOutroSec(value)
    private var lastProgressPersistMs = 0L
    private var lastWatchedMarkedEp = -1
    private var streamLoadStartedAtMs = 0L
    private var externalSubtitleUri: Uri? = null
    private var externalSubtitleMime: String? = null
    private lateinit var palette: ThemePalette
    private val themeAccent: Int get() = palette.accentFrom
    private val themeAccentAlt: Int get() = palette.accentTo
    private val themeAccentFill24: Int
        get() = Color.argb(38, Color.red(themeAccent), Color.green(themeAccent), Color.blue(themeAccent))
    private val themeAccentStroke: Int
        get() = Color.argb(145, Color.red(themeAccent), Color.green(themeAccent), Color.blue(themeAccent))
    private val themeAccentTextOnFill: Int
        get() = if (PlayerUtils.isLightColor(themeAccent)) Color.parseColor("#090D16") else Color.WHITE
    private var baseExternalSubtitleUri: Uri? = null
    private var subtitleOffsetMs = 0L
    @Volatile
    private var externalSubtitleRawText: String? = null
    private var externalSubtitleIsVtt = false
    private val audioDrc = AudioDrcController()
    private var builtInSubtitleEnabled = false
    private var isPickingSubtitle = false

    private val openSubtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        isPickingSubtitle = false
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        attachExternalSubtitle(uri)
    }

    private val failedServerKeys get() = viewModel.failedServerKeys
    private val failedStreamUrls get() = viewModel.failedStreamUrls
    private val resolvedStreams get() = viewModel.resolvedStreams
    private val qualityOptions get() = viewModel.qualityOptions
    private var activeQualityIdx: Int
        get() = viewModel.current.activeQualityIdx
        set(value) = viewModel.setActiveQualityIdx(value)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hudHideRunnable: Runnable? = null
    private var gestureFadeRunnable: Runnable? = null
    private var skipIntroHideRunnable: Runnable? = null
    private var seekThumbHideRunnable: Runnable? = null
    private var rippleLeftHideRunnable: Runnable? = null
    private var rippleRightHideRunnable: Runnable? = null
    private var sleepTimerMinutes: Int
        get() = viewModel.current.sleepTimerMinutes
        set(value) = viewModel.setSleepTimer(value, sleepTimerEndAtMs)
    private var sleepTimerEndAtMs: Long
        get() = viewModel.current.sleepTimerEndAtMs
        set(value) = viewModel.setSleepTimer(sleepTimerMinutes, value)
    private var sleepTimerRunnable: Runnable? = null
    private data class CachedSprite(val bitmap: android.graphics.Bitmap, val sampleSize: Int)

    private var storyboardCues: List<StoryboardCue> = emptyList()
    private val storyboardSprites = android.util.LruCache<String, CachedSprite>(2)
    private val storyboardRequestedUrls = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    private var seekBarDragOriginMs = 0L
    private var autoNextJob: Job? = null
    private var loadEpisodeJob: Job? = null
    private var preResolveJob: Job? = null
    private var retryStreamJob: Job? = null
    private var decoderRetryRunnable: Runnable? = null
    private var lastFocusedBeforeDrawer: View? = null
    private var lastTopHudFocusId: Int = R.id.btnActionSources
    private var lastBottomHudFocusId: Int = R.id.btnPlayPause
    private var lastHudPosSec: Long = -1L
    private var lastHudDurMs: Long = -1L
    private var lastHudSeekProgress: Int = -1
    private var lastHudBufProgress: Int = -1
    private var lastHudBufferedAheadSec: Long = -1L
    private var lastHudBadgeText: String = ""
    private var cutoutLeftPx = 0
    private var cutoutRightPx = 0
    private var cutoutTopPx = 0
    private var cutoutBottomPx = 0

    // Touch gesture tracking
    private var gestureActive = false
    private var gestureAxis = 0 // 0=none, 1=vertical, 2=horizontal
    private var gestureLeftSide = true
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureStartBrightness = 1.0f
    private var gestureStartVolume = 0
    private var gestureStartVideoMs = 0L
    private var gesturePendingSeekMs = -1L

    private val progressTicker = object : Runnable {
        override fun run() {
            updatePlaybackProgressUi()
            val nextDelay = if (showHud || exoPlayer?.isPlaying == true) 500L else 1000L
            mainHandler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        @Suppress("DEPRECATION")
        val extraMovie = MovieTransferCache.unpack(
            intent.getStringExtra(EXTRA_MOVIE_TRANSFER_KEY),
            intent.getSerializableExtra(EXTRA_MOVIE) as? DonghuaMovie
        )
        if (extraMovie != null) movie = extraMovie
        initialEpisode = intent.getIntExtra(EXTRA_EPISODE, 1).coerceAtLeast(1)
        initialServerIdx = intent.getIntExtra(EXTRA_SERVER_IDX, -1)
        initialResumeSec = intent.getDoubleExtra(EXTRA_RESUME_SEC, -1.0)

        settings = PrefsStore.getSettings()
        deviceProfile = DeviceProfileResolver.resolve(this, settings.deviceMode)
        isTvProfile = deviceProfile == ResolvedDeviceProfile.TV
        palette = ThemeManager.palette(
            themeWire = settings.theme,
            glassBlurPx = settings.glassBlur,
            glassOpacityPct = settings.glassOpacity,
            darkModeWire = settings.darkMode,
            isSystemDark = ThemeManager.isSystemDarkMode(this),
            liteRender = DeviceProfileResolver.shouldUseReducedMotion(this, deviceProfile, settings.reducedMotion)
        )
        seekStep = settings.seekStep.coerceAtLeast(5)
        playbackSpeed = settings.playbackSpeed.coerceIn(0.25f, 2.0f)
        aspectMode = AspectMode.fromWire(settings.aspectRatio)
        skipIntroSec = PrefsStore.getMovieSkipIntroSec(movie.id)
        skipOutroSec = PrefsStore.getMovieSkipOutroSec(movie.id, settings)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        intent.getStringExtra(EXTRA_STORYBOARD_URL)?.trim()?.takeIf { it.isNotEmpty() }?.let { sbUrl ->
            loadStoryboardVtt(sbUrl)
        }

        if (deviceProfile == ResolvedDeviceProfile.MOBILE && !isPortraitLocked) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        enterImmersiveMode()
        ThemeManager.applyEdgeToEdgePadding(binding.playerRoot) { top, bottom, left, right ->
            cutoutTopPx = top
            cutoutBottomPx = bottom
            cutoutLeftPx = left
            cutoutRightPx = right
            applyPlayerCutoutPadding()
        }
        setupDeviceAdaptiveUi()
        initSeekCoalescer()
        initExoPlayer()
        setupControls()
        setupGestures()

        startPlaybackFromCurrentIntent()
        wakeHud()
        binding.btnPlayPause.post { focusDefaultPlayPause() }
        mainHandler.post(progressTicker)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        @Suppress("DEPRECATION")
        val newMovie = MovieTransferCache.unpack(
            intent.getStringExtra(EXTRA_MOVIE_TRANSFER_KEY),
            intent.getSerializableExtra(EXTRA_MOVIE) as? DonghuaMovie
        )
        val newEp = intent.getIntExtra(EXTRA_EPISODE, 1).coerceAtLeast(1)
        val newSrvIdx = intent.getIntExtra(EXTRA_SERVER_IDX, -1)
        val newResume = intent.getDoubleExtra(EXTRA_RESUME_SEC, -1.0)
        if (newMovie != null && newMovie.id == movie.id && newEp == currentEpisodeNum() && newSrvIdx < 0 && newResume <= 0.0) {
            return
        }
        persistWatchProgressNow()
        if (newMovie != null) movie = newMovie
        initialEpisode = newEp
        initialServerIdx = newSrvIdx
        initialResumeSec = newResume
        skipIntroSec = PrefsStore.getMovieSkipIntroSec(movie.id)
        skipOutroSec = PrefsStore.getMovieSkipOutroSec(movie.id, settings)
        resetEpisodeTransientMediaState(preserveExternalSubtitle = false)
        intent.getStringExtra(EXTRA_STORYBOARD_URL)?.trim()?.takeIf { it.isNotEmpty() }?.let { sbUrl ->
            loadStoryboardVtt(sbUrl)
        }
        failedServerKeys.clear()
        failedStreamUrls.clear()
        resolvedStreams.clear()
        autoFailoverHops = 0
        retriedCurrentStreamOnce = false
        lastWatchedMarkedEp = -1
        startPlaybackFromCurrentIntent()
        wakeHud()
    }

    private fun startPlaybackFromCurrentIntent() {
        serverGroups = movie.serverGroups.orEmpty()
        if (serverGroups.isNotEmpty()) {
            val baseServerIdx = if (initialServerIdx in serverGroups.indices) {
                initialServerIdx
            } else {
                MovieRepository.selectPreferredServerIdx(serverGroups, settings.defaultAudio)
            }
            activeServerIdx = MovieRepository.resolveServerIdxForEpisode(
                serverGroups = serverGroups,
                preferredServerIdx = baseServerIdx,
                targetEpNum = initialEpisode
            )
            val eps = serverGroups.getOrNull(activeServerIdx)?.episodes.orEmpty()
            currentEpIdx = PlayerUtils.findEpisodeIdxByNumber(eps, initialEpisode)
            epRangeIdx = currentEpIdx / PlayerUtils.EP_PAGE_SIZE
            loadCurrentEpisodeStream()
        } else {
            currentEpIdx = (initialEpisode - 1).coerceAtLeast(0)
            fetchMovieServersAndStart()
        }
    }

    private fun resetEpisodeTransientMediaState(preserveExternalSubtitle: Boolean = false) {
        if (!preserveExternalSubtitle) {
            baseExternalSubtitleUri = null
            externalSubtitleUri = null
            externalSubtitleMime = null
            externalSubtitleRawText = null
            externalSubtitleIsVtt = false
            subtitleOffsetMs = 0L
        }
        storyboardCues = emptyList()
        storyboardSprites.evictAll()
        storyboardRequestedUrls.clear()
        binding.imgSeekThumb.tag = null
        binding.imgSeekThumb.setTag(R.id.seekThumbCard, null)
        binding.imgSeekPreviewCenter.tag = null
        binding.imgSeekPreviewCenter.setTag(R.id.seekThumbCard, null)
        if (steppedDownCodecOnError) {
            steppedDownCodecOnError = false
            applyVideoTrackConstraintsForCurrentPreset()
        }
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun setupDeviceAdaptiveUi() {
        binding.txtSkipIntroSec.text = "+${skipIntroSec}s"

        if (settings.extensions.aiUpscale && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cm = ColorMatrix().apply {
                setSaturation(1.16f)
                val contrast = 1.08f
                val translate = (-0.5f * contrast + 0.5f) * 255f
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            contrast, 0f, 0f, 0f, translate,
                            0f, contrast, 0f, 0f, translate,
                            0f, 0f, contrast, 0f, translate,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            binding.playerView.setRenderEffect(
                RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm))
            )
        }

        binding.txtRewindSec.text = seekStep.toString()
        binding.txtForwardSec.text = seekStep.toString()
        binding.btnQuickSpeed.text = PlayerUtils.formatSpeedChip(playbackSpeed)
        activeQualityIdx = if (PlayerUtils.isBestQualityPreset(settings.defaultQuality)) -2 else -1

        if (isTvProfile) {
            binding.txtUnlockScreen.text = "Nhấn OK hoặc Back để mở khóa"
            binding.txtSkipIntroLabel.text = "Bỏ qua Intro (OK)"
            drawerBinding?.let { db ->
                val dp = resources.displayMetrics.density
                db.playerDrawer.layoutParams = db.playerDrawer.layoutParams.apply {
                    width = (390 * dp).toInt()
                }
            }
        }

        applyAppThemeToPlayer()
        applyAspectRatioToPlayerView()
        applyResponsivePlayerBars()
        applyPlayerCutoutPadding()
    }

    private fun applyAppThemeToPlayer() {
        val accent = themeAccent
        val accentAlt = themeAccentAlt
        val dp = resources.displayMetrics.density

        // 1. SeekBar progress & thumb theo màu chủ đề của app
        val curProgress = binding.seekBar.progress
        val curSecondary = binding.seekBar.secondaryProgress
        val bgTrack = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * dp
            setColor(Color.parseColor("#4DFFFFFF"))
        }
        val secTrack = ClipDrawable(
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 2f * dp
                setColor(Color.parseColor("#80FFFFFF"))
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL
        )
        val progTrack = ClipDrawable(
            GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(accent, accentAlt)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 2f * dp
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL
        )
        val seekLayers = LayerDrawable(arrayOf(bgTrack, secTrack, progTrack)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.secondaryProgress)
            setId(2, android.R.id.progress)
        }
        binding.seekBar.progressDrawable = seekLayers
        binding.seekBar.progress = curProgress
        binding.seekBar.secondaryProgress = curSecondary

        val thumbFocusSz = ((if (isTvProfile) 24 else 20) * dp).toInt()
        val thumbStrokePx = ((if (isTvProfile) 2.5f else 2f) * dp).toInt().coerceAtLeast(2)
        val thumbFocused = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(thumbFocusSz, thumbFocusSz)
            setColor(accent)
            setStroke(thumbStrokePx, Color.WHITE)
        }
        val thumbPressed = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(thumbFocusSz, thumbFocusSz)
            setColor(accentAlt)
            setStroke(thumbStrokePx, Color.WHITE)
        }
        val thumbNormal = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize((16 * dp).toInt(), (16 * dp).toInt())
            setColor(accent)
        }
        binding.seekBar.thumb = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), thumbFocused)
            addState(intArrayOf(android.R.attr.state_pressed), thumbPressed)
            addState(intArrayOf(), thumbNormal)
        }

        // 2. Focus pills / circles & nút Play nổi bật theo chủ đề (viền rõ nét hơn trên TV)
        val focusStrokePx = ((if (isTvProfile) 2.5f else 1.5f) * dp).toInt().coerceAtLeast(2)
        val focusFillColor = if (isTvProfile) {
            Color.argb(68, Color.red(accent), Color.green(accent), Color.blue(accent))
        } else {
            themeAccentFill24
        }
        fun hudPillBg(): StateListDrawable {
            val r = 10f * dp
            val focused = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = r
                setColor(focusFillColor)
                setStroke(focusStrokePx, accent)
            }
            val pressed = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = r
                setColor(Color.parseColor("#26FFFFFF"))
            }
            val normal = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = r
                setColor(Color.TRANSPARENT)
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(android.R.attr.state_pressed), pressed)
                addState(intArrayOf(), normal)
            }
        }

        fun hudCircleBg(): StateListDrawable {
            val focused = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(if (isTvProfile) 76 else 56, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setStroke(focusStrokePx, accent)
            }
            val pressed = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#26FFFFFF"))
            }
            val normal = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(android.R.attr.state_pressed), pressed)
                addState(intArrayOf(), normal)
            }
        }

        val playFocused = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(accent, accentAlt)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * dp
            setStroke((2.5f * dp).toInt().coerceAtLeast(3), Color.WHITE)
        }
        val playNormal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * dp
            setColor(Color.argb(38, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setStroke((1f * dp).toInt().coerceAtLeast(1), Color.argb(85, 255, 255, 255))
        }
        binding.btnPlayPause.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), playFocused)
            addState(intArrayOf(android.R.attr.state_pressed), playFocused)
            addState(intArrayOf(), playNormal)
        }

        listOf(
            binding.btnActionSources,
            binding.btnLockScreen,
            binding.btnActionAspect,
            binding.btnRewind,
            binding.btnForward,
            binding.btnActionNextEp,
            binding.btnQuickSpeed,
            binding.btnActionEpisodes
        ).forEach { it.background = hudPillBg() }

        listOf(
            binding.btnBack,
            binding.btnFullscreen,
            binding.btnPipOrSpeed
        ).forEach { it.background = hudCircleBg() }

        // 3. Skip Intro, Loading, Gesture HUD, Seek Preview, Auto-Next & Drawer glass
        binding.btnQuickSpeed.setTextColor(accent)
        binding.txtBufferedAhead.setTextColor(accent)
        binding.txtSkipIntroSec.setTextColor(accent)
        binding.imgSkipIntro.setColorFilter(accent)
        binding.btnSkipIntro.background = StateListDrawable().apply {
            val focused = GradientDrawable().apply {
                cornerRadius = 20f * dp
                setColor(Color.parseColor("#E6122436"))
                setStroke((2f * dp).toInt().coerceAtLeast(2), accent)
            }
            val normal = GradientDrawable().apply {
                cornerRadius = 20f * dp
                setColor(Color.parseColor("#CC0B111E"))
                setStroke((1.2f * dp).toInt().coerceAtLeast(2), themeAccentStroke)
            }
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
        binding.btnUnlockScreen.background = drawerItemBackground(
            bgColor = Color.parseColor("#CC0F172A"),
            normalStrokeColor = themeAccentStroke,
            radiusDp = 20f
        )
        binding.loadingProgressBar.indeterminateTintList = ColorStateList.valueOf(accent)
        binding.verticalGestureIcon.setTextColor(accent)
        binding.verticalGestureFill.setBackgroundColor(accent)
        binding.seekPreviewTime.setTextColor(accent)
        binding.txtSeekThumbTime.setTextColor(accent)
        autoNextOverlayBinding?.let { styleAutoNextOverlayBinding(it) }
        errorOverlayBinding?.let { styleErrorOverlayBinding(it) }
        drawerBinding?.let { styleDrawerBinding(it) }
        updateSeekBarFocusAppearance(binding.seekBar.hasFocus())
    }

    private fun updateSeekBarFocusAppearance(hasFocus: Boolean) {
        if (hasFocus) {
            val dp = resources.displayMetrics.density
            binding.timelineRow.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * dp
                setColor(Color.argb(150, 12, 18, 30))
                setStroke(((if (isTvProfile) 2.5f else 1.5f) * dp).toInt().coerceAtLeast(2), themeAccent)
            }
            binding.txtCurrentTime.setTextColor(themeAccent)
            binding.txtCurrentTime.typeface = Typeface.DEFAULT_BOLD
        } else {
            binding.timelineRow.background = null
            binding.txtCurrentTime.setTextColor(Color.WHITE)
            binding.txtCurrentTime.typeface = Typeface.DEFAULT
            if (!isUserDraggingSeekBar) {
                hideSeekThumbPreview()
            }
        }
    }

    private fun styleAutoNextOverlayBinding(ab: LayoutPlayerAutonextOverlayBinding) {
        ab.txtAutoNextLabel.setTextColor(themeAccent)
        ab.btnCancelAutoNext.background = drawerItemBackground(
            Color.parseColor("#CC0F172A"),
            normalStrokeColor = Color.argb(85, 255, 255, 255)
        )
        ab.btnPlayNextNow.background = drawerItemBackground(themeAccent)
        ab.btnPlayNextNow.setTextColor(themeAccentTextOnFill)
    }

    private fun styleErrorOverlayBinding(eb: LayoutPlayerErrorOverlayBinding) {
        eb.btnRetryStream.background = drawerItemBackground(
            Color.parseColor("#CC0F172A"),
            normalStrokeColor = themeAccentStroke
        )
        eb.btnCloseError.background = drawerItemBackground(
            Color.parseColor("#881337"),
            normalStrokeColor = Color.parseColor("#FB7185")
        )
    }

    private fun styleDrawerBinding(db: LayoutPlayerDrawerBinding) {
        val dp = resources.displayMetrics.density
        if (isTvProfile) {
            db.playerDrawer.layoutParams = db.playerDrawer.layoutParams.apply {
                width = (390 * dp).toInt()
            }
        }
        db.playerDrawer.background = GradientDrawable().apply {
            setColor(Color.argb(232, 11, 15, 24))
            setStroke((1.25f * dp).toInt().coerceAtLeast(1), themeAccentStroke)
        }
        db.btnCloseDrawer.background = drawerItemBackground(
            Color.parseColor("#CC0F172A"),
            normalStrokeColor = themeAccentStroke,
            radiusDp = 10f
        )
        val topPad = if (isTvProfile) (10 * dp).toInt() else maxOf(0, cutoutTopPx / 3)
        val botPad = (10 * dp).toInt() + if (isTvProfile) (8 * dp).toInt() else maxOf(0, cutoutBottomPx / 3)
        val drawerPad = (16 * dp).toInt()
        db.playerDrawer.setPadding(drawerPad, drawerPad + topPad, drawerPad + cutoutRightPx, drawerPad + botPad)
    }

    private fun ensureDrawerBinding(): LayoutPlayerDrawerBinding {
        drawerBinding?.let { return it }
        val inflated = LayoutPlayerDrawerBinding.bind(binding.stubPlayerDrawer.inflate())
        drawerBinding = inflated
        styleDrawerBinding(inflated)
        inflated.btnCloseDrawer.setOnClickListener { closeDrawer() }
        return inflated
    }

    private fun ensureDrawerController(): PlayerDrawerController {
        drawerController?.let { return it }
        val db = ensureDrawerBinding()
        val ctrl = PlayerDrawerController(
            context = this,
            drawerBinding = db,
            callbacks = object : PlayerDrawerController.Callbacks {
                override fun currentState(): PlayerState = viewModel.current
                override fun episodesList(): List<EpisodeItem> = this@PlayerActivity.episodesList()
                override fun totalEpisodesCount(): Int = this@PlayerActivity.totalEpisodesCount()
                override fun safeEpIdx(): Int = this@PlayerActivity.safeEpIdx()
                override fun isTvProfile(): Boolean = this@PlayerActivity.isTvProfile
                override fun deviceProfile(): ResolvedDeviceProfile = this@PlayerActivity.deviceProfile
                override fun themeAccent(): Int = this@PlayerActivity.themeAccent
                override fun themeAccentStroke(): Int = this@PlayerActivity.themeAccentStroke
                override fun themeAccentFill24(): Int = this@PlayerActivity.themeAccentFill24
                override fun themeAccentTextOnFill(): Int = this@PlayerActivity.themeAccentTextOnFill
                override fun isBuiltInSubDisabled(): Boolean =
                    trackSelector?.parameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true
                override fun externalSubtitleUri(): Uri? = this@PlayerActivity.externalSubtitleUri
                override fun externalSubtitleRawText(): String? = this@PlayerActivity.externalSubtitleRawText
                override fun subtitleOffsetMs(): Long = this@PlayerActivity.subtitleOffsetMs
                override fun settings(): AppSettings = this@PlayerActivity.settings
                override fun qualityOptions(): List<QualityTrackOption> = this@PlayerActivity.qualityOptions
                override fun drawerItemBackground(
                    bgColor: Int,
                    normalStrokeColor: Int?,
                    radiusDp: Float
                ): StateListDrawable = this@PlayerActivity.drawerItemBackground(bgColor, normalStrokeColor, radiusDp)

                override fun onSelectEpisode(realIdx: Int) = switchToEpisode(realIdx)
                override fun onSelectServer(serverIdx: Int) {
                    failedServerKeys.clear()
                    failedStreamUrls.clear()
                    autoFailoverHops = 0
                    retriedCurrentStreamOnce = false
                    switchToServer(serverIdx)
                    val srvName = serverGroups.getOrNull(serverIdx)?.serverName.orEmpty()
                    if (srvName.isNotBlank()) showToast("Đã chuyển máy chủ: $srvName")
                }

                override fun onSelectRange(rangeIdx: Int) {
                    epRangeIdx = rangeIdx
                }

                override fun onSwitchDrawer(type: PlayerDrawerType) {
                    activeDrawer = type
                    renderDrawer(preserveFocus = false)
                }

                override fun onCloseDrawer() = closeDrawer()

                override fun onToggleBuiltInSubtitle() {
                    val curDisabled = trackSelector?.parameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true
                    val nextEnable = curDisabled || !builtInSubtitleEnabled
                    builtInSubtitleEnabled = nextEnable
                    trackSelector?.let { ts ->
                        val b = ts.buildUponParameters()
                        b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !nextEnable)
                        ts.setParameters(b)
                    }
                    renderDrawer(preserveFocus = true)
                    showToast(if (nextEnable) "Đã bật Phụ đề" else "Đã tắt Phụ đề")
                }

                override fun onOpenExternalSubtitlePicker() {
                    isPickingSubtitle = true
                    val ok = runCatching {
                        openSubtitleLauncher.launch(arrayOf("*/*"))
                        true
                    }.getOrDefault(false)
                    if (!ok) {
                        isPickingSubtitle = false
                        showToast("Thiết bị này không hỗ trợ trình chọn tệp phụ đề")
                    }
                }

                override fun onClearExternalSubtitle() {
                    baseExternalSubtitleUri = null
                    externalSubtitleUri = null
                    externalSubtitleMime = null
                    externalSubtitleRawText = null
                    subtitleOffsetMs = 0L
                    val pos = exoPlayer?.currentPosition ?: -1L
                    if (currentActiveM3u8.isNotBlank()) {
                        playHlsWithExoPlayer(currentActiveM3u8, seekRestoreMs = pos)
                    }
                    closeDrawer()
                    showToast("Đã gỡ phụ đề rời")
                }

                override fun onApplySubtitleScale(scaleVal: Float, label: String) {
                    settings = PrefsStore.saveSettings(settings.copy(subtitleScale = scaleVal))
                    applySubtitleStyle()
                    renderDrawer(preserveFocus = true)
                    showToast("Cỡ phụ đề: $label")
                }

                override fun onApplySubtitleBottomDelta(deltaPct: Float) {
                    val nextPct = if (deltaPct == 0.0f) 0.08f else (settings.subtitleBottomPct + deltaPct).coerceIn(0.04f, 0.30f)
                    settings = PrefsStore.saveSettings(settings.copy(subtitleBottomPct = nextPct))
                    applySubtitleStyle()
                    renderDrawer(preserveFocus = true)
                }

                override fun onUpdateSettings(nextSettings: AppSettings) {
                    settings = PrefsStore.saveSettings(nextSettings)
                    applySubtitleStyle()
                    renderDrawer(preserveFocus = true)
                }

                override fun onApplyExternalSubtitleOffset(deltaMs: Long) = applyExternalSubtitleOffset(deltaMs)

                override fun onToggleNightDrc() {
                    val next = !settings.nightModeDrc
                    settings = PrefsStore.saveSettings(settings.copy(nightModeDrc = next))
                    exoPlayer?.audioSessionId?.let { audioDrc.apply(it, next) }
                    renderDrawer(preserveFocus = true)
                    showToast(if (next) "Đã bật Chế độ Ban Đêm (Cân bằng âm lượng)" else "Đã tắt Chế độ Ban Đêm")
                }

                override fun onSelectSkipIntro(sec: Int) {
                    skipIntroSec = sec
                    PrefsStore.setMovieSkipIntroSec(movie.id, sec)
                    binding.txtSkipIntroSec.text = "+${sec}s"
                    renderDrawer(preserveFocus = true)
                    showToast("Đã đặt Skip Intro cho bộ này: +${sec}s")
                }

                override fun onSelectSkipOutro(sec: Int) {
                    skipOutroSec = sec
                    PrefsStore.setMovieSkipOutroSec(movie.id, sec)
                    outroTriggeredEpKey = null
                    outroCancelledEpKey = null
                    renderDrawer(preserveFocus = true)
                    val msg = if (sec <= 0) {
                        "Đã đặt tự chuyển khi chạy hết tập"
                    } else {
                        "Đã lưu mốc Skip Outro cho bộ này: ${sec}s cuối"
                    }
                    showToast(msg)
                }

                override fun onSelectSleepTimer(minutes: Int) {
                    applySleepTimer(minutes)
                    renderDrawer(preserveFocus = true)
                }

                override fun onTogglePortraitLock() {
                    isPortraitLocked = !isPortraitLocked
                    requestedOrientation = if (isPortraitLocked) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                    closeDrawer()
                }

                override fun onSelectQuality(opt: QualityTrackOption) = selectQuality(opt)

                override fun onSelectPlaybackSpeed(speed: Float) {
                    playbackSpeed = speed
                    exoPlayer?.playbackParameters = PlaybackParameters(speed)
                    binding.btnQuickSpeed.text = PlayerUtils.formatSpeedChip(speed)
                    closeDrawer()
                    showToast("Tốc độ phát: ${speed}x")
                }
            }
        )
        drawerController = ctrl
        return ctrl
    }

    private fun ensureErrorOverlayBinding(): LayoutPlayerErrorOverlayBinding {
        errorOverlayBinding?.let { return it }
        val inflated = LayoutPlayerErrorOverlayBinding.bind(binding.stubErrorOverlay.inflate())
        errorOverlayBinding = inflated
        styleErrorOverlayBinding(inflated)
        inflated.btnRetryStream.setOnClickListener {
            hideErrorOverlay()
            wakeHud()
            failedServerKeys.clear()
            failedStreamUrls.clear()
            autoFailoverHops = 0
            retriedCurrentStreamOnce = false
            steppedDownCodecOnError = false
            loadCurrentEpisodeStream()
        }
        inflated.btnCloseError.setOnClickListener { finish() }
        return inflated
    }

    private fun hideErrorOverlay() {
        errorOverlayBinding?.errorOverlay?.visibility = View.GONE
        if (activeDrawer == PlayerDrawerType.NONE &&
            autoNextOverlayBinding?.autoNextOverlay?.visibility != View.VISIBLE
        ) {
            binding.hudContainer.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    private fun ensureAutoNextOverlayBinding(): LayoutPlayerAutonextOverlayBinding {
        autoNextOverlayBinding?.let { return it }
        val inflated = LayoutPlayerAutonextOverlayBinding.bind(binding.stubAutoNextOverlay.inflate())
        autoNextOverlayBinding = inflated
        styleAutoNextOverlayBinding(inflated)
        inflated.btnCancelAutoNext.setOnClickListener {
            cancelAutoNextCountdown(userCancelled = true)
        }
        inflated.btnPlayNextNow.setOnClickListener {
            cancelAutoNextCountdown(userCancelled = false)
            if (currentEpIdx < totalEpisodesCount() - 1) {
                switchToEpisode(currentEpIdx + 1)
            }
        }
        return inflated
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsivePlayerBars()
        applyPlayerCutoutPadding()
    }

    private fun applyPlayerCutoutPadding() {
        val dp = resources.displayMetrics.density
        val sideBase = (12 * dp).toInt()
        val bottomSide = (16 * dp).toInt()
        val topPad = if (isTvProfile) (10 * dp).toInt() else maxOf(0, cutoutTopPx / 3)
        val botPad = (10 * dp).toInt() + if (isTvProfile) (8 * dp).toInt() else maxOf(0, cutoutBottomPx / 3)
        binding.topBar.setPadding(sideBase + cutoutLeftPx, topPad, sideBase + cutoutRightPx, 0)
        binding.bottomBar.setPadding(
            bottomSide + cutoutLeftPx,
            (6 * dp).toInt(),
            bottomSide + cutoutRightPx,
            botPad
        )
        val drawerPad = (16 * dp).toInt()
        drawerBinding?.playerDrawer?.setPadding(drawerPad, drawerPad + topPad, drawerPad + cutoutRightPx, drawerPad + botPad)
    }

    private fun isCompactPortraitActions(): Boolean =
        !isTvProfile && resources.configuration.screenWidthDp < 440

    private fun applyResponsivePlayerBars() {
        val isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val compactVertical = !isTvProfile && (isPortrait || resources.configuration.screenWidthDp < 540)
        val veryNarrow = isCompactPortraitActions()
        val isTabletPc = deviceProfile == ResolvedDeviceProfile.TABLET
        val dp = resources.displayMetrics.density

        binding.txtPlayerTitle.textSize = if (compactVertical) 13.5f else if (isTvProfile) 16.5f else if (isTabletPc) 15.5f else 14.5f
        binding.txtActionSources.visibility = View.VISIBLE

        val barH = ((if (compactVertical) 46 else if (isTvProfile) 46 else if (isTabletPc) 42 else 40) * dp).toInt()
        val row = binding.bottomActionsRow
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) ?: continue
            child.layoutParams = child.layoutParams.apply {
                height = if (child.id == R.id.btnPlayPause) barH + (4 * dp).toInt() else barH
            }
            val btn = child as? LinearLayout ?: continue
            btn.orientation = if (compactVertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            val padH = ((if (veryNarrow) 1 else if (compactVertical) 2 else if (isTabletPc) 7 else 5) * dp).toInt()
            btn.setPadding(padH, 0, padH, 0)
            val icon = btn.getChildAt(0) as? ImageView
            val label = btn.getChildAt(1) as? TextView
            icon?.layoutParams = icon?.layoutParams?.apply {
                val sz = ((if (veryNarrow) 15 else if (compactVertical) 16 else if (isTvProfile) 19 else 18) * dp).toInt()
                width = sz
                height = sz
            }
            label?.let { tv ->
                tv.textSize = if (veryNarrow) 8f else if (compactVertical) 8.5f else if (isTvProfile) 12f else if (isTabletPc) 11.5f else 11f
                tv.layoutParams = (tv.layoutParams as LinearLayout.LayoutParams).apply {
                    marginStart = if (compactVertical) 0 else (5 * dp).toInt()
                    topMargin = if (compactVertical) (2 * dp).toInt() else 0
                }
            }
        }
        binding.txtActionAspect.text = if (veryNarrow) "Tỷ lệ" else aspectMode.label
        binding.txtActionEpisodes.text = if (veryNarrow) "Tập" else "Danh sách tập"
        val seekIconSize = ((if (isTvProfile) 34 else if (compactVertical) 28 else 32) * dp).toInt()
        (binding.btnRewind.getChildAt(0) as? ImageView)?.layoutParams =
            binding.btnRewind.getChildAt(0)?.layoutParams?.apply {
                width = seekIconSize
                height = seekIconSize
            }
        (binding.btnForward.getChildAt(0) as? ImageView)?.layoutParams =
            binding.btnForward.getChildAt(0)?.layoutParams?.apply {
                width = seekIconSize
                height = seekIconSize
            }
        val nextPad = ((if (isTvProfile) 10 else if (compactVertical) 7 else 9) * dp).toInt()
        binding.btnActionNextEp.setPadding(nextPad, nextPad, nextPad, nextPad)
        binding.txtRewindSec.textSize = if (compactVertical) 9.5f else 10.5f
        binding.txtForwardSec.textSize = if (compactVertical) 9.5f else 10.5f
        val playPad = ((if (isTvProfile) 9 else if (compactVertical) 7 else 8) * dp).toInt()
        binding.btnPlayPause.setPadding(playPad, playPad, playPad, playPad)
        binding.btnQuickSpeed.textSize = if (isTvProfile) 13f else if (compactVertical) 11f else 12f
    }

    private fun initSeekCoalescer() {
        seekCoalescer = ZeroDelaySeekCoalescer(
            rapidWindowMs = if (isTvProfile) 220L else 150L,
            coalesceDelayMs = 100L,
            onPreview = { targetMs, deltaMs ->
                val secStr = PlayerUtils.formatPlayerTimeMs(targetMs)
                val deltaStr = PlayerUtils.formatSeekDelta(deltaMs)
                binding.seekPreviewTime.text = secStr
                binding.seekPreviewDelta.text = deltaStr
                bindStoryboardFrameTo(binding.imgSeekPreviewCenter, targetMs, showFallbackPoster = false)
                binding.seekPreviewPill.visibility = View.VISIBLE
                binding.txtCurrentTime.text = secStr
                lastHudPosSec = targetMs / 1000L
                val dur = exoPlayer?.duration ?: 0L
                if (dur > 0L) {
                    val prog = ((targetMs * 1000L) / dur).toInt().coerceIn(0, 1000)
                    binding.seekBar.progress = prog
                    lastHudSeekProgress = prog
                }
                if (showHud || currentFocus == binding.seekBar) {
                    showSeekThumbPreview(targetMs, deltaMs, autoHide = true)
                }
                scheduleGestureOverlayHide()
            },
            onCommitSeek = { targetMs ->
                exoPlayer?.seekTo(targetMs)
            }
        )
    }

    private fun applySubtitleStyle() {
        binding.playerView.subtitleView?.apply {
            setStyle(
                CaptionStyleCompat(
                    settings.subtitleTextColor,
                    Color.argb(settings.subtitleBgAlpha.coerceIn(0, 240), 8, 12, 22),
                    Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                    Color.BLACK,
                    null
                )
            )
            setFractionalTextSize(settings.subtitleScale.coerceIn(0.035f, 0.095f))
            setBottomPaddingFraction(settings.subtitleBottomPct.coerceIn(0.04f, 0.30f))
        }
    }

    private fun initExoPlayer() {
        val subOn = builtInSubtitleEnabled || externalSubtitleUri != null
        val isUltraLow = DeviceProfileResolver.isUltraLowRamDevice(this@PlayerActivity)
        val adaptiveFactory = AdaptiveTrackSelection.Factory(
            if (isUltraLow) 6_000 else 4_000, // TV yếu giữ mức ổn định lâu hơn trước khi nâng nét
            10_000,
            10_000,
            0.75f
        )
        val ts = DefaultTrackSelector(this, adaptiveFactory).apply {
            val builder = buildUponParameters()
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subOn)
            val isBestPreset = PlayerUtils.isBestQualityPreset(settings.defaultQuality)
            val presetMaxH = PlayerUtils.maxHeightForQualityPreset(settings.defaultQuality)
            val deviceCapH = DeviceProfileResolver.recommendedMaxVideoHeight(this@PlayerActivity, presetMaxH)
            builder.setForceHighestSupportedBitrate(isBestPreset && !(isUltraLow && presetMaxH == null))
            deviceCapH?.let { maxH ->
                builder.setMaxVideoSize(Int.MAX_VALUE, maxH)
                if (presetMaxH != null && maxH < presetMaxH) {
                    showToast("Tối ưu giải mã mượt tới ${maxH}p cho cấu hình thiết bị này")
                }
            }
            if (isUltraLow && presetMaxH == null) {
                // Chặn stream 1080p bitrate quá nặng gây rớt khung hình trên GPU Mali-450
                builder.setMaxVideoBitrate(10_000_000)
            }
            setParameters(builder)
        }
        trackSelector = ts

        applySubtitleStyle()

        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(ts)
            .setLoadControl(InstantLoadControl.create(this))
            .setMediaSourceFactory(HlsCacheProvider.buildMediaSourceFactory(this))
            .setAudioAttributes(audioAttrs, true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setHandleAudioBecomingNoisy(true)
            .build().apply {
                setSeekParameters(SeekParameters.CLOSEST_SYNC)
                playbackParameters = PlaybackParameters(playbackSpeed)
                playWhenReady = true
            }

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        binding.loadingOverlay.visibility = View.VISIBLE
                    }
                    Player.STATE_READY -> {
                        hasCurrentSessionReachedReady = true
                        retriedCurrentStreamOnce = false
                        steppedDownCodecOnError = false
                        autoFailoverHops = 0
                        if (streamLoadStartedAtMs > 0L) {
                            val latencyMs = (System.currentTimeMillis() - streamLoadStartedAtMs).coerceAtLeast(0L)
                            SourceHealthTracker.recordSuccess(currentServer()?.serverName, latencyMs)
                            SourceHealthTracker.recordHostSuccess(currentActiveM3u8, latencyMs)
                            streamLoadStartedAtMs = 0L
                        }
                        binding.loadingOverlay.visibility = View.GONE
                        hideErrorOverlay()
                        audioDrc.apply(player.audioSessionId, settings.nightModeDrc)
                        if (pendingResumeSeekMs > 0L) {
                            val target = pendingResumeSeekMs
                            pendingResumeSeekMs = -1L
                            val dur = player.duration
                            val clamped = if (dur > 0L) target.coerceIn(0L, (dur - 2000L).coerceAtLeast(0L)) else target
                            if (abs(player.currentPosition - clamped) > 2_500L) {
                                player.seekTo(clamped)
                            }
                            if (clamped >= 30_000L) {
                                hasSkippedIntro = true
                            }
                            showToast("Phát tiếp từ ${PlayerUtils.formatPlayerTimeMs(clamped)}")
                        } else {
                            maybeAutoSkipIntro()
                        }
                        updatePlayPauseButton()
                        preResolveNextEpisode()
                    }
                    Player.STATE_ENDED -> {
                        val durMs = player.duration.coerceAtLeast(0L)
                        if (durMs > 0L) {
                            val epNum = currentEpisodeNum()
                            if (lastWatchedMarkedEp != epNum) {
                                lastWatchedMarkedEp = epNum
                                PrefsStore.markEpisodeWatched(movie.id, epNum)
                            }
                            persistWatchProgressNow()
                        }
                        updatePlayPauseButton()
                        val epKey = "${movie.id}_${currentEpIdx}_$activeServerIdx"
                        if (settings.autoNext &&
                            currentEpIdx < totalEpisodesCount() - 1 &&
                            outroCancelledEpKey != epKey
                        ) {
                            startAutoNextCountdown()
                        }
                    }
                    else -> Unit
                }
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                audioDrc.apply(audioSessionId, settings.nightModeDrc)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayPauseButton()
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateQualityLevelsFromTracks(tracks)
            }

            override fun onPlayerError(error: PlaybackException) {
                AppDiagnostics.log(
                    "Player",
                    "${error.errorCodeName}: ${error.message.orEmpty().take(90)}"
                )
                val isDecoderErr = error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                )
                if (isDecoderErr && !steppedDownCodecOnError && currentActiveM3u8.isNotBlank()) {
                    steppedDownCodecOnError = true
                    trackSelector?.let { ts ->
                        ts.setParameters(ts.buildUponParameters().setMaxVideoSize(1280, 720))
                    }
                    val resumePosMs = (exoPlayer?.currentPosition ?: 0L).coerceAtLeast(0L)
                    decoderRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable {
                        val p = exoPlayer ?: return@Runnable
                        p.prepare()
                        if (resumePosMs > 1000L) p.seekTo(resumePosMs)
                        p.playWhenReady = true
                    }
                    decoderRetryRunnable = r
                    mainHandler.postDelayed(r, 300L)
                    showToast("TV đang hạ về 720p để giải mã mượt hơn...")
                    return
                }
                val isPermanentErr = SmartLoadErrorHandlingPolicy.isPermanentFailure(error)
                val isTransientNetworkErr = !isPermanentErr && error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                )
                if (isTransientNetworkErr && !retriedCurrentStreamOnce && currentActiveM3u8.isNotBlank()) {
                    retriedCurrentStreamOnce = true
                    val resumePosMs = (exoPlayer?.currentPosition ?: 0L).coerceAtLeast(0L)
                    val retryUrl = currentActiveM3u8
                    retryStreamJob?.cancel()
                    retryStreamJob = lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            val host = SourceHealthTracker.extractHostKey(retryUrl)
                            if (host.isNotBlank()) {
                                runCatching { HttpClientProvider.refreshDnsViaDoh(host) }
                            }
                        }
                        delay(350L)
                        val p = exoPlayer ?: return@launch
                        p.prepare()
                        if (resumePosMs > 1000L) p.seekTo(resumePosMs)
                        p.playWhenReady = true
                    }
                    return
                }
                binding.loadingOverlay.visibility = View.GONE
                if (currentActiveM3u8.isNotBlank()) {
                    failedStreamUrls.add(currentActiveM3u8)
                    SourceHealthTracker.recordHostFailure(currentActiveM3u8)
                }
                val failedEp = currentEpisodeItem()
                buildResolvedStreamCacheKey(failedEp).takeIf { it.isNotBlank() }?.let { key ->
                    resolvedStreams.remove(key)
                }
                failedEp?.let { ep ->
                    val targetPlayUrl = (ep.wpPageUrl ?: ep.yanPageUrl).orEmpty().ifBlank { ep.linkEmbed }
                    val srvType = (ep.wpServerType ?: ep.yanServerType).orEmpty()
                    when {
                        srvType == Phim500SourceProvider.SERVER_TYPE_500PHIM ->
                            Phim500SourceProvider.invalidateStreamCache(targetPlayUrl)
                        srvType == NguonCSourceProvider.SERVER_TYPE_NGUONC ->
                            NguonCSourceProvider.invalidateStreamCache(targetPlayUrl)
                        srvType == KKPhimSourceProvider.SERVER_TYPE_KKPHIM ->
                            KKPhimSourceProvider.invalidateStreamCache(targetPlayUrl)
                        srvType.startsWith("now:") && !ep.wpPageUrl.isNullOrBlank() ->
                            YanHh3dNowScraper.invalidateStreamCache(ep.wpPageUrl, srvType)
                    }
                }
                // Nếu máy chủ YanHH3D Now đang chạy fallback (matchedExactServer == false) bị lỗi,
                // thử tiếp nút dự phòng khác trong CÙNG máy chủ (VD: 1080+) trước khi nhảy sang HD 360p.
                val failedSrvType = (failedEp?.wpServerType ?: failedEp?.yanServerType).orEmpty()
                if (!currentStreamMatchedExactServer && failedSrvType.startsWith("now:") && autoFailoverHops < MAX_AUTO_FAILOVER_HOPS) {
                    autoFailoverHops++
                    loadCurrentEpisodeStream()
                    return
                }
                if (!tryAutoFailover()) {
                    val targetEpNum = currentEpisodeNum()
                    val hasOlderOnlyServers = MovieRepository.visibleServerIndices(serverGroups).any { idx ->
                        idx != activeServerIdx && !MovieRepository.serverHasEpisode(serverGroups[idx], targetEpNum)
                    }
                    val detailHint = if (hasOlderOnlyServers) {
                        "Các máy chủ có Tập $targetEpNum hiện không phản hồi (${error.errorCodeName})."
                    } else {
                        "Các máy chủ phát trực tiếp hiện không khả dụng (${error.errorCodeName})."
                    }
                    showNoDirectStreamError(
                        title = "Không thể phát Tập $targetEpNum",
                        subtitle = detailHint
                    )
                }
            }
        })

        exoPlayer = player
        binding.playerView.player = player
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnPlayPause.setOnClickListener {
            wakeHud()
            togglePlayPause()
        }
        binding.btnRewind.setOnClickListener {
            wakeHud()
            seekByStep(-seekStep)
        }
        binding.btnForward.setOnClickListener {
            wakeHud()
            seekByStep(seekStep)
        }
        binding.btnQuickSpeed.setOnClickListener {
            wakeHud()
            toggleDrawer(PlayerDrawerType.SPEED)
        }
        binding.btnLockScreen.setOnClickListener {
            isLocked = true
            hideSkipIntroPillImmediate()
            closeDrawer()
            binding.hudContainer.visibility = View.GONE
            resetUnlockHideTimer()
            if (isTvProfile) {
                binding.btnUnlockScreen.post { binding.btnUnlockScreen.requestFocus() }
                showToast("Đã khóa điều khiển — nhấn Back hoặc OK để mở khóa")
            } else {
                showToast("Đã khóa cảm ứng màn hình")
            }
        }
        binding.btnUnlockScreen.setOnClickListener {
            unlockScreen()
        }
        binding.btnPipOrSpeed.setOnClickListener {
            wakeHud()
            if (isTvProfile || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                toggleDrawer(PlayerDrawerType.SPEED)
            } else {
                enterPipSafe()
            }
        }
        binding.btnFullscreen.setOnClickListener {
            wakeHud()
            isFullscreen = !isFullscreen
            if (isFullscreen) enterImmersiveMode()
            else WindowInsetsControllerCompat(window, binding.root).show(WindowInsetsCompat.Type.systemBars())
        }
        binding.btnSkipIntro.setOnClickListener {
            wakeHud()
            performSkipIntro()
        }

        // Bottom & Top actions (Khóa, Thu phóng, Quay lại, Play, Next, Tốc độ phát, Nguồn / Danh sách tập)
        binding.btnActionAspect.setOnClickListener {
            wakeHud()
            aspectMode = aspectMode.next()
            applyAspectRatioToPlayerView()
            settings = PrefsStore.saveSettings(settings.copy(aspectRatio = aspectMode.wireValue))
            showToast(aspectMode.label)
        }
        binding.btnActionSources.setOnClickListener {
            wakeHud()
            toggleDrawer(PlayerDrawerType.SOURCES)
        }
        binding.btnActionNextEp.setOnClickListener {
            wakeHud()
            val curIdx = safeEpIdx()
            if (curIdx < totalEpisodesCount() - 1) {
                switchToEpisode(curIdx + 1)
            } else {
                showToast("Đây là tập mới nhất rồi")
            }
        }
        binding.btnActionEpisodes.setOnClickListener {
            wakeHud()
            toggleDrawer(PlayerDrawerType.EPISODES)
        }

        // SeekBar: chặn DPAD_LEFT/RIGHT/CENTER trước AbsSeekBar để tua đúng seekStep + tăng tốc khi giữ phím trên MiTV4
        binding.seekBar.setOnKeyListener { _, keyCode, event ->
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        wakeHud()
                        val stepSec = PlayerUtils.computeRemoteSeekStepSec(
                            baseStepSec = seekStep,
                            repeatCount = event.repeatCount,
                            durationMs = exoPlayer?.duration ?: 0L
                        )
                        seekByStep(if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -stepSec else stepSec)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        wakeHud()
                        togglePlayPause()
                    }
                    true
                }
                else -> false
            }
        }
        binding.seekBar.setOnFocusChangeListener { _, hasFocus ->
            updateSeekBarFocusAppearance(hasFocus)
            if (hasFocus && showHud) {
                resetHudAutoHideTimer()
            }
        }

        // Ghi nhớ nút Hàng trên / Hàng dưới vừa đứng để bấm Lên/Xuống qua thanh SeekBar luôn tự nhiên
        binding.btnBack.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                lastTopHudFocusId = R.id.btnBack
                binding.seekBar.nextFocusUpId = R.id.btnBack
            }
        }
        binding.btnActionSources.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                lastTopHudFocusId = R.id.btnActionSources
                binding.seekBar.nextFocusUpId = R.id.btnActionSources
            }
        }
        val bottomButtons = listOf(
            binding.btnLockScreen,
            binding.btnActionAspect,
            binding.btnRewind,
            binding.btnPlayPause,
            binding.btnForward,
            binding.btnActionNextEp,
            binding.btnQuickSpeed,
            binding.btnActionEpisodes
        )
        bottomButtons.forEachIndexed { idx, btn ->
            btn.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    lastBottomHudFocusId = btn.id
                    binding.seekBar.nextFocusDownId = btn.id
                    val topPartnerId = if (idx <= 2) R.id.btnBack else R.id.btnActionSources
                    lastTopHudFocusId = topPartnerId
                    binding.seekBar.nextFocusUpId = topPartnerId
                }
            }
        }

        // SeekBar leading-edge throttle (~80ms) + floating storyboard/thumbnail preview
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                wakeHud()
                val dur = exoPlayer?.duration ?: 0L
                if (dur <= 0L) return
                val targetMs = (dur * progress) / 1000L
                binding.txtCurrentTime.text = PlayerUtils.formatPlayerTimeMs(targetMs)
                lastHudPosSec = targetMs / 1000L
                lastHudSeekProgress = progress
                showSeekThumbPreview(targetMs, targetMs - seekBarDragOriginMs, autoHide = !isUserDraggingSeekBar)
                val now = System.currentTimeMillis()
                if (now - lastSeekBarCommitMs >= 80L) {
                    lastSeekBarCommitMs = now
                    exoPlayer?.seekTo(targetMs)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isUserDraggingSeekBar = true
                seekBarDragOriginMs = exoPlayer?.currentPosition ?: 0L
                wakeHud()
                val dur = exoPlayer?.duration ?: 0L
                if (dur > 0L && sb != null) {
                    val targetMs = (dur * sb.progress) / 1000L
                    showSeekThumbPreview(targetMs, 0L, autoHide = false)
                }
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isUserDraggingSeekBar = false
                hideSeekThumbPreview()
                val dur = exoPlayer?.duration ?: 0L
                if (dur > 0L && sb != null) {
                    val targetMs = (dur * sb.progress) / 1000L
                    exoPlayer?.seekTo(targetMs)
                }
            }
        })

        updateHudFocusRouting()
    }

    private fun unlockScreen() {
        isLocked = false
        cancelUnlockHideTimer()
        binding.btnUnlockScreen.animate().cancel()
        binding.btnUnlockScreen.visibility = View.GONE
        binding.btnUnlockScreen.alpha = 1f
        binding.hudContainer.visibility = View.VISIBLE
        wakeHud()
        focusDefaultPlayPause()
        showToast("Đã mở khóa màn hình trình phát")
    }

    private fun setupGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (activeDrawer != PlayerDrawerType.NONE) {
                    closeDrawer()
                    return true
                }
                if (isLocked) {
                    resetUnlockHideTimer()
                    return true
                }
                showHud = !showHud
                if (showHud) wakeHud() else hideHud()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isLocked) return false
                val w = binding.gestureStage.width.coerceAtLeast(1)
                val rel = e.x / w.toFloat()
                when {
                    rel < 0.34f -> {
                        seekByStep(-seekStep)
                        showDoubleTapRipple(left = true)
                    }
                    rel > 0.66f -> {
                        seekByStep(seekStep)
                        showDoubleTapRipple(left = false)
                    }
                    else -> togglePlayPause()
                }
                return true
            }
        })

        binding.gestureStage.setOnTouchListener { v, event ->
            detector.onTouchEvent(event)
            if (activeDrawer != PlayerDrawerType.NONE) return@setOnTouchListener false
            if (isLocked) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    resetUnlockHideTimer()
                }
                return@setOnTouchListener true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureActive = true
                    gestureAxis = 0
                    gestureLeftSide = event.x < (v.width / 2f)
                    gestureStartX = event.x
                    gestureStartY = event.y
                    gestureStartBrightness = brightness
                    gestureStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    gestureStartVideoMs = exoPlayer?.currentPosition ?: 0L
                    gesturePendingSeekMs = -1L
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!gestureActive) return@setOnTouchListener false
                    val dx = event.x - gestureStartX
                    val dy = event.y - gestureStartY
                    val dp = resources.displayMetrics.density
                    if (gestureAxis == 0) {
                        if (abs(dy) > 14f * dp && abs(dy) > abs(dx) * 1.2f) {
                            gestureAxis = 1
                        } else if (abs(dx) > 18f * dp && abs(dx) > abs(dy) * 1.2f && (exoPlayer?.duration ?: 0L) > 0L) {
                            gestureAxis = 2
                        }
                    }

                    if (gestureAxis == 1) {
                        val sens = (v.height * 0.65f).coerceAtLeast(180f * dp)
                        val delta = -dy / sens
                        if (gestureLeftSide) {
                            val nextB = (gestureStartBrightness + delta).coerceIn(0.15f, 1.0f)
                            applyBrightness(nextB)
                            showVerticalGestureHud(isBrightness = true, pct = (nextB * 100).toInt())
                        } else {
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            val targetVol = (gestureStartVolume + delta * maxVol).toInt().coerceIn(0, maxVol)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                            val pct = ((targetVol.toFloat() / maxVol) * 100).toInt()
                            showVerticalGestureHud(isBrightness = false, pct = pct)
                        }
                    } else if (gestureAxis == 2) {
                        val dur = exoPlayer?.duration ?: 0L
                        if (dur > 0L) {
                            val seekSpanMs = minOf(180_000L, maxOf(60_000L, (dur * 0.15).toLong()))
                            val ratio = dx / maxOf(220f * dp, v.width * 0.75f)
                            val deltaMs = (ratio * seekSpanMs).toLong()
                            val targetMs = (gestureStartVideoMs + deltaMs).coerceIn(0L, dur)
                            gesturePendingSeekMs = targetMs
                            binding.seekPreviewTime.text = PlayerUtils.formatPlayerTimeMs(targetMs)
                            binding.seekPreviewDelta.text = PlayerUtils.formatSeekDelta(deltaMs)
                            bindStoryboardFrameTo(binding.imgSeekPreviewCenter, targetMs, showFallbackPoster = false)
                            binding.seekPreviewPill.visibility = View.VISIBLE
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (gestureAxis == 2 && gesturePendingSeekMs >= 0L) {
                        // Commit seek immediately (0ms) on horizontal swipe release!
                        exoPlayer?.seekTo(gesturePendingSeekMs)
                    }
                    gestureActive = false
                    gestureAxis = 0
                    gesturePendingSeekMs = -1L
                    scheduleGestureOverlayHide()
                }
            }
            true
        }
    }

    private fun fetchMovieServersAndStart() {
        binding.loadingOverlay.visibility = View.VISIBLE
        binding.loadingText.text = "Đang nạp máy chủ & danh sách tập..."
        var fastStarted = false
        lifecycleScope.launch {
            val detail = runCatching {
                MovieRepository.fetchMovieDetailFast(
                    slug = movie.slug.orEmpty(),
                    movie = movie,
                    targetEpisode = initialEpisode
                ) { fast ->
                    if (!fastStarted && fast.serverGroups.isNotEmpty()) {
                        val baseIdx = if (initialServerIdx in fast.serverGroups.indices) {
                            initialServerIdx
                        } else {
                            MovieRepository.selectPreferredServerIdx(fast.serverGroups, settings.defaultAudio)
                        }
                        val resolvedIdx = MovieRepository.resolveServerIdxForEpisode(
                            fast.serverGroups,
                            baseIdx,
                            initialEpisode
                        )
                        val resolvedSrv = fast.serverGroups.getOrNull(resolvedIdx)
                        if (resolvedSrv != null && (MovieRepository.serverHasEpisode(resolvedSrv, initialEpisode) || initialEpisode <= 1)) {
                            fastStarted = true
                            runOnUiThread {
                                serverGroups = fast.serverGroups
                                activeServerIdx = resolvedIdx
                                val eps = serverGroups[activeServerIdx].episodes
                                currentEpIdx = PlayerUtils.findEpisodeIdxByNumber(eps, initialEpisode)
                                epRangeIdx = currentEpIdx / PlayerUtils.EP_PAGE_SIZE
                                loadCurrentEpisodeStream()
                            }
                        }
                    }
                }
            }.getOrNull()
            if (detail != null && detail.serverGroups.isNotEmpty()) {
                if (!fastStarted) {
                    serverGroups = detail.serverGroups
                    val baseIdx = if (initialServerIdx in serverGroups.indices) {
                        initialServerIdx
                    } else {
                        MovieRepository.selectPreferredServerIdx(serverGroups, settings.defaultAudio)
                    }
                    activeServerIdx = MovieRepository.resolveServerIdxForEpisode(
                        serverGroups,
                        baseIdx,
                        initialEpisode
                    )
                    val eps = serverGroups[activeServerIdx].episodes
                    currentEpIdx = PlayerUtils.findEpisodeIdxByNumber(eps, initialEpisode)
                    epRangeIdx = currentEpIdx / PlayerUtils.EP_PAGE_SIZE
                    loadCurrentEpisodeStream()
                } else {
                    // Nền nạp thêm máy chủ dự phòng: giữ nguyên máy chủ & tập đang phát
                    val currentSrvName = serverGroups.getOrNull(activeServerIdx)?.serverName
                    val currentEpNum = currentEpisodeNum()
                    serverGroups = detail.serverGroups
                    if (!currentSrvName.isNullOrBlank()) {
                        val keptIdx = serverGroups.indexOfFirst { it.serverName == currentSrvName }
                        if (keptIdx >= 0) {
                            activeServerIdx = keptIdx
                            val keptEps = serverGroups[keptIdx].episodes
                            if (keptEps.isNotEmpty()) {
                                currentEpIdx = PlayerUtils.findEpisodeIdxByNumber(keptEps, currentEpNum)
                            }
                        } else if (activeServerIdx !in serverGroups.indices) {
                            activeServerIdx = 0
                        }
                    } else if (activeServerIdx !in serverGroups.indices) {
                        activeServerIdx = 0
                    }
                    // Nếu fastStarted chạy trên nguồn dự phòng cấp thấp (< tier 3) và chưa phát được (chưa STATE_READY),
                    // tự động nâng cấp sang máy chủ ưu tiên cao hơn (YanHH3D Now) khi detail đầy đủ về kịp.
                    val curTier = MovieRepository.sourceTierForName(currentSrvName)
                    if (!hasCurrentSessionReachedReady && curTier < 3 && initialServerIdx !in serverGroups.indices) {
                        val prefIdx = MovieRepository.selectPreferredServerIdx(serverGroups, settings.defaultAudio)
                        val betterIdx = MovieRepository.resolveServerIdxForEpisode(serverGroups, prefIdx, currentEpNum)
                        val betterSrv = serverGroups.getOrNull(betterIdx)
                        val betterKey = SourceHealthTracker.normalizeKey(betterSrv?.serverName)
                        if (betterSrv != null &&
                            MovieRepository.sourceTierForName(betterSrv.serverName) > curTier &&
                            MovieRepository.serverHasEpisode(betterSrv, currentEpNum) &&
                            !failedServerKeys.contains(betterKey)
                        ) {
                            autoFailoverHops = 0
                            switchToServer(betterIdx)
                        }
                    }
                    // Nếu fastStarted đã fail hết trước khi detail trả về thêm máy chủ mới có tập đang xem, thử ngay máy chủ mới
                    if (errorOverlayBinding?.errorOverlay?.visibility == View.VISIBLE) {
                        val newCandidate = MovieRepository.selectFailoverServerIdx(
                            serverGroups = serverGroups,
                            currentServerIdx = activeServerIdx,
                            targetEpNum = currentEpNum,
                            failedServerKeys = failedServerKeys
                        ) { idx ->
                            isCandidateAlreadyFailedUrl(idx, currentEpNum)
                        }
                        if (newCandidate >= 0) {
                            hideErrorOverlay()
                            autoFailoverHops = 0
                            switchToServer(newCandidate)
                        }
                    }
                    if (activeDrawer != PlayerDrawerType.NONE) {
                        renderDrawer(preserveFocus = true)
                    }
                }
            } else if (!fastStarted) {
                loadCurrentEpisodeStream()
            }
        }
    }

    private fun currentServer(): ServerGroup? = serverGroups.getOrNull(activeServerIdx) ?: serverGroups.firstOrNull()
    private fun episodesList(): List<EpisodeItem> = currentServer()?.episodes.orEmpty()
    private fun safeEpIdx(): Int {
        val eps = episodesList()
        return if (eps.isNotEmpty()) currentEpIdx.coerceIn(0, eps.size - 1) else currentEpIdx.coerceAtLeast(0)
    }
    private fun totalEpisodesCount(): Int {
        val eps = episodesList()
        return if (eps.isNotEmpty()) eps.size else movie.latestEp.coerceAtLeast(24)
    }
    private fun currentEpisodeItem(): EpisodeItem? = episodesList().getOrNull(safeEpIdx())
    private fun currentEpisodeNum(): Int = PlayerUtils.extractEpisodeNumber(currentEpisodeItem(), safeEpIdx())

    private fun loadCurrentEpisodeStream() {
        loadEpisodeJob?.cancel()
        preResolveJob?.cancel()
        retryStreamJob?.cancel()
        decoderRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        decoderRetryRunnable = null
        cancelAutoNextCountdown()

        val epItem = currentEpisodeItem()
        val epNum = currentEpisodeNum()
        val srv = currentServer()
        streamLoadStartedAtMs = System.currentTimeMillis()
        currentStreamMatchedExactServer = true
        currentResolvedServerLabel = null
        val epTitle = epItem?.name?.ifBlank { "Tập $epNum" } ?: "Tập $epNum"
        binding.txtPlayerTitle.text = "${movie.title} - $epTitle"
        val hasNextEp = safeEpIdx() < totalEpisodesCount() - 1
        binding.btnActionNextEp.isEnabled = true
        binding.btnActionNextEp.isFocusable = true
        binding.btnActionNextEp.alpha = if (hasNextEp) 1f else 0.35f

        hasSkippedIntro = false
        skipIntroShownEpKey = null
        outroTriggeredEpKey = null
        outroCancelledEpKey = null
        autoNextJob?.cancel()
        autoNextOverlayBinding?.autoNextOverlay?.visibility = View.GONE
        hideSkipIntroPillImmediate()
        lastHudPosSec = -1L
        lastHudDurMs = -1L
        lastHudSeekProgress = -1
        lastHudBufProgress = -1
        lastHudBufferedAheadSec = -1L
        lastHudBadgeText = ""
        binding.imgSeekThumb.tag = null
        binding.imgSeekPreviewCenter.tag = null
        epRangeIdx = -1

        val wpPostId = epItem?.wpPostId ?: epItem?.yanPostId
        val wpEpSlug = epItem?.wpEpSlug ?: epItem?.yanEpSlug
        val wpServerType = epItem?.wpServerType ?: epItem?.yanServerType
        val wpBaseUrl = epItem?.wpBaseUrl ?: YanHh3dScraper.YAN_BASE
        val wpServerSv = epItem?.wpServerSv ?: "1"
        val wpPageUrl = epItem?.wpPageUrl ?: epItem?.yanPageUrl
        val isPhim500Server = wpServerType == Phim500SourceProvider.SERVER_TYPE_500PHIM &&
            (!epItem?.linkEmbed.isNullOrBlank() || !wpPageUrl.isNullOrBlank())
        val isNguonCServer = wpServerType == NguonCSourceProvider.SERVER_TYPE_NGUONC &&
            (!epItem?.linkEmbed.isNullOrBlank() || !wpPageUrl.isNullOrBlank())
        val isKkPhimServer = wpServerType == KKPhimSourceProvider.SERVER_TYPE_KKPHIM &&
            (!epItem?.linkEmbed.isNullOrBlank() || !wpPageUrl.isNullOrBlank())
        val isProviderServer = isPhim500Server || isNguonCServer || isKkPhimServer
        val isNowServer = !wpServerType.isNullOrBlank() && wpServerType.startsWith("now:") && !wpPageUrl.isNullOrBlank()
        val wpKey = when {
            isPhim500Server -> "p500_${wpPageUrl?.ifBlank { epItem?.linkEmbed }.orEmpty()}"
            isNguonCServer -> "nguonc_${wpPageUrl?.ifBlank { epItem?.linkEmbed }.orEmpty()}"
            isKkPhimServer -> "kkphim_${wpPageUrl?.ifBlank { epItem?.linkEmbed }.orEmpty()}"
            isNowServer -> "${wpBaseUrl}_${wpPageUrl}_$wpServerType"
            wpPostId != null && !wpEpSlug.isNullOrBlank() && !wpServerType.isNullOrBlank() ->
                "${wpBaseUrl}_${wpPostId}_${wpEpSlug}_${wpServerType}_$wpServerSv"
            else -> ""
        }

        loadEpisodeJob = lifecycleScope.launch {
            binding.loadingOverlay.visibility = View.VISIBLE
            hideErrorOverlay()
            binding.loadingText.text = "Đang tải: $epTitle • ${srv?.serverName ?: "Trình phát Tích hợp"}"

            var m3u8 = epItem?.linkM3u8.orEmpty()
            var embed = epItem?.linkEmbed.orEmpty()

            if (m3u8.isBlank() && isProviderServer) {
                val cachedResolved = resolvedStreams[wpKey]
                val snifferCtx: Context? = if (!DeviceProfileResolver.isUltraLowRamDevice(this@PlayerActivity) ||
                    autoFailoverHops >= 1 ||
                    MovieRepository.visibleServerIndices(serverGroups).size <= 1
                ) this@PlayerActivity else null
                val res = cachedResolved ?: runCatching {
                    val targetPlayUrl = wpPageUrl.orEmpty().ifBlank { embed }
                    when {
                        isPhim500Server -> Phim500SourceProvider.resolveStreamResult(targetPlayUrl, context = snifferCtx)
                        isNguonCServer -> NguonCSourceProvider.resolveStreamResult(targetPlayUrl, context = snifferCtx)
                        else -> KKPhimSourceProvider.resolveStreamResult(targetPlayUrl, context = snifferCtx)
                    }
                }.getOrNull()
                if (res != null && (res.linkM3u8.isNotBlank() || res.linkEmbed.isNotBlank())) {
                    resolvedStreams[wpKey] = res
                    m3u8 = res.linkM3u8
                    embed = res.linkEmbed.ifBlank { embed }
                    if (m3u8.isNotBlank() && res.headers.isNotEmpty()) {
                        HlsCacheProvider.registerStreamHeaders(m3u8, res.headers)
                    }
                    if (externalSubtitleUri == null && !res.subtitleUrl.isNullOrBlank()) {
                        val subUrl = res.subtitleUrl
                        val parsedSubUri = Uri.parse(subUrl)
                        baseExternalSubtitleUri = parsedSubUri
                        externalSubtitleUri = parsedSubUri
                        externalSubtitleMime = if (subUrl.contains(".srt", true)) {
                            MimeTypes.APPLICATION_SUBRIP
                        } else {
                            MimeTypes.TEXT_VTT
                        }
                        if (subUrl.startsWith("http", true)) {
                            lifecycleScope.launch(Dispatchers.IO) {
                                val rawSub = runCatching {
                                    HttpClientProvider.getTextWithHeaders(subUrl, res.headers).body
                                }.getOrNull()
                                if (!rawSub.isNullOrBlank()) {
                                    withContext(Dispatchers.Main) {
                                        externalSubtitleRawText = rawSub
                                        externalSubtitleIsVtt = rawSub.trimStart().startsWith("WEBVTT", ignoreCase = true) ||
                                            externalSubtitleMime == MimeTypes.TEXT_VTT
                                    }
                                }
                            }
                        }
                    }
                    if (!res.storyboardUrl.isNullOrBlank() && storyboardCues.isEmpty()) {
                        loadStoryboardVtt(res.storyboardUrl)
                    }
                }
            } else if (m3u8.isBlank() && wpKey.isNotEmpty()) {
                val cachedResolved = resolvedStreams[wpKey]
                if (cachedResolved != null) {
                    m3u8 = cachedResolved.linkM3u8
                    embed = cachedResolved.linkEmbed
                } else {
                    val snifferCtx: Context? = if (!DeviceProfileResolver.isUltraLowRamDevice(this@PlayerActivity) ||
                        autoFailoverHops >= 1 ||
                        MovieRepository.visibleServerIndices(serverGroups).size <= 1
                    ) this@PlayerActivity else null
                    val res = runCatching {
                        if (isNowServer) {
                            YanHh3dNowScraper.resolveStream(
                                watchPageUrl = wpPageUrl!!,
                                serverKey = wpServerType!!,
                                refererBase = wpBaseUrl,
                                context = snifferCtx,
                                excludedStreamUrls = failedStreamUrls
                            )
                        } else {
                            YanHh3dScraper.resolveStream(
                                baseUrl = wpBaseUrl,
                                postId = wpPostId!!,
                                epSlug = wpEpSlug!!,
                                serverType = wpServerType!!,
                                sv = wpServerSv,
                                refererUrl = wpPageUrl,
                                context = snifferCtx
                            )
                        }
                    }.getOrNull()
                    if (res != null) {
                        currentStreamMatchedExactServer = res.matchedExactServer
                        currentResolvedServerLabel = res.resolvedServerLabel
                        if (res.linkM3u8.isNotBlank() || res.linkEmbed.isNotBlank()) {
                            if (res.matchedExactServer) {
                                resolvedStreams[wpKey] = res
                            }
                            m3u8 = res.linkM3u8
                            embed = res.linkEmbed
                            if (m3u8.isNotBlank() && res.headers.isNotEmpty()) {
                                HlsCacheProvider.registerStreamHeaders(m3u8, res.headers)
                            }
                        }
                    }
                }
            }

            currentActiveM3u8 = m3u8
            retriedCurrentStreamOnce = false
            if (m3u8.isBlank() && embed.isNotBlank() && HtmlStreamExtractor.isEncryptedEmbedHost(embed)) {
                SourceHealthTracker.recordHostFailure(embed)
            }
            if (m3u8.isNotBlank() && !failedStreamUrls.contains(m3u8)) {
                playHlsWithExoPlayer(m3u8)
            } else if (!tryAutoFailover(
                    penalizeServer = currentStreamMatchedExactServer,
                    consumeHop = currentStreamMatchedExactServer || m3u8.isNotBlank()
                )
            ) {
                val targetEpNum = currentEpisodeNum()
                val embedHost = runCatching { Uri.parse(embed).host }.getOrNull()
                val hasOlderOnlyServers = MovieRepository.visibleServerIndices(serverGroups).any { idx ->
                    idx != activeServerIdx && !MovieRepository.serverHasEpisode(serverGroups[idx], targetEpNum)
                }
                val subtitle = when {
                    !embedHost.isNullOrBlank() ->
                        "Tập $targetEpNum chỉ có liên kết nhúng ($embedHost) và không có luồng .m3u8/.mp4 trực tiếp cho ExoPlayer."
                    hasOlderOnlyServers ->
                        "Các máy chủ hỗ trợ Tập $targetEpNum hiện không trả luồng trực tiếp (các nguồn dự phòng khác chưa cập nhật tới Tập $targetEpNum)."
                    else ->
                        "Không có luồng phát trực tiếp (.m3u8/.mp4) từ các máy chủ hiện có."
                }
                showNoDirectStreamError(
                    title = "Không có luồng phát cho Tập $targetEpNum",
                    subtitle = subtitle
                )
            }
        }
    }

    private fun playHlsWithExoPlayer(streamUrl: String, seekRestoreMs: Long = -1L) {
        binding.playerView.visibility = View.VISIBLE
        binding.gestureStage.visibility = View.VISIBLE
        binding.timelineRow.visibility = View.VISIBLE
        updateHudFocusRouting()
        wakeHud()

        val qualityTag = when {
            activeQualityIdx == -2 -> "Tốt nhất"
            activeQualityIdx == -1 -> "Auto"
            else -> PlayerUtils.quickQualityBadgeLabel(settings.defaultQuality, movie.quality)
        }
        val badgeText = "Trình phát Tích hợp • $qualityTag"
        lastHudBadgeText = badgeText
        binding.txtPlayerBadge.visibility = View.VISIBLE
        binding.txtPlayerBadge.text = badgeText

        // Tự động phát tiếp từ đúng phút/giây khi mở từ Tiếp tục xem / Lịch sử (không hiện popup Xem dở)
        val targetSeekMs = when {
            seekRestoreMs > 0L -> seekRestoreMs
            initialResumeSec > 5.0 -> {
                val ms = (initialResumeSec * 1000.0).toLong()
                initialResumeSec = -1.0
                ms
            }
            else -> -1L
        }
        pendingResumeSeekMs = targetSeekMs
        suppressAutoSkipForResume = targetSeekMs > 0L

        val player = exoPlayer ?: return
        val mediaItemBuilder = MediaItem.Builder().setUri(streamUrl)
        val subUri = externalSubtitleUri
        val subMime = externalSubtitleMime
        val subCfg = if (subUri != null && !subMime.isNullOrBlank()) {
            MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(subMime)
                .setLanguage("vi")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build().also { mediaItemBuilder.setSubtitleConfigurations(listOf(it)) }
        } else null
        val mediaItem = mediaItemBuilder.build()
        val isHls = !streamUrl.startsWith("file://") && (
            streamUrl.contains(".m3u8", ignoreCase = true) ||
                streamUrl.contains("/stream-plain", ignoreCase = true) ||
                streamUrl.contains("/master.m3u8", ignoreCase = true)
            )
        if (isHls) {
            val factory = hlsMediaSourceFactory ?: HlsCacheProvider.buildHlsMediaSourceFactory(this).also {
                hlsMediaSourceFactory = it
            }
            val hlsSource = factory.createMediaSource(mediaItem)
            if (subCfg != null) {
                val subtitleSource = SingleSampleMediaSource.Factory(
                    HlsCacheProvider.buildDataSourceFactory(this)
                ).createMediaSource(subCfg, C.TIME_UNSET)
                player.setMediaSource(MergingMediaSource(hlsSource, subtitleSource))
            } else {
                player.setMediaSource(hlsSource)
            }
        } else {
            val mediaFactory = HlsCacheProvider.buildMediaSourceFactory(this)
            player.setMediaSource(mediaFactory.createMediaSource(mediaItem))
        }
        player.prepare()
        if (targetSeekMs > 0L) {
            player.seekTo(targetSeekMs)
        }
        player.playWhenReady = true
    }

    private fun attachExternalSubtitle(uri: Uri) {
        val rawPath = uri.toString().lowercase()
        val mime = when {
            rawPath.contains(".vtt") -> MimeTypes.TEXT_VTT
            rawPath.contains(".ass") || rawPath.contains(".ssa") -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        baseExternalSubtitleUri = uri
        externalSubtitleUri = uri
        externalSubtitleMime = mime
        subtitleOffsetMs = 0L
        externalSubtitleRawText = null
        externalSubtitleIsVtt = mime == MimeTypes.TEXT_VTT
        builtInSubtitleEnabled = true
        trackSelector?.let { ts ->
            val b = ts.buildUponParameters()
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            ts.setParameters(b)
        }
        val resumePos = exoPlayer?.currentPosition ?: -1L
        if (currentActiveM3u8.isNotBlank()) {
            playHlsWithExoPlayer(currentActiveM3u8, seekRestoreMs = resumePos)
        }
        if (mime != MimeTypes.TEXT_SSA) {
            lifecycleScope.launch {
                val raw = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openInputStream(uri)?.use { stream ->
                            val bytes = stream.readBytes()
                            if (bytes.size <= 2 * 1024 * 1024) bytes.toString(Charsets.UTF_8) else null
                        }
                    }.getOrNull()
                }
                if (!raw.isNullOrBlank()) {
                    externalSubtitleRawText = raw
                    externalSubtitleIsVtt = raw.trimStart().startsWith("WEBVTT", ignoreCase = true) ||
                        mime == MimeTypes.TEXT_VTT
                    if (activeDrawer == PlayerDrawerType.PLAYBACK_SETTINGS) renderDrawer(preserveFocus = true)
                }
            }
        }
        showToast("Đã nạp file phụ đề rời!")
    }

    private fun applyExternalSubtitleOffset(deltaMs: Long) {
        if (externalSubtitleRawText == null) return
        val nextOffset = if (deltaMs == 0L) 0L else (subtitleOffsetMs + deltaMs).coerceIn(-30_000L, 30_000L)
        if (nextOffset == subtitleOffsetMs && deltaMs != 0L) return
        subtitleOffsetMs = nextOffset
        val label = if (nextOffset == 0L) "0.0s" else String.format(Locale.US, "%+.1fs", nextOffset / 1000.0)
        if (nextOffset == 0L) {
            externalSubtitleUri = baseExternalSubtitleUri
            val pos = exoPlayer?.currentPosition ?: -1L
            if (currentActiveM3u8.isNotBlank()) {
                playHlsWithExoPlayer(currentActiveM3u8, seekRestoreMs = pos)
            }
            renderDrawer(preserveFocus = true)
            showToast("Đồng bộ phụ đề: $label")
            return
        }
        val raw = externalSubtitleRawText ?: return
        val isVtt = externalSubtitleIsVtt
        lifecycleScope.launch {
            val outFile = withContext(Dispatchers.IO) {
                runCatching {
                    val shifted = SubtitleOffsetHelper.shiftSrtOrVtt(raw, nextOffset)
                    val file = File(cacheDir, if (isVtt) "ext_sub_shifted.vtt" else "ext_sub_shifted.srt")
                    file.writeText(shifted, Charsets.UTF_8)
                    file
                }.getOrNull()
            }
            if (outFile != null) {
                externalSubtitleUri = Uri.fromFile(outFile)
                val pos = exoPlayer?.currentPosition ?: -1L
                if (currentActiveM3u8.isNotBlank()) {
                    playHlsWithExoPlayer(currentActiveM3u8, seekRestoreMs = pos)
                }
                renderDrawer(preserveFocus = true)
                showToast("Đồng bộ phụ đề: $label")
            }
        }
    }

    private fun showNoDirectStreamError(title: String, subtitle: String) {
        exoPlayer?.stop()
        hideSkipIntroPillImmediate()
        binding.loadingOverlay.visibility = View.GONE
        binding.hudContainer.visibility = View.GONE
        binding.hudContainer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        val eb = ensureErrorOverlayBinding()
        eb.txtErrorTitle.text = title
        eb.txtErrorSubtitle.text = subtitle
        eb.errorOverlay.visibility = View.VISIBLE
        eb.btnRetryStream.post { eb.btnRetryStream.requestFocus() }
    }

    private fun buildResolvedStreamCacheKey(epItem: EpisodeItem?): String {
        if (epItem == null) return ""
        val wpPostId = epItem.wpPostId ?: epItem.yanPostId
        val wpEpSlug = epItem.wpEpSlug ?: epItem.yanEpSlug
        val wpServerType = epItem.wpServerType ?: epItem.yanServerType
        val wpBaseUrl = epItem.wpBaseUrl ?: YanHh3dScraper.YAN_BASE
        val wpServerSv = epItem.wpServerSv ?: "1"
        val wpPageUrl = epItem.wpPageUrl ?: epItem.yanPageUrl
        val embed = epItem.linkEmbed
        return when {
            wpServerType == Phim500SourceProvider.SERVER_TYPE_500PHIM &&
                (!embed.isBlank() || !wpPageUrl.isNullOrBlank()) ->
                "p500_${wpPageUrl.orEmpty().ifBlank { embed }}"
            wpServerType == NguonCSourceProvider.SERVER_TYPE_NGUONC &&
                (!embed.isBlank() || !wpPageUrl.isNullOrBlank()) ->
                "nguonc_${wpPageUrl.orEmpty().ifBlank { embed }}"
            wpServerType == KKPhimSourceProvider.SERVER_TYPE_KKPHIM &&
                (!embed.isBlank() || !wpPageUrl.isNullOrBlank()) ->
                "kkphim_${wpPageUrl.orEmpty().ifBlank { embed }}"
            !wpServerType.isNullOrBlank() && wpServerType.startsWith("now:") && !wpPageUrl.isNullOrBlank() ->
                "${wpBaseUrl}_${wpPageUrl}_$wpServerType"
            wpPostId != null && !wpEpSlug.isNullOrBlank() && !wpServerType.isNullOrBlank() ->
                "${wpBaseUrl}_${wpPostId}_${wpEpSlug}_${wpServerType}_$wpServerSv"
            !wpPageUrl.isNullOrBlank() || embed.isNotBlank() ->
                "custom_${wpPageUrl.orEmpty().ifBlank { embed }}"
            else -> ""
        }
    }

    private fun isCandidateAlreadyFailedUrl(serverIdx: Int, targetEpNum: Int): Boolean {
        val eps = serverGroups.getOrNull(serverIdx)?.episodes.orEmpty()
        if (eps.isEmpty()) return false
        val epIdx = PlayerUtils.findEpisodeIdxByNumber(eps, targetEpNum)
        val ep = eps.getOrNull(epIdx) ?: return false
        val direct = ep.linkM3u8
        if (direct.isNotBlank() && failedStreamUrls.contains(direct)) return true
        val cacheKey = buildResolvedStreamCacheKey(ep)
        val resolvedUrl = cacheKey.takeIf { it.isNotBlank() }?.let { resolvedStreams[it]?.linkM3u8 }.orEmpty()
        return resolvedUrl.isNotBlank() && failedStreamUrls.contains(resolvedUrl)
    }

    private fun tryAutoFailover(
        penalizeServer: Boolean = currentStreamMatchedExactServer,
        consumeHop: Boolean = true
    ): Boolean {
        val currentSrv = currentServer()
        val currentKey = SourceHealthTracker.normalizeKey(currentSrv?.serverName)
        if (currentKey.isNotEmpty()) {
            failedServerKeys.add(currentKey)
        }
        if (penalizeServer) {
            SourceHealthTracker.recordFailure(currentSrv?.serverName)
        }
        if (consumeHop && autoFailoverHops >= MAX_AUTO_FAILOVER_HOPS) {
            return false
        }
        val targetEpNum = currentEpisodeNum()
        val nextIdx = MovieRepository.selectFailoverServerIdx(
            serverGroups = serverGroups,
            currentServerIdx = activeServerIdx,
            targetEpNum = targetEpNum,
            failedServerKeys = failedServerKeys
        ) { idx ->
            isCandidateAlreadyFailedUrl(idx, targetEpNum)
        }

        if (nextIdx >= 0) {
            if (consumeHop) {
                autoFailoverHops++
            }
            val nextName = serverGroups[nextIdx].serverName
            binding.loadingText.text = "Đang chuyển máy chủ dự phòng: $nextName..."
            if (autoFailoverHops == 1) {
                showToast("Đang chuyển sang máy chủ ổn định hơn: $nextName")
            }
            switchToServer(nextIdx)
            return true
        }
        return false
    }

    private fun switchToServer(nextIdx: Int) {
        persistWatchProgressNow()
        val curPosMs = exoPlayer?.currentPosition ?: 0L
        if (curPosMs > 5_000L) {
            initialResumeSec = curPosMs / 1000.0
        }
        val targetEpNum = currentEpisodeNum()
        activeServerIdx = nextIdx
        val nextEps = serverGroups.getOrNull(nextIdx)?.episodes.orEmpty()
        currentEpIdx = if (nextEps.isNotEmpty()) {
            PlayerUtils.findEpisodeIdxByNumber(nextEps, targetEpNum)
        } else currentEpIdx
        loadCurrentEpisodeStream()
    }

    private fun switchToEpisode(nextIdx: Int) {
        persistWatchProgressNow()
        initialResumeSec = -1.0
        pendingResumeSeekMs = -1L
        suppressAutoSkipForResume = false
        failedServerKeys.clear()
        failedStreamUrls.clear()
        autoFailoverHops = 0
        retriedCurrentStreamOnce = false
        lastWatchedMarkedEp = -1
        hasCurrentSessionReachedReady = false
        resetEpisodeTransientMediaState(preserveExternalSubtitle = false)
        currentEpIdx = nextIdx
        loadCurrentEpisodeStream()
        showToast("Đang phát ${currentEpisodeItem()?.name ?: "Tập ${nextIdx + 1}"}")
    }

    private fun maybeAutoSkipIntro() {
        val epKey = "${movie.id}_${currentEpIdx}_$activeServerIdx"
        if (settings.autoSkipIntro && !suppressAutoSkipForResume && autoSkippedEpKey != epKey) {
            autoSkippedEpKey = epKey
            val targetMs = skipIntroSec * 1000L
            exoPlayer?.seekTo(targetMs)
            hasSkippedIntro = true
            hideSkipIntroPillImmediate()
            showToast("Auto Skip Intro: Đã nhảy qua +${skipIntroSec}s mở đầu")
        }
    }

    private fun performSkipIntro() {
        val player = exoPlayer ?: return
        val skipMs = skipIntroSec * 1000L
        val target = maxOf(player.currentPosition + skipMs, skipMs)
            .coerceAtMost(if (player.duration > 0) player.duration else Long.MAX_VALUE)
        player.seekTo(target)
        hasSkippedIntro = true
        hideSkipIntroPillImmediate()
        showToast("Đã bỏ qua mở đầu (+${skipIntroSec}s)")
    }

    private fun hideSkipIntroPillImmediate() {
        val hadFocus = binding.btnSkipIntro.hasFocus()
        skipIntroHideRunnable?.let { mainHandler.removeCallbacks(it) }
        skipIntroHideRunnable = null
        binding.btnSkipIntro.animate().cancel()
        binding.btnSkipIntro.visibility = View.GONE
        binding.btnSkipIntro.alpha = 1f
        if (hadFocus && showHud) {
            focusDefaultPlayPause()
        }
    }

    private fun maybeShowSkipIntroForFiveSeconds(posSec: Long) {
        val epKey = "${movie.id}_${currentEpIdx}_$activeServerIdx"
        if (isLocked ||
            activeDrawer != PlayerDrawerType.NONE ||
            errorOverlayBinding?.errorOverlay?.visibility == View.VISIBLE ||
            autoNextOverlayBinding?.autoNextOverlay?.visibility == View.VISIBLE ||
            hasSkippedIntro ||
            settings.autoSkipIntro ||
            suppressAutoSkipForResume ||
            skipIntroShownEpKey == epKey ||
            binding.loadingOverlay.visibility == View.VISIBLE ||
            exoPlayer?.isPlaying != true ||
            posSec !in 0L..179L
        ) {
            return
        }
        skipIntroShownEpKey = epKey
        binding.txtSkipIntroSec.text = "+${skipIntroSec}s"
        binding.btnSkipIntro.animate().cancel()
        val reduced = DeviceProfileResolver.shouldUseReducedMotion(this, deviceProfile, settings.reducedMotion)
        if (reduced) {
            binding.btnSkipIntro.alpha = 1f
            binding.btnSkipIntro.visibility = View.VISIBLE
        } else {
            binding.btnSkipIntro.alpha = 0f
            binding.btnSkipIntro.visibility = View.VISIBLE
            binding.btnSkipIntro.animate().alpha(1f).setDuration(180L).start()
        }
        if (isTvProfile && !showHud) {
            binding.btnSkipIntro.post {
                if (!showHud && binding.btnSkipIntro.visibility == View.VISIBLE && activeDrawer == PlayerDrawerType.NONE) {
                    binding.btnSkipIntro.requestFocus()
                }
            }
        }

        skipIntroHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val hideTask = Runnable {
            val hadFocus = binding.btnSkipIntro.hasFocus()
            if (reduced) {
                binding.btnSkipIntro.visibility = View.GONE
                binding.btnSkipIntro.alpha = 1f
                if (hadFocus && showHud) focusDefaultPlayPause()
            } else {
                binding.btnSkipIntro.animate()
                    .alpha(0f)
                    .setDuration(200L)
                    .withEndAction {
                        binding.btnSkipIntro.visibility = View.GONE
                        binding.btnSkipIntro.alpha = 1f
                        if (hadFocus && showHud) focusDefaultPlayPause()
                    }
                    .start()
            }
        }
        skipIntroHideRunnable = hideTask
        mainHandler.postDelayed(hideTask, 5_000L)
    }

    private fun togglePlayPause() {
        val player = exoPlayer ?: return
        if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
        updatePlayPauseButton()
    }

    private fun preResolveNextEpisode() {
        preResolveJob?.cancel()
        val nextIdx = safeEpIdx() + 1
        val nextEp = episodesList().getOrNull(nextIdx) ?: return
        if (resolvedStreams.size > 48) {
            resolvedStreams.clear()
        }
        if (nextEp.linkM3u8.isNotBlank()) {
            preResolveJob = lifecycleScope.launch {
                delay(1_200L)
                HlsCacheProvider.prefetchHlsStart(this@PlayerActivity, nextEp.linkM3u8)
            }
            return
        }

        val wpServerType = nextEp.wpServerType ?: nextEp.yanServerType ?: return
        val wpBaseUrl = nextEp.wpBaseUrl ?: YanHh3dScraper.YAN_BASE
        val wpServerSv = nextEp.wpServerSv ?: "1"
        val wpPageUrl = nextEp.wpPageUrl ?: nextEp.yanPageUrl
        val isUltraLow = DeviceProfileResolver.isUltraLowRamDevice(this)
        val preloadDelayMs = if (isUltraLow) 1_800L else 1_000L
        if (wpServerType in setOf(
                Phim500SourceProvider.SERVER_TYPE_500PHIM,
                NguonCSourceProvider.SERVER_TYPE_NGUONC,
                KKPhimSourceProvider.SERVER_TYPE_KKPHIM
            )
        ) {
            val playUrl = wpPageUrl.orEmpty().ifBlank { nextEp.linkEmbed }
            if (playUrl.isBlank()) return
            val keyPrefix = when (wpServerType) {
                Phim500SourceProvider.SERVER_TYPE_500PHIM -> "p500"
                NguonCSourceProvider.SERVER_TYPE_NGUONC -> "nguonc"
                else -> "kkphim"
            }
            val cacheKey = "${keyPrefix}_$playUrl"
            val existing = resolvedStreams[cacheKey]
            if (existing != null) {
                if (existing.linkM3u8.isNotBlank()) {
                    HlsCacheProvider.registerStreamHeaders(existing.linkM3u8, existing.headers)
                    preResolveJob = lifecycleScope.launch {
                        delay(preloadDelayMs)
                        HlsCacheProvider.prefetchHlsStart(this@PlayerActivity, existing.linkM3u8)
                    }
                }
                return
            }
            preResolveJob = lifecycleScope.launch {
                delay(preloadDelayMs)
                runCatching {
                    val res = when (wpServerType) {
                        Phim500SourceProvider.SERVER_TYPE_500PHIM -> Phim500SourceProvider.resolveStreamResult(playUrl)
                        NguonCSourceProvider.SERVER_TYPE_NGUONC -> NguonCSourceProvider.resolveStreamResult(playUrl)
                        else -> KKPhimSourceProvider.resolveStreamResult(playUrl)
                    }
                    if (res.linkM3u8.isNotBlank()) {
                        resolvedStreams[cacheKey] = res
                        HlsCacheProvider.registerStreamHeaders(res.linkM3u8, res.headers)
                        HlsCacheProvider.prefetchHlsStart(this@PlayerActivity, res.linkM3u8)
                    }
                }
            }
            return
        }
        val isNowNext = wpServerType.startsWith("now:") && !wpPageUrl.isNullOrBlank()
        if (isNowNext) {
            val nowKey = "${wpBaseUrl}_${wpPageUrl}_$wpServerType"
            val existing = resolvedStreams[nowKey]
            if (existing != null) {
                if (existing.linkM3u8.isNotBlank()) {
                    preResolveJob = lifecycleScope.launch {
                        delay(preloadDelayMs)
                        HlsCacheProvider.prefetchHlsStart(this@PlayerActivity, existing.linkM3u8)
                    }
                }
                return
            }
            preResolveJob = lifecycleScope.launch {
                delay(preloadDelayMs)
                runCatching {
                    val res = YanHh3dNowScraper.resolveStream(wpPageUrl!!, wpServerType, wpBaseUrl)
                    if (res.linkM3u8.isNotBlank()) {
                        resolvedStreams[nowKey] = res
                        if (res.headers.isNotEmpty()) {
                            HlsCacheProvider.registerStreamHeaders(res.linkM3u8, res.headers)
                        }
                        HlsCacheProvider.prefetchHlsStart(this@PlayerActivity, res.linkM3u8)
                    }
                }
            }
            return
        }

        val wpPostId = nextEp.wpPostId ?: nextEp.yanPostId ?: return
        val wpEpSlug = nextEp.wpEpSlug ?: nextEp.yanEpSlug ?: return
        val wpKey = "${wpBaseUrl}_${wpPostId}_${wpEpSlug}_${wpServerType}_$wpServerSv"
        val existing = resolvedStreams[wpKey]
        if (existing != null) {
            if (existing.linkM3u8.isNotBlank()) {
                preResolveJob = lifecycleScope.launch {
                    delay(preloadDelayMs)
                    HlsCacheProvider.prefetchHlsStart(this@PlayerActivity, existing.linkM3u8)
                }
            }
            return
        }

        preResolveJob = lifecycleScope.launch {
            delay(preloadDelayMs)
            runCatching {
                val res = YanHh3dScraper.resolveStream(
                    baseUrl = wpBaseUrl,
                    postId = wpPostId,
                    epSlug = wpEpSlug,
                    serverType = wpServerType,
                    sv = wpServerSv,
                    refererUrl = wpPageUrl
                )
                if (res.linkM3u8.isNotBlank()) {
                    resolvedStreams[wpKey] = res
                    if (res.headers.isNotEmpty()) {
                        HlsCacheProvider.registerStreamHeaders(res.linkM3u8, res.headers)
                    }
                    HlsCacheProvider.prefetchHlsStart(this@PlayerActivity, res.linkM3u8)
                }
            }
        }
    }

    private fun updatePlayPauseButton() {
        val playing = exoPlayer?.isPlaying == true
        binding.btnPlayPause.setImageResource(
            if (playing) R.drawable.ic_cs_pause else R.drawable.ic_cs_play
        )
    }

    private fun seekByStep(deltaSec: Int) {
        val player = exoPlayer ?: return
        seekCoalescer?.seekBy(
            deltaMs = deltaSec * 1000L,
            currentPosMs = player.currentPosition,
            durationMs = player.duration.coerceAtLeast(0L)
        )
    }

    private fun persistWatchProgressNow() {
        val player = exoPlayer ?: return
        val posMs = player.currentPosition.coerceAtLeast(0L)
        val durMs = player.duration.coerceAtLeast(0L)
        if (posMs <= 5_000L || durMs <= 0L) return
        lastProgressPersistMs = System.currentTimeMillis()
        val epNum = currentEpisodeNum()
        val srvName = currentServer()?.serverName ?: "Trình phát Tích hợp"
        PrefsStore.saveProgress(
            WatchProgress(
                donghuaId = movie.id,
                title = movie.title,
                poster = movie.poster,
                episode = epNum,
                currentTime = posMs / 1000.0,
                duration = durMs / 1000.0,
                progressPct = ((posMs * 100L) / durMs).toInt().coerceIn(0, 100),
                server = srvName,
                audio = if (MovieRepository.isDubbedServerName(srvName)) "Thuyết Minh" else "Vietsub",
                updatedAt = lastProgressPersistMs
            )
        )
    }

    private fun updatePlaybackProgressUi(forceHudRefresh: Boolean = false) {
        val player = exoPlayer ?: return
        val posMs = player.currentPosition.coerceAtLeast(0L)
        val durMs = player.duration.coerceAtLeast(0L)
        val posSec = posMs / 1000L

        if (showHud || forceHudRefresh) {
            val bufMs = player.bufferedPosition.coerceAtLeast(0L)
            if (!isUserDraggingSeekBar) {
                if (forceHudRefresh || posSec != lastHudPosSec) {
                    lastHudPosSec = posSec
                    binding.txtCurrentTime.text = PlayerUtils.formatPlayerTimeMs(posMs)
                }
                if (forceHudRefresh || durMs != lastHudDurMs) {
                    lastHudDurMs = durMs
                    binding.txtDuration.text = PlayerUtils.formatPlayerTimeMs(durMs)
                }
                if (durMs > 0L) {
                    val prog = ((posMs * 1000L) / durMs).toInt().coerceIn(0, 1000)
                    val secProg = ((bufMs * 1000L) / durMs).toInt().coerceIn(0, 1000)
                    if (forceHudRefresh || prog != lastHudSeekProgress) {
                        lastHudSeekProgress = prog
                        binding.seekBar.progress = prog
                    }
                    if (forceHudRefresh || secProg != lastHudBufProgress) {
                        lastHudBufProgress = secProg
                        binding.seekBar.secondaryProgress = secProg
                    }
                }
            }

            val bufferedAheadSec = PlayerUtils.computeBufferedAheadSec(posMs, bufMs)
            if (forceHudRefresh || bufferedAheadSec != lastHudBufferedAheadSec) {
                lastHudBufferedAheadSec = bufferedAheadSec
                if (bufferedAheadSec >= 2L) {
                    binding.txtBufferedAhead.visibility = View.VISIBLE
                    binding.txtBufferedAhead.text = "+${bufferedAheadSec}s đệm"
                } else {
                    binding.txtBufferedAhead.visibility = View.GONE
                }
            }

            val fmtH = player.videoFormat?.height ?: 0
            val resLabel = when {
                fmtH >= 2000 -> "${fmtH}p 4K"
                fmtH > 0 -> "${fmtH}p"
                else -> movie.quality.ifBlank { "Auto" }
            }
            val fallbackSuffix = if (!currentStreamMatchedExactServer && !currentResolvedServerLabel.isNullOrBlank() && fmtH in 1..480) {
                " (dự phòng $currentResolvedServerLabel)"
            } else ""
            val nextBadge = "Trình phát Tích hợp • $resLabel$fallbackSuffix"
            if (forceHudRefresh || nextBadge != lastHudBadgeText) {
                lastHudBadgeText = nextBadge
                binding.txtPlayerBadge.text = nextBadge
            }
        }

        maybeShowSkipIntroForFiveSeconds(posSec)
        maybeTriggerOutroAutoNext(posMs, durMs)

        if (posSec > 5L && durMs > 0L) {
            val epNum = currentEpisodeNum()
            val pct = ((posMs * 100L) / durMs).toInt().coerceIn(0, 100)
            if (lastWatchedMarkedEp != epNum && (posSec >= 20L || pct >= 75)) {
                lastWatchedMarkedEp = epNum
                PrefsStore.markEpisodeWatched(movie.id, epNum)
            }
            val now = System.currentTimeMillis()
            if (now - lastProgressPersistMs >= 8_000L) {
                persistWatchProgressNow()
            }
        }
    }

    private fun updateQualityLevelsFromTracks(tracks: Tracks) {
        qualityOptions.clear()
        qualityOptions.add(QualityTrackOption(-2, "Nguồn tốt nhất", 0, Int.MAX_VALUE))
        qualityOptions.add(QualityTrackOption(-1, "Tự động (ABR)", 0, 0))
        var idx = 0
        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    if (fmt.height > 0) {
                        val label = "${fmt.height}p"
                        if (qualityOptions.none { it.height == fmt.height }) {
                            qualityOptions.add(QualityTrackOption(idx++, label, fmt.height, fmt.bitrate))
                        }
                    }
                }
            }
        }
        val activeLabel = qualityOptions.firstOrNull { it.index == activeQualityIdx }
            ?.label
            ?.replace("Nguồn tốt nhất", "Tốt nhất")
            ?.replace("Tự động (ABR)", "Auto")
            ?: PlayerUtils.quickQualityBadgeLabel(settings.defaultQuality, movie.quality)
        val curH = exoPlayer?.videoFormat?.height ?: 0
        val fallbackSuffix = if (!currentStreamMatchedExactServer && !currentResolvedServerLabel.isNullOrBlank() && curH in 1..480) {
            " (dự phòng $currentResolvedServerLabel)"
        } else ""
        val badgeText = "Trình phát Tích hợp • $activeLabel$fallbackSuffix"
        lastHudBadgeText = badgeText
        binding.txtPlayerBadge.text = badgeText
    }

    private fun applyVideoTrackConstraintsForCurrentPreset() {
        val ts = trackSelector ?: return
        val opt = qualityOptions.firstOrNull { it.index == activeQualityIdx }
        val builder = ts.buildUponParameters()
        val isUltraLow = DeviceProfileResolver.isUltraLowRamDevice(this)
        if (opt == null || opt.index < 0 || opt.height <= 0) {
            val isBest = opt?.index == -2 || (opt == null && PlayerUtils.isBestQualityPreset(settings.defaultQuality))
            val presetMaxH = if (opt?.index == -2) null else PlayerUtils.maxHeightForQualityPreset(settings.defaultQuality)
            val deviceCapH = DeviceProfileResolver.recommendedMaxVideoHeight(this, presetMaxH)
            builder.setForceHighestSupportedBitrate(isBest && !(isUltraLow && presetMaxH == null))
            if (deviceCapH != null) {
                builder.setMaxVideoSize(Int.MAX_VALUE, deviceCapH).setMinVideoSize(0, 0)
            } else {
                builder.clearVideoSizeConstraints()
            }
            if (isUltraLow && presetMaxH == null) {
                builder.setMaxVideoBitrate(10_000_000)
            }
        } else {
            builder.setForceHighestSupportedBitrate(false)
            builder.setMaxVideoSize(Int.MAX_VALUE, opt.height)
            builder.setMinVideoSize(0, opt.height)
        }
        ts.setParameters(builder)
    }

    private fun selectQuality(opt: QualityTrackOption) {
        val ts = trackSelector ?: return
        activeQualityIdx = opt.index
        val isUltraLow = DeviceProfileResolver.isUltraLowRamDevice(this)
        val builder = ts.buildUponParameters()
        if (opt.index == -2) {
            builder.setForceHighestSupportedBitrate(!isUltraLow)
            val deviceCapH = DeviceProfileResolver.recommendedMaxVideoHeight(this, null)
            if (deviceCapH != null) {
                builder.setMaxVideoSize(Int.MAX_VALUE, deviceCapH).setMinVideoSize(0, 0)
            } else {
                builder.clearVideoSizeConstraints()
            }
            if (isUltraLow) {
                builder.setMaxVideoBitrate(10_000_000)
            }
        } else if (opt.index < 0 || opt.height <= 0) {
            builder.setForceHighestSupportedBitrate(false)
            val deviceCapH = DeviceProfileResolver.recommendedMaxVideoHeight(this, null)
            if (deviceCapH != null) {
                builder.setMaxVideoSize(Int.MAX_VALUE, deviceCapH).setMinVideoSize(0, 0)
            } else {
                builder.clearVideoSizeConstraints()
            }
            if (isUltraLow) {
                builder.setMaxVideoBitrate(10_000_000)
            }
        } else {
            builder.setForceHighestSupportedBitrate(false)
            builder.setMaxVideoSize(Int.MAX_VALUE, opt.height)
            builder.setMinVideoSize(0, opt.height)
        }
        ts.setParameters(builder)
        val cleanLabel = opt.label
            .replace("Nguồn tốt nhất", "Tốt nhất")
            .replace("Tự động (ABR)", "Auto")
        val badgeText = "Trình phát Tích hợp • $cleanLabel"
        lastHudBadgeText = badgeText
        binding.txtPlayerBadge.text = badgeText
        closeDrawer()
        showToast("Chất lượng: ${opt.label}")
    }

    private fun applyAspectRatioToPlayerView() {
        binding.playerView.resizeMode = when (aspectMode) {
            AspectMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            AspectMode.COVER -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectMode.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            AspectMode.RATIO_4_3 -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
        }
        binding.txtActionAspect.text = if (isCompactPortraitActions()) "Tỷ lệ" else aspectMode.label
    }

    private fun updateHudFocusRouting() {
        val bottomButtons = listOf(
            binding.btnLockScreen,
            binding.btnActionAspect,
            binding.btnRewind,
            binding.btnPlayPause,
            binding.btnForward,
            binding.btnActionNextEp,
            binding.btnQuickSpeed,
            binding.btnActionEpisodes
        )

        // 3 tầng điều khiển đồng nhất cho MiTV4 & thiết bị phím cứng:
        // Hàng 1 (TopBar: ← ↔ Nguồn) ↕ Hàng 2 (SeekBar tua mượt Trái/Phải + OK Play/Pause) ↕ Hàng 3 (8 nút đáy xoay vòng)
        binding.seekBar.isFocusable = true
        binding.seekBar.isFocusableInTouchMode = !isTvProfile
        binding.seekBar.nextFocusLeftId = R.id.seekBar
        binding.seekBar.nextFocusRightId = R.id.seekBar
        binding.seekBar.nextFocusUpId = lastTopHudFocusId
        binding.seekBar.nextFocusDownId = lastBottomHudFocusId

        binding.btnBack.nextFocusLeftId = R.id.btnActionSources
        binding.btnBack.nextFocusRightId = R.id.btnActionSources
        binding.btnBack.nextFocusUpId = R.id.btnBack
        binding.btnBack.nextFocusDownId = R.id.seekBar

        binding.btnActionSources.nextFocusLeftId = R.id.btnBack
        binding.btnActionSources.nextFocusRightId = R.id.btnBack
        binding.btnActionSources.nextFocusUpId = R.id.btnActionSources
        binding.btnActionSources.nextFocusDownId = R.id.seekBar

        for (i in bottomButtons.indices) {
            val btn = bottomButtons[i]
            val prevBtn = bottomButtons[(i - 1 + bottomButtons.size) % bottomButtons.size]
            val nextBtn = bottomButtons[(i + 1) % bottomButtons.size]
            btn.nextFocusLeftId = prevBtn.id
            btn.nextFocusRightId = nextBtn.id
            btn.nextFocusUpId = R.id.seekBar
            btn.nextFocusDownId = btn.id
        }
        focusDefaultPlayPause(onlyWhenUninitialized = true)
    }

    private fun isViewInside(view: View?, container: View): Boolean {
        var cur: Any? = view
        while (cur is View) {
            if (cur === container) return true
            cur = cur.parent
        }
        return false
    }

    private fun focusDefaultPlayPause(onlyWhenUninitialized: Boolean = false) {
        if (isLocked || activeDrawer != PlayerDrawerType.NONE) return
        if (autoNextOverlayBinding?.autoNextOverlay?.visibility == View.VISIBLE) return
        if (errorOverlayBinding?.errorOverlay?.visibility == View.VISIBLE) return
        if (binding.hudContainer.visibility != View.VISIBLE) return
        val cur = currentFocus
        if (onlyWhenUninitialized && cur != null && cur !== binding.btnBack && isViewInside(cur, binding.hudContainer)) {
            return
        }
        binding.btnPlayPause.requestFocus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            focusDefaultPlayPause(onlyWhenUninitialized = true)
        }
    }

    private fun drawerItemBackground(
        bgColor: Int,
        normalStrokeColor: Int? = null,
        radiusDp: Float = 12f
    ): android.graphics.drawable.StateListDrawable {
        val rPx = ThemeManager.dp(this, radiusDp).toFloat()
        val normal = GradientDrawable().apply {
            cornerRadius = rPx
            setColor(bgColor)
            if (normalStrokeColor != null) setStroke(2, normalStrokeColor)
        }
        val focused = GradientDrawable().apply {
            cornerRadius = rPx
            setColor(bgColor)
            setStroke(ThemeManager.dp(this@PlayerActivity, 2.5f).coerceAtLeast(3), themeAccent)
        }
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    // =====================================================
    // Right Overlay Drawer (4 modes)
    // =====================================================
    private fun toggleDrawer(type: PlayerDrawerType) {
        if (activeDrawer == type) {
            closeDrawer()
        } else {
            if (activeDrawer == PlayerDrawerType.NONE) {
                val cur = currentFocus
                val drawerRoot = drawerBinding?.playerDrawer
                if (cur != null && cur.parent != drawerRoot) {
                    lastFocusedBeforeDrawer = cur
                }
            }
            activeDrawer = type
            renderDrawer()
        }
    }

    private fun closeDrawer() {
        activeDrawer = PlayerDrawerType.NONE
        drawerBinding?.playerDrawer?.visibility = View.GONE
        binding.hudContainer.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        val prev = lastFocusedBeforeDrawer
        lastFocusedBeforeDrawer = null
        binding.hudContainer.post {
            if (prev != null && prev.isShown && prev.isFocusable && prev !== binding.btnBack) {
                prev.requestFocus()
            } else {
                focusDefaultPlayPause()
            }
        }
    }

    private fun renderDrawer(preserveFocus: Boolean = false) {
        val db = ensureDrawerBinding()
        hideSkipIntroPillImmediate()
        val focusTag = if (preserveFocus) currentFocus?.tag as? String else null
        val scrollY = if (preserveFocus) db.drawerContentScroll.scrollY else -1
        binding.hudContainer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        ensureDrawerController().render(
            activeDrawer = activeDrawer,
            preserveFocusTag = focusTag,
            restoreScrollY = scrollY
        )
    }

    // =====================================================
    // TV Remote D-Pad & Keyboard Shortcuts
    // =====================================================
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN &&
            showHud &&
            !isLocked &&
            activeDrawer == PlayerDrawerType.NONE &&
            errorOverlayBinding?.errorOverlay?.visibility != View.VISIBLE &&
            autoNextOverlayBinding?.autoNextOverlay?.visibility != View.VISIBLE
        ) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                KeyEvent.KEYCODE_MEDIA_REWIND -> resetHudAutoHideTimer()
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // 1. Modal Error Overlay: khóa trọn điều khiển remote trong 2 nút Thử lại / Đóng
        val errBinding = errorOverlayBinding
        if (errBinding != null && errBinding.errorOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                finish()
                return true
            }
            val focused = currentFocus
            if (focused == null || !isViewInside(focused, errBinding.errorOverlay)) {
                errBinding.btnRetryStream.requestFocus()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // 2. Modal Auto-Next Overlay: khóa trọn điều khiển remote trong 2 nút Hủy / Phát ngay
        val nextBinding = autoNextOverlayBinding
        if (nextBinding != null && nextBinding.autoNextOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                cancelAutoNextCountdown(userCancelled = true)
                return true
            }
            val focused = currentFocus
            if (focused == null || !isViewInside(focused, nextBinding.autoNextOverlay)) {
                nextBinding.btnPlayNextNow.requestFocus()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // 3. Drawer đang mở: Back / Menu đóng Drawer, còn lại để Drawer tự điều hướng D-Pad
        if (activeDrawer != PlayerDrawerType.NONE) {
            if (keyCode == KeyEvent.KEYCODE_BACK ||
                keyCode == KeyEvent.KEYCODE_ESCAPE ||
                keyCode == KeyEvent.KEYCODE_MENU
            ) {
                closeDrawer()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // 4. Trạng thái Khóa màn hình: Back mở khóa ngay; phím D-Pad đánh thức nút mở khóa để bấm OK không bị kẹt trên MiTV4
        if (isLocked) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                    unlockScreen()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (binding.btnUnlockScreen.visibility == View.VISIBLE) {
                        unlockScreen()
                    } else {
                        resetUnlockHideTimer()
                        binding.btnUnlockScreen.requestFocus()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    resetUnlockHideTimer()
                    binding.btnUnlockScreen.requestFocus()
                    return true
                }
                else -> return true
            }
        }

        // 5. Phím Back / Escape: trên MiTV4, nếu HUD đang mở (và không bị treo loading) thì ẩn HUD trước, bấm lần 2 mới thoát
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (isTvProfile && showHud && binding.loadingOverlay.visibility != View.VISIBLE) {
                hideHud()
                return true
            }
            finish()
            return true
        }

        val wasHudVisible = showHud
        val repeatCount = event?.repeatCount ?: 0

        // 6. Bỏ qua Intro 1 chạm bằng OK trên TV khi pill đang hiện lúc HUD ẩn
        if (!wasHudVisible &&
            binding.btnSkipIntro.visibility == View.VISIBLE &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            performSkipIntro()
            return true
        }

        when (keyCode) {
            KeyEvent.KEYCODE_MENU -> {
                wakeHud()
                toggleDrawer(PlayerDrawerType.SOURCES)
                return true
            }
            KeyEvent.KEYCODE_INFO -> {
                wakeHud()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K -> {
                wakeHud()
                togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                wakeHud()
                exoPlayer?.play()
                updatePlayPauseButton()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                wakeHud()
                exoPlayer?.pause()
                updatePlayPauseButton()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_L -> {
                wakeHud(focusTargetView = binding.seekBar)
                val step = PlayerUtils.computeRemoteSeekStepSec(seekStep, repeatCount, exoPlayer?.duration ?: 0L)
                seekByStep(step)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_J -> {
                wakeHud(focusTargetView = binding.seekBar)
                val step = PlayerUtils.computeRemoteSeekStepSec(seekStep, repeatCount, exoPlayer?.duration ?: 0L)
                seekByStep(-step)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val focused = currentFocus
                if (!wasHudVisible || focused == null || focused === binding.seekBar || !isViewInside(focused, binding.hudContainer)) {
                    wakeHud(focusTargetView = binding.seekBar)
                    val step = PlayerUtils.computeRemoteSeekStepSec(seekStep, repeatCount, exoPlayer?.duration ?: 0L)
                    seekByStep(-step)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val focused = currentFocus
                if (!wasHudVisible || focused == null || focused === binding.seekBar || !isViewInside(focused, binding.hudContainer)) {
                    wakeHud(focusTargetView = binding.seekBar)
                    val step = PlayerUtils.computeRemoteSeekStepSec(seekStep, repeatCount, exoPlayer?.duration ?: 0L)
                    seekByStep(step)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                val focused = currentFocus
                if (!wasHudVisible || focused == null || !isViewInside(focused, binding.hudContainer)) {
                    // Bấm Lên khi HUD ẩn: mở HUD và đặt thẳng vào thanh kéo thời lượng để tua tức thì
                    wakeHud(focusTargetView = if (isTvProfile) binding.seekBar else binding.btnPlayPause)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                val focused = currentFocus
                if (!wasHudVisible || focused == null || !isViewInside(focused, binding.hudContainer)) {
                    wakeHud(focusTargetView = binding.btnPlayPause)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                val focused = currentFocus
                if (!wasHudVisible || focused == null || !isViewInside(focused, binding.hudContainer)) {
                    wakeHud(focusTargetView = binding.btnPlayPause)
                    togglePlayPause()
                    return true
                }
            }
            KeyEvent.KEYCODE_S -> {
                wakeHud()
                performSkipIntro()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_N -> {
                wakeHud()
                if (currentEpIdx < totalEpisodesCount() - 1) switchToEpisode(currentEpIdx + 1)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_P -> {
                wakeHud()
                if (safeEpIdx() > 0) switchToEpisode(safeEpIdx() - 1)
                return true
            }
            KeyEvent.KEYCODE_M -> {
                val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val next = if (cur > 0) 0 else max / 2
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                showVerticalGestureHud(false, ((next.toFloat() / max) * 100).toInt())
                return true
            }
            KeyEvent.KEYCODE_F -> {
                wakeHud()
                binding.btnFullscreen.performClick()
                return true
            }
        }

        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            wakeHud()
            val digit = keyCode - KeyEvent.KEYCODE_0
            val dur = exoPlayer?.duration ?: 0L
            if (dur > 0L) {
                val targetMs = (dur * (digit * 0.1)).toLong()
                exoPlayer?.seekTo(targetMs)
                return true
            }
        }

        wakeHud()
        return super.onKeyDown(keyCode, event)
    }

    // =====================================================
    // Auto-Next 5s (cuối tập & Skip Outro thông minh), HUD Timers & PiP
    // =====================================================
    private fun maybeTriggerOutroAutoNext(posMs: Long, durMs: Long) {
        if (pendingResumeSeekMs > 0L || isUserDraggingSeekBar || isLocked || activeDrawer != PlayerDrawerType.NONE) {
            return
        }
        val player = exoPlayer ?: return
        if (!player.isPlaying) return
        val epKey = "${movie.id}_${currentEpIdx}_$activeServerIdx"
        val alreadyHandled = (outroTriggeredEpKey == epKey || outroCancelledEpKey == epKey)
        if (!PlayerUtils.shouldTriggerOutroCountdown(
                posMs = posMs,
                durMs = durMs,
                outroSec = skipOutroSec,
                autoNextEnabled = settings.autoNext,
                hasNextEpisode = currentEpIdx < totalEpisodesCount() - 1,
                alreadyTriggered = alreadyHandled
            )
        ) {
            return
        }
        outroTriggeredEpKey = epKey
        val epNum = currentEpisodeNum()
        if (lastWatchedMarkedEp != epNum) {
            lastWatchedMarkedEp = epNum
            PrefsStore.markEpisodeWatched(movie.id, epNum)
        }
        persistWatchProgressNow()
        val remainingSec = ((durMs - posMs) / 1000L).toInt().coerceIn(1, 5)
        startAutoNextCountdown(outroSec = skipOutroSec, initialCountdownSec = minOf(5, remainingSec))
    }

    private fun startAutoNextCountdown(outroSec: Int = 0, initialCountdownSec: Int = 5) {
        autoNextJob?.cancel()
        hideSkipIntroPillImmediate()
        val nextName = episodesList().getOrNull(currentEpIdx + 1)?.name ?: "Tập ${currentEpIdx + 2}"
        binding.hudContainer.visibility = View.GONE
        binding.hudContainer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        val ab = ensureAutoNextOverlayBinding()
        ab.txtAutoNextLabel.text = if (outroSec > 0) {
            "BỎ QUA OUTRO (${outroSec}s CUỐI) • TẬP TIẾP THEO"
        } else {
            getString(com.hoathinh3d.donghua.R.string.player_auto_next_title)
        }
        ab.autoNextOverlay.visibility = View.VISIBLE
        if (isTvProfile) ab.btnPlayNextNow.post { ab.btnPlayNextNow.requestFocus() }

        val totalSec = initialCountdownSec.coerceIn(1, 5)
        autoNextJob = lifecycleScope.launch {
            for (sec in totalSec downTo 1) {
                ab.txtAutoNextCountdown.text = if (outroSec > 0) {
                    "$nextName sẽ phát sau ${sec}s (bỏ qua phần kết)"
                } else {
                    "$nextName sẽ phát sau ${sec}s"
                }
                delay(1000L)
            }
            ab.autoNextOverlay.visibility = View.GONE
            binding.hudContainer.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            if (currentEpIdx < totalEpisodesCount() - 1) {
                switchToEpisode(currentEpIdx + 1)
            }
        }
    }

    private fun cancelAutoNextCountdown(userCancelled: Boolean = false) {
        if (userCancelled) {
            outroCancelledEpKey = "${movie.id}_${currentEpIdx}_$activeServerIdx"
        }
        autoNextJob?.cancel()
        autoNextJob = null
        autoNextOverlayBinding?.autoNextOverlay?.visibility = View.GONE
        if (activeDrawer == PlayerDrawerType.NONE &&
            errorOverlayBinding?.errorOverlay?.visibility != View.VISIBLE
        ) {
            binding.hudContainer.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        if (!isLocked) wakeHud()
    }

    private fun wakeHud(focusTargetView: View? = null) {
        if (isLocked) return
        val wasVisible = showHud && binding.hudContainer.visibility == View.VISIBLE
        showHud = true
        binding.hudContainer.visibility = View.VISIBLE
        if (!wasVisible) {
            updatePlaybackProgressUi(forceHudRefresh = true)
        }
        if (focusTargetView != null && focusTargetView.isFocusable &&
            activeDrawer == PlayerDrawerType.NONE &&
            autoNextOverlayBinding?.autoNextOverlay?.visibility != View.VISIBLE &&
            errorOverlayBinding?.errorOverlay?.visibility != View.VISIBLE
        ) {
            focusTargetView.requestFocus()
            if (!wasVisible) {
                focusTargetView.post {
                    if (showHud && activeDrawer == PlayerDrawerType.NONE) {
                        focusTargetView.requestFocus()
                    }
                }
            }
        } else if (!wasVisible) {
            focusDefaultPlayPause()
            binding.btnPlayPause.post { focusDefaultPlayPause(onlyWhenUninitialized = true) }
        } else {
            focusDefaultPlayPause(onlyWhenUninitialized = true)
        }
        resetHudAutoHideTimer()
    }

    private fun resetHudAutoHideTimer() {
        hudHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (exoPlayer?.isPlaying == true && activeDrawer == PlayerDrawerType.NONE && !isUserDraggingSeekBar) {
                hideHud()
            }
        }
        hudHideRunnable = r
        mainHandler.postDelayed(r, if (isTvProfile) 6000L else 3500L)
    }

    private fun hideHud() {
        showHud = false
        hideSeekThumbPreview()
        updateSeekBarFocusAppearance(false)
        binding.hudContainer.visibility = View.GONE
    }

    private val unlockHideHandler = Handler(Looper.getMainLooper())
    private val unlockHideRunnable = Runnable {
        if (isLocked) {
            binding.btnUnlockScreen.animate().cancel()
            val reduced = DeviceProfileResolver.shouldUseReducedMotion(this, deviceProfile, settings.reducedMotion)
            val dur = if (reduced) 0L else 300L
            if (dur == 0L) {
                binding.btnUnlockScreen.visibility = View.GONE
            } else {
                binding.btnUnlockScreen.animate()
                    .alpha(0f)
                    .setDuration(dur)
                    .withEndAction {
                        if (isLocked) binding.btnUnlockScreen.visibility = View.GONE
                    }
                    .start()
            }
        }
    }

    private fun resetUnlockHideTimer() {
        unlockHideHandler.removeCallbacks(unlockHideRunnable)
        binding.btnUnlockScreen.animate().cancel()
        binding.btnUnlockScreen.alpha = 1f
        binding.btnUnlockScreen.visibility = View.VISIBLE
        unlockHideHandler.postDelayed(unlockHideRunnable, 3000L)
    }

    private fun cancelUnlockHideTimer() {
        unlockHideHandler.removeCallbacks(unlockHideRunnable)
    }

    private fun applySleepTimer(minutes: Int) {
        sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepTimerRunnable = null
        sleepTimerMinutes = minutes
        if (minutes <= 0) {
            sleepTimerEndAtMs = 0L
            showToast("Đã tắt hẹn giờ tắt trình phát")
            return
        }
        val delayMs = minutes * 60_000L
        sleepTimerEndAtMs = System.currentTimeMillis() + delayMs
        val r = Runnable {
            sleepTimerMinutes = 0
            sleepTimerEndAtMs = 0L
            exoPlayer?.pause()
            persistWatchProgressNow()
            showToast("Đã hết giờ hẹn — tự tạm dừng phim")
        }
        sleepTimerRunnable = r
        mainHandler.postDelayed(r, delayMs)
        showToast("Sẽ tự tạm dừng phát sau $minutes phút")
    }

    private fun applyBrightness(value: Float) {
        brightness = value.coerceIn(0.15f, 1.0f)
        window.attributes = window.attributes.apply { screenBrightness = brightness }
        binding.brightnessDimmer.alpha = ((1f - brightness) * 0.82f).coerceIn(0f, 0.72f)
    }

    private fun showVerticalGestureHud(isBrightness: Boolean, pct: Int) {
        val lp = binding.verticalGestureHud.layoutParams as FrameLayout.LayoutParams
        lp.gravity = if (isBrightness) {
            android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        } else {
            android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
        }
        binding.verticalGestureHud.layoutParams = lp
        binding.verticalGestureIcon.text = when {
            isBrightness -> "SÁNG"
            pct == 0 -> "TẮT"
            else -> "LOA"
        }
        binding.verticalGestureIcon.textSize = 11f
        val clampedPct = pct.coerceIn(0, 100)
        val totalPx = (96f * resources.displayMetrics.density).toInt()
        binding.verticalGestureFill.layoutParams = binding.verticalGestureFill.layoutParams.apply {
            height = ((clampedPct / 100f) * totalPx).toInt().coerceAtLeast(0)
        }
        binding.verticalGestureFill.setBackgroundColor(
            if (isBrightness) Color.parseColor("#FBBF24") else themeAccent
        )
        binding.verticalGesturePct.text = "$clampedPct%"
        binding.verticalGestureLabel.text = if (isBrightness) "Độ sáng" else "Âm lượng"
        binding.verticalGestureHud.visibility = View.VISIBLE
        scheduleGestureOverlayHide()
    }

    private fun showDoubleTapRipple(left: Boolean) {
        val target = if (left) binding.rippleLeft else binding.rippleRight
        target.text = if (left) "<< -${seekStep}s" else "+${seekStep}s >>"
        target.visibility = View.VISIBLE
        if (left) {
            rippleLeftHideRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { binding.rippleLeft.visibility = View.GONE }
            rippleLeftHideRunnable = r
            mainHandler.postDelayed(r, 550L)
        } else {
            rippleRightHideRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { binding.rippleRight.visibility = View.GONE }
            rippleRightHideRunnable = r
            mainHandler.postDelayed(r, 550L)
        }
    }

    private fun scheduleGestureOverlayHide() {
        gestureFadeRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            binding.verticalGestureHud.visibility = View.GONE
            binding.seekPreviewPill.visibility = View.GONE
        }
        gestureFadeRunnable = r
        mainHandler.postDelayed(r, 850L)
    }

    private fun loadStoryboardVtt(vttUrl: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val vttText = runCatching {
                com.hoathinh3d.donghua.core.HttpClientProvider.getText(vttUrl, timeoutMs = 5000L)
            }.getOrNull().orEmpty()
            val cues = StoryboardParser.parseVtt(vttText, vttUrl)
            if (cues.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    storyboardCues = cues
                }
            }
        }
    }

    private fun showSeekThumbPreview(targetMs: Long, deltaMs: Long, autoHide: Boolean) {
        seekThumbHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val card = binding.seekThumbCard
        binding.txtSeekThumbTime.text = PlayerUtils.formatPlayerTimeMs(targetMs)
        binding.txtSeekThumbDelta.text = PlayerUtils.formatSeekDelta(deltaMs)
        binding.txtSeekThumbDelta.setTextColor(
            when {
                deltaMs > 0L -> themeAccent
                deltaMs < 0L -> Color.parseColor("#F87171")
                else -> Color.parseColor("#CBD5E1")
            }
        )
        val hasCue = bindStoryboardFrameTo(binding.imgSeekThumb, targetMs, showFallbackPoster = true)
        binding.txtSeekThumbMode.text = if (hasCue) "STORYBOARD" else "TẬP ${currentEpisodeNum()}"
        if (card.visibility != View.VISIBLE) {
            card.visibility = View.VISIBLE
        }
        val positionCard = {
            val sb = binding.seekBar
            val barW = sb.width
            val cardW = card.width.takeIf { it > 0 } ?: (164f * resources.displayMetrics.density).toInt()
            val parentW = binding.bottomBar.width - binding.bottomBar.paddingLeft - binding.bottomBar.paddingRight
            val dur = exoPlayer?.duration?.takeIf { it > 0L } ?: 1L
            val ratio = (targetMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            val thumbCenterX = sb.left + (barW * ratio)
            val maxTx = (parentW - cardW).coerceAtLeast(0).toFloat()
            card.translationX = (thumbCenterX - (cardW / 2f)).coerceIn(0f, maxTx)
        }
        if (card.width > 0 && binding.seekBar.width > 0) {
            positionCard()
        } else {
            card.post { positionCard() }
        }
        if (autoHide) {
            val r = Runnable { hideSeekThumbPreview() }
            seekThumbHideRunnable = r
            mainHandler.postDelayed(r, 900L)
        }
    }

    private fun hideSeekThumbPreview() {
        seekThumbHideRunnable?.let { mainHandler.removeCallbacks(it) }
        binding.seekThumbCard.visibility = View.GONE
    }

    private class SpriteSliceDrawable(
        private val bitmap: android.graphics.Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ) : Drawable() {
        private val srcRect = Rect(left, top, right, bottom)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        override fun draw(canvas: Canvas) {
            if (!bitmap.isRecycled) {
                canvas.drawBitmap(bitmap, srcRect, bounds, paint)
            }
        }

        override fun getIntrinsicWidth(): Int = srcRect.width()
        override fun getIntrinsicHeight(): Int = srcRect.height()
        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }
        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun bindStoryboardFrameTo(
        imageView: android.widget.ImageView,
        targetMs: Long,
        showFallbackPoster: Boolean
    ): Boolean {
        val cue = StoryboardParser.findCueAt(storyboardCues, targetMs)
        if (cue != null) {
            imageView.visibility = View.VISIBLE
            if (imageView.tag == cue && imageView.drawable != null) {
                return true
            }
            val cachedSprite = storyboardSprites.get(cue.imageUrl)
            val sheet = cachedSprite?.bitmap
            if (sheet != null && !sheet.isRecycled) {
                imageView.tag = cue
                imageView.setTag(R.id.seekThumbCard, null)
                if (cue.hasCrop && sheet.width > 0 && sheet.height > 0) {
                    val sample = cachedSprite.sampleSize.coerceAtLeast(1)
                    val cx = (cue.x / sample).coerceIn(0, (sheet.width - 1).coerceAtLeast(0))
                    val cy = (cue.y / sample).coerceIn(0, (sheet.height - 1).coerceAtLeast(0))
                    val cw = (cue.w / sample).coerceIn(1, (sheet.width - cx).coerceAtLeast(1))
                    val ch = (cue.h / sample).coerceIn(1, (sheet.height - cy).coerceAtLeast(1))
                    imageView.setImageDrawable(SpriteSliceDrawable(sheet, cx, cy, cx + cw, cy + ch))
                } else {
                    imageView.setImageBitmap(sheet)
                }
                return true
            }
            if (storyboardRequestedUrls.add(cue.imageUrl)) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val req = okhttp3.Request.Builder()
                        .url(cue.imageUrl)
                        .header("User-Agent", com.hoathinh3d.donghua.core.HttpClientProvider.DEFAULT_UA)
                        .build()
                    val decoded = runCatching {
                        com.hoathinh3d.donghua.core.HttpClientProvider.okHttpClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val body = resp.body ?: return@use null
                            val maxBytes = 4 * 1024 * 1024
                            val bytes = body.byteStream().use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buf = ByteArray(8192)
                                var total = 0
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    total += n
                                    if (total > maxBytes) return@use null
                                    out.write(buf, 0, n)
                                }
                                out.toByteArray()
                            } ?: return@use null
                            val bounds = android.graphics.BitmapFactory.Options().apply {
                                inJustDecodeBounds = true
                            }
                            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                            var sampleSize = 1
                            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                            while (maxDim / sampleSize > 1920) {
                                sampleSize *= 2
                            }
                            val opts = android.graphics.BitmapFactory.Options().apply {
                                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                                inSampleSize = sampleSize
                            }
                            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                                ?: return@use null
                            CachedSprite(bmp, sampleSize)
                        }
                    }.getOrNull()
                    if (decoded != null) {
                        storyboardSprites.put(cue.imageUrl, decoded)
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed &&
                                (binding.seekThumbCard.visibility == View.VISIBLE || binding.seekPreviewPill.visibility == View.VISIBLE)
                            ) {
                                bindStoryboardFrameTo(imageView, targetMs, showFallbackPoster)
                            }
                        }
                    } else {
                        storyboardRequestedUrls.remove(cue.imageUrl)
                    }
                }
            }
            if (!showFallbackPoster) return true
        } else if (!showFallbackPoster) {
            imageView.visibility = View.GONE
            return false
        }

        val thumbUrl = movie.thumb?.takeIf { it.isNotBlank() } ?: movie.poster
        if (thumbUrl.isNotBlank()) {
            imageView.visibility = View.VISIBLE
            if (imageView.getTag(R.id.seekThumbCard) != thumbUrl || imageView.drawable == null) {
                imageView.setTag(R.id.seekThumbCard, thumbUrl)
                imageView.tag = null
                val isLowRam = DeviceProfileResolver.isLowRamDevice(this)
                var glideReq = com.bumptech.glide.Glide.with(this)
                    .load(thumbUrl)
                    .override(160, 90)
                    .centerCrop()
                    .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.AUTOMATIC)
                if (isLowRam) {
                    glideReq = glideReq.format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565).dontAnimate()
                }
                glideReq.into(imageView)
            }
        } else {
            imageView.visibility = View.GONE
        }
        return false
    }

    private fun enterPipSafe() {
        if (isTvProfile || isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            runCatching {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            binding.hudContainer.visibility = View.GONE
            drawerBinding?.playerDrawer?.visibility = View.GONE
        } else {
            binding.hudContainer.visibility = View.VISIBLE
            wakeHud()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isTvProfile && !isPickingSubtitle && exoPlayer?.isPlaying == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            enterPipSafe()
        }
    }

    private fun showToast(msg: String) {
        activeToast?.cancel()
        activeToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
    }

    override fun onResume() {
        super.onResume()
        isPickingSubtitle = false
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.post(progressTicker)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(progressTicker)
        persistWatchProgressNow()
        PrefsStore.flushPendingWrites()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) return
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        activeToast?.cancel()
        activeToast = null
        persistWatchProgressNow()
        PrefsStore.flushPendingWrites()
        cancelUnlockHideTimer()
        sleepTimerRunnable = null
        drawerController = null
        drawerBinding = null
        errorOverlayBinding = null
        autoNextOverlayBinding = null
        mainHandler.removeCallbacksAndMessages(null)
        storyboardSprites.evictAll()
        seekCoalescer?.release()
        audioDrc.release()
        loadEpisodeJob?.cancel()
        preResolveJob?.cancel()
        retryStreamJob?.cancel()
        decoderRetryRunnable = null
        autoNextJob?.cancel()
        hlsMediaSourceFactory = null
        exoPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }
}
