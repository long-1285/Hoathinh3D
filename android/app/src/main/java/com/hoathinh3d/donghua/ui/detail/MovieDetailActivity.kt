package com.hoathinh3d.donghua.ui.detail

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.hoathinh3d.donghua.R
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.core.ThemeManager
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.offline.HlsOfflineManager
import com.hoathinh3d.donghua.data.source.KKPhimSourceProvider
import com.hoathinh3d.donghua.data.source.MovieRepository
import com.hoathinh3d.donghua.data.source.NguonCSourceProvider
import com.hoathinh3d.donghua.data.source.Phim500SourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
import com.hoathinh3d.donghua.databinding.ActivityMovieDetailBinding
import com.hoathinh3d.donghua.player.HlsCacheProvider
import com.hoathinh3d.donghua.player.PlayerActivity
import com.hoathinh3d.donghua.player.PlayerUtils
import kotlinx.coroutines.launch

class MovieDetailActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_MOVIE = "extra_movie"

        fun createIntent(context: Context, movie: DonghuaMovie): Intent {
            return Intent(context, MovieDetailActivity::class.java).apply {
                putExtra(EXTRA_MOVIE, movie)
            }
        }
    }

    private lateinit var binding: ActivityMovieDetailBinding
    private var movie: DonghuaMovie = InitialData.INITIAL_DONGHUA_CATALOG.first()
    private var serverGroups: List<ServerGroup> = emptyList()
    private var activeServerIdx = 0
    private var selectedAudioIsDub = true
    private var hasUserPickedAudioTab = false
    private var epRangeIdx = 0
    private var isDescriptionExpanded = false
    private var pendingFocusTag: String? = null
    private var insetTopPx = 0
    private var insetBottomPx = 0
    private var isDetailLoading = false
    private var lastDetailSkeletonKey: String? = null
    private var detailSkeletonAnimator: ObjectAnimator? = null
    private var siblingSeasons: List<DonghuaMovie> = emptyList()
    private var detailLoadJob: kotlinx.coroutines.Job? = null
    private var seasonLoadJob: kotlinx.coroutines.Job? = null
    private var prewarmJob: kotlinx.coroutines.Job? = null
    private var lastLoadedBackdropUrl: String? = null
    private var lastLoadedPosterUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMovieDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        @Suppress("DEPRECATION")
        val m = intent.getSerializableExtra(EXTRA_MOVIE) as? DonghuaMovie
        if (m != null) movie = m

        val settings = PrefsStore.getSettings()
        serverGroups = movie.serverGroups.orEmpty()
        syncAudioAndServerSelection()

        val resolvedDevice = DeviceProfileResolver.resolve(this, settings.deviceMode)
        binding.episodeGridContainer.columnCount = when (resolvedDevice) {
            ResolvedDeviceProfile.MOBILE -> 4
            ResolvedDeviceProfile.TABLET -> 6
            ResolvedDeviceProfile.TV -> 8
        }
        val backdropFrame = binding.imgDetailBackdrop.parent as? android.view.ViewGroup
        backdropFrame?.layoutParams = backdropFrame?.layoutParams?.apply {
            height = ThemeManager.dp(
                this@MovieDetailActivity,
                when (resolvedDevice) {
                    ResolvedDeviceProfile.MOBILE -> 216f
                    ResolvedDeviceProfile.TABLET -> 250f
                    ResolvedDeviceProfile.TV -> 266f
                }
            )
        }
        val posterSizeDp = when (resolvedDevice) {
            ResolvedDeviceProfile.MOBILE -> 104f to 144f
            ResolvedDeviceProfile.TABLET, ResolvedDeviceProfile.TV -> 118f to 162f
        }
        binding.imgDetailPoster.layoutParams = binding.imgDetailPoster.layoutParams.apply {
            width = ThemeManager.dp(this@MovieDetailActivity, posterSizeDp.first)
            height = ThemeManager.dp(this@MovieDetailActivity, posterSizeDp.second)
        }

        binding.btnCloseDetail.setOnClickListener { finish() }
        ThemeManager.applyEdgeToEdgePadding(binding.detailRoot) { top, bottom, left, right ->
            insetTopPx = top
            insetBottomPx = bottom
            val closeLp = binding.btnCloseDetail.layoutParams as android.widget.FrameLayout.LayoutParams
            closeLp.topMargin = ThemeManager.dp(this, 14f) + top
            closeLp.marginEnd = ThemeManager.dp(this, 14f) + right
            binding.btnCloseDetail.layoutParams = closeLp
            binding.detailContentCol.setPadding(
                left,
                0,
                right,
                ThemeManager.dp(this, 28f) + bottom
            )
        }
        binding.btnDetailFavorite.setOnClickListener {
            val isFav = PrefsStore.toggleFavorite(movie.id, movie)
            if (isFav) PrefsStore.markFavoriteEpisodeSeen(movie.id, movie.latestEp)
            renderUi()
            Toast.makeText(
                this,
                getString(
                    if (isFav) R.string.detail_added_favorite_toast
                    else R.string.detail_removed_favorite_toast
                ),
                Toast.LENGTH_SHORT
            ).show()
        }

        if (!DeviceProfileResolver.shouldUseReducedMotion(this, resolvedDevice, settings.reducedMotion)) {
            ThemeManager.applyRoundedOutline(binding.imgDetailPoster, 16f)
            ThemeManager.applyRoundedOutline(binding.detailInfoGlassPanel, 20f)
            ThemeManager.applyRoundedOutline(binding.detailEpisodesGlassPanel, 20f)
        }
        binding.btnDetailReadMore.setOnClickListener {
            isDescriptionExpanded = !isDescriptionExpanded
            val curSettings = PrefsStore.getSettings()
            val curDev = DeviceProfileResolver.resolve(this, curSettings.deviceMode)
            applyDescriptionState(
                ThemeManager.palette(
                    themeWire = curSettings.theme,
                    glassBlurPx = curSettings.glassBlur,
                    glassOpacityPct = curSettings.glassOpacity,
                    darkModeWire = curSettings.darkMode,
                    isSystemDark = ThemeManager.isSystemDarkMode(this),
                    liteRender = DeviceProfileResolver.shouldUseReducedMotion(this, curDev, curSettings.reducedMotion)
                )
            )
        }
        renderUi()
        if (DeviceProfileResolver.isTvHardware(this) || resolvedDevice == ResolvedDeviceProfile.TV) {
            binding.btnDetailPlay.requestFocus()
        }

        loadFullDetail()
    }

    private fun pickPreferredServerInPool(poolIndices: List<Int>, isDub: Boolean): Int {
        if (poolIndices.isEmpty()) return activeServerIdx
        val poolServers = poolIndices.map { serverGroups[it] }
        val pickedInPool = MovieRepository.selectPreferredServerIdx(
            poolServers,
            if (isDub) "Thuyết Minh" else "Vietsub"
        )
        return poolIndices.getOrElse(pickedInPool) { poolIndices.first() }
    }

    private fun syncAudioAndServerSelection() {
        val visibleIndices = MovieRepository.visibleServerIndices(serverGroups, activeServerIdx)
        val dubIndices = visibleIndices.filter { MovieRepository.isDubbedServerName(serverGroups[it].serverName) }
        val subIndices = visibleIndices.filter { !MovieRepository.isDubbedServerName(serverGroups[it].serverName) }
        if (!hasUserPickedAudioTab) {
            val wantDub = PrefsStore.getSettings().defaultAudio != "Vietsub"
            selectedAudioIsDub = if (wantDub) {
                dubIndices.isNotEmpty() || subIndices.isEmpty()
            } else {
                subIndices.isEmpty() && dubIndices.isNotEmpty()
            }
        }
        val poolIndices = if (selectedAudioIsDub) dubIndices else subIndices
        if (poolIndices.isNotEmpty()) {
            activeServerIdx = pickPreferredServerInPool(poolIndices, selectedAudioIsDub)
        }
        epRangeIdx = epRangeIdx.coerceAtLeast(0)
    }

    override fun onResume() {
        super.onResume()
        renderUi()
    }

    override fun onPause() {
        prewarmJob?.cancel()
        super.onPause()
    }

    private fun loadFullDetail() {
        if (movie.slug.isNullOrBlank() && movie.yanUrl.isNullOrBlank() && movie.customWebUrl.isNullOrBlank()) {
            return
        }
        val targetId = movie.id
        val targetSlug = movie.slug.orEmpty()
        detailLoadJob?.cancel()
        isDetailLoading = true
        binding.txtDetailLoading.text = getString(R.string.detail_loading_episodes)
        binding.txtDetailLoading.visibility = View.VISIBLE
        if (serverGroups.isEmpty()) {
            renderUi()
        }
        if (siblingSeasons.isEmpty() &&
            seasonLoadJob?.isActive != true &&
            movie.sources.any { it.equals(KKPhimSourceProvider.SOURCE_ID, ignoreCase = true) }
        ) {
            seasonLoadJob = lifecycleScope.launch {
                val found = runCatching { KKPhimSourceProvider.findSiblingSeasons(movie) }.getOrDefault(emptyList())
                if (found.size > 1 && movie.id == targetId) {
                    siblingSeasons = found
                    renderUi()
                }
            }
        }
        detailLoadJob = lifecycleScope.launch {
            val detail = runCatching {
                MovieRepository.fetchMovieDetailFast(targetSlug, movie) { fast ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (movie.id == targetId && serverGroups.isEmpty() && fast.serverGroups.isNotEmpty()) {
                            isDetailLoading = false
                            serverGroups = fast.serverGroups
                            syncAudioAndServerSelection()
                            val freshPoster = fast.poster?.takeUnless { MovieRepository.isDeadOrBlankPoster(it) }
                            movie = movie.copy(
                                description = fast.description ?: movie.description,
                                poster = freshPoster ?: movie.poster,
                                thumb = freshPoster ?: movie.thumb,
                                latestEp = fast.latestEp ?: movie.latestEp,
                                totalEp = fast.totalEp ?: movie.totalEp,
                                serverGroups = serverGroups
                            )
                            renderUi()
                        }
                    }
                }
            }.getOrNull()
            if (movie.id != targetId) return@launch
            isDetailLoading = false
            binding.txtDetailLoading.visibility = View.GONE
            if (detail != null) {
                if (detail.serverGroups.isNotEmpty()) {
                    serverGroups = detail.serverGroups
                    syncAudioAndServerSelection()
                }
                val freshPoster = detail.poster?.takeUnless { MovieRepository.isDeadOrBlankPoster(it) }
                movie = movie.copy(
                    description = detail.description ?: movie.description,
                    poster = freshPoster ?: movie.poster,
                    thumb = freshPoster ?: movie.thumb,
                    latestEp = detail.latestEp ?: movie.latestEp,
                    totalEp = detail.totalEp ?: movie.totalEp,
                    serverGroups = if (serverGroups.isNotEmpty()) serverGroups else movie.serverGroups
                )
                if (PrefsStore.getFavorites().contains(movie.id)) {
                    PrefsStore.markFavoriteEpisodeSeen(movie.id, movie.latestEp)
                }
                renderUi()
                prewarmTargetEpisodeStream()
            } else {
                renderUi()
            }
        }
    }

    private fun prewarmTargetEpisodeStream() {
        prewarmJob?.cancel()
        val targetEpNum = PrefsStore.getHistory()[movie.id]?.episode ?: 1
        val resolvedIdx = MovieRepository.resolveServerIdxForEpisode(serverGroups, activeServerIdx, targetEpNum)
        val srv = serverGroups.getOrNull(resolvedIdx) ?: return
        val epIdx = PlayerUtils.findEpisodeIdxByNumber(srv.episodes, targetEpNum)
        val ep = srv.episodes.getOrNull(epIdx) ?: return
        val snifferCtx = if (DeviceProfileResolver.isUltraLowRamDevice(this)) null else applicationContext
        prewarmJob = lifecycleScope.launch {
            runCatching {
                val streamRes = when {
                    ep.linkM3u8.contains(".m3u8", ignoreCase = true) ->
                        com.hoathinh3d.donghua.data.model.StreamResult(linkM3u8 = ep.linkM3u8)
                    ep.wpServerType == Phim500SourceProvider.SERVER_TYPE_500PHIM -> {
                        val playUrl = ep.wpPageUrl.orEmpty().ifBlank { ep.linkEmbed }
                        Phim500SourceProvider.resolveStreamResult(playUrl)
                    }
                    ep.wpServerType == NguonCSourceProvider.SERVER_TYPE_NGUONC -> {
                        val playUrl = ep.wpPageUrl.orEmpty().ifBlank { ep.linkEmbed }
                        NguonCSourceProvider.resolveStreamResult(playUrl)
                    }
                    ep.wpServerType == KKPhimSourceProvider.SERVER_TYPE_KKPHIM -> {
                        val playUrl = ep.wpPageUrl.orEmpty().ifBlank { ep.linkEmbed }
                        KKPhimSourceProvider.resolveStreamResult(playUrl)
                    }
                    ep.wpServerType?.startsWith("now:") == true && !ep.wpPageUrl.isNullOrBlank() -> {
                        YanHh3dNowScraper.resolveStream(
                            watchPageUrl = ep.wpPageUrl,
                            serverKey = ep.wpServerType,
                            refererBase = ep.wpBaseUrl ?: YanHh3dNowScraper.YAN_NOW_BASE,
                            context = snifferCtx
                        )
                    }
                    !ep.wpServerType.isNullOrBlank() && ep.wpPostId != null -> {
                        YanHh3dScraper.resolveStream(
                            baseUrl = ep.wpBaseUrl ?: YanHh3dScraper.YAN_BASE,
                            postId = ep.wpPostId,
                            epSlug = ep.wpEpSlug ?: ep.yanEpSlug ?: ep.slug,
                            serverType = ep.wpServerType,
                            sv = ep.wpServerSv ?: "1",
                            refererUrl = ep.wpPageUrl,
                            context = snifferCtx
                        )
                    }
                    else -> null
                }
                val m3u8 = streamRes?.linkM3u8.orEmpty()
                if (m3u8.isNotBlank()) {
                    if (streamRes?.headers?.isNotEmpty() == true) {
                        HlsCacheProvider.registerStreamHeaders(m3u8, streamRes.headers)
                    }
                    HlsCacheProvider.prefetchHlsStart(this@MovieDetailActivity, m3u8)
                }
            }
        }
    }

    private fun renderUi() {
        if (pendingFocusTag == null) {
            pendingFocusTag = currentFocus?.tag as? String
        }
        val settings = PrefsStore.getSettings()
        val resolvedDev = DeviceProfileResolver.resolve(this, settings.deviceMode)
        val useLite = DeviceProfileResolver.shouldUseReducedMotion(this, resolvedDev, settings.reducedMotion)
        val p = ThemeManager.palette(
            themeWire = settings.theme,
            glassBlurPx = settings.glassBlur,
            glassOpacityPct = settings.glassOpacity,
            darkModeWire = settings.darkMode,
            isSystemDark = ThemeManager.isSystemDarkMode(this),
            liteRender = useLite
        )
        ThemeManager.applySystemBars(window, p)
        binding.detailRoot.background = ThemeManager.rootBackground(p)

        val isLite = useLite || DeviceProfileResolver.isLowRamDevice(this)
        val isUltraLow = DeviceProfileResolver.isUltraLowRamDevice(this)
        val decodeFmt = if (isLite) com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565 else com.bumptech.glide.load.DecodeFormat.PREFER_ARGB_8888
        val safeBackdropUrl = (movie.thumb ?: movie.poster).takeUnless { MovieRepository.isDeadOrBlankPoster(it) }.orEmpty()
        val safePosterUrl = movie.poster.takeUnless { MovieRepository.isDeadOrBlankPoster(it) }.orEmpty()
        if (safeBackdropUrl.isBlank()) {
            lastLoadedBackdropUrl = ""
            Glide.with(this).clear(binding.imgDetailBackdrop)
            binding.imgDetailBackdrop.setImageResource(com.hoathinh3d.donghua.R.drawable.bg_poster_placeholder)
        } else if (safeBackdropUrl != lastLoadedBackdropUrl) {
            lastLoadedBackdropUrl = safeBackdropUrl
            Glide.with(this)
                .load(safeBackdropUrl)
                .placeholder(com.hoathinh3d.donghua.R.drawable.bg_poster_placeholder)
                .override(if (isUltraLow) 640 else 960, if (isUltraLow) 360 else 540)
                .format(decodeFmt)
                .error(com.hoathinh3d.donghua.R.drawable.bg_poster_placeholder)
                .into(binding.imgDetailBackdrop)
        }
        if (safePosterUrl.isBlank()) {
            lastLoadedPosterUrl = ""
            Glide.with(this).clear(binding.imgDetailPoster)
            binding.imgDetailPoster.setImageResource(com.hoathinh3d.donghua.R.drawable.bg_poster_placeholder)
        } else if (safePosterUrl != lastLoadedPosterUrl) {
            lastLoadedPosterUrl = safePosterUrl
            Glide.with(this)
                .load(safePosterUrl)
                .placeholder(com.hoathinh3d.donghua.R.drawable.bg_poster_placeholder)
                .override(if (isUltraLow) 260 else 360, if (isUltraLow) 368 else 520)
                .format(decodeFmt)
                .error(com.hoathinh3d.donghua.R.drawable.bg_poster_placeholder)
                .into(binding.imgDetailPoster)
        }

        binding.txtDetailQuality.text = movie.quality
        binding.txtDetailEpBadge.text = if (movie.totalEp > 0) {
            "Tập ${movie.latestEp}/${movie.totalEp}"
        } else {
            "Tập ${movie.latestEp}"
        }
        binding.txtDetailRating.text = "★ ${movie.rating}"
        binding.txtDetailTitle.text = movie.title
        binding.txtDetailOrig.text = movie.originalTitle

        val prog = PrefsStore.getHistory()[movie.id]
        binding.btnCloseDetail.backgroundTintList = null
        val frostedDark = p.copy(isDark = true, glassSurface = Color.argb(140, 12, 18, 30))
        binding.btnCloseDetail.background = ThemeManager.liquidGlassSheetDrawable(this, frostedDark, 19f)
        binding.btnDetailPlay.background = ThemeManager.accentGradientDrawable(this, p, 16f)
        binding.txtDetailPlayLabel.text = if (prog != null) {
            val tsLabel = PlayerUtils.formatPlayerTime(prog.currentTime.toLong())
            "Tiếp tục Tập ${prog.episode} • $tsLabel (${prog.progressPct}%)"
        } else {
            "Xem Ngay Tập 1"
        }
        binding.btnDetailPlay.setOnClickListener {
            openPlayer(prog?.episode ?: 1, activeServerIdx, prog?.currentTime ?: -1.0)
        }

        val isFav = PrefsStore.getFavorites().contains(movie.id)
        binding.btnDetailFavorite.text = getString(if (isFav) R.string.detail_fav_added else R.string.detail_fav_add)
        binding.btnDetailFavorite.background = ThemeManager.pillDrawable(this, p, active = false, 14f)
        binding.btnDetailFavorite.setTextColor(if (isFav) Color.parseColor("#F43F5E") else p.textMain)

        val offlineMap = PrefsStore.getOfflineEpisodes()
        binding.detailInfoGlassPanel.background = ThemeManager.glassPanelDrawable(this, p, 20f, isCard = true)
        binding.detailEpisodesGlassPanel.background = ThemeManager.glassPanelDrawable(this, p, 20f, isCard = true)
        if (isDetailLoading && serverGroups.isEmpty()) {
            binding.episodeGridContainer.visibility = View.GONE
            renderDetailSkeleton(p, isLite)
        } else {
            hideDetailSkeleton()
            binding.episodeGridContainer.visibility = View.VISIBLE
        }
        binding.txtDetailMetaInfo.text = "📅 ${movie.scheduleDay} • ${movie.scheduleTime} • ${movie.studio}"
        binding.txtDetailMetaInfo.setTextColor(p.textMuted)
        binding.txtDetailGenres.text = movie.genres.joinToString("  •  ")
        binding.txtDetailGenres.setTextColor(p.accentFrom)
        binding.txtDetailDescription.text = movie.description?.takeIf { it.isNotBlank() }
            ?: "${movie.title} (${movie.originalTitle}) — Bộ hoạt hình 3D đặc sắc do ${movie.studio} sản xuất, hỗ trợ chất lượng ${movie.quality} cùng đa máy chủ Thuyết Minh và Vietsub."
        binding.txtDetailDescription.setTextColor(p.textMuted)
        applyDescriptionState(p)

        val visibleServerIndices = MovieRepository.visibleServerIndices(serverGroups, activeServerIdx)
        val dubIndices = visibleServerIndices.filter { MovieRepository.isDubbedServerName(serverGroups[it].serverName) }
        val subIndices = visibleServerIndices.filter { !MovieRepository.isDubbedServerName(serverGroups[it].serverName) }
        if (!hasUserPickedAudioTab && selectedAudioIsDub && dubIndices.isEmpty() && subIndices.isNotEmpty()) {
            selectedAudioIsDub = false
        }
        val activeGroupIndices = if (selectedAudioIsDub) dubIndices else subIndices
        if (activeGroupIndices.isNotEmpty() && activeServerIdx !in activeGroupIndices) {
            activeServerIdx = pickPreferredServerInPool(activeGroupIndices, selectedAudioIsDub)
        }
        val currentSrv = if (activeGroupIndices.isNotEmpty()) serverGroups.getOrNull(activeServerIdx) else null

        val eps = currentSrv?.episodes.orEmpty()
        val noDirectStreamOnLoadedMovie = !isDetailLoading && serverGroups.isNotEmpty() && visibleServerIndices.isEmpty()
        val totalEpCount = when {
            eps.isNotEmpty() -> eps.size
            noDirectStreamOnLoadedMovie -> 0
            activeGroupIndices.isEmpty() && visibleServerIndices.isNotEmpty() -> 0
            else -> maxOf(movie.latestEp, 1)
        }
        binding.txtServerHeading.text = "Chọn Máy Chủ & Danh Sách Tập ($totalEpCount tập)"
        binding.txtServerHeading.setTextColor(p.textMain)
        binding.txtDetailLoading.setTextColor(p.accentFrom)

        val watchedEps = PrefsStore.getWatchedEpisodes(movie.id)
        val serverEpNums = if (eps.isNotEmpty()) {
            eps.mapIndexed { idx, ep -> PlayerUtils.extractEpisodeNumber(ep, idx) }.distinct()
        } else {
            (1..totalEpCount.coerceAtLeast(1)).toList()
        }
        val nextUnwatchedEp = if (watchedEps.isNotEmpty() && serverEpNums.isNotEmpty()) {
            PlayerUtils.nextUnwatchedEpisodeNumber(eps, watchedEps, totalEpCount)
        } else {
            null
        }
        if (nextUnwatchedEp != null && nextUnwatchedEp != (prog?.episode ?: 1) && activeGroupIndices.isNotEmpty()) {
            binding.btnDetailNextUnwatched.visibility = View.VISIBLE
            binding.btnDetailNextUnwatched.text = "⏭ Tập $nextUnwatchedEp (Chưa xem)"
            binding.btnDetailNextUnwatched.background = ThemeManager.pillDrawable(this, p, active = false, 14f)
            binding.btnDetailNextUnwatched.setTextColor(p.accentFrom)
            binding.btnDetailNextUnwatched.setOnClickListener {
                openPlayer(nextUnwatchedEp, activeServerIdx)
            }
        } else {
            binding.btnDetailNextUnwatched.visibility = View.GONE
        }

        val allMarkedWatched = serverEpNums.isNotEmpty() && serverEpNums.all { watchedEps.contains(it) }
        binding.btnToggleMarkAllWatched.tag = "detail_mark_all"
        binding.btnToggleMarkAllWatched.visibility = if (serverEpNums.isNotEmpty()) View.VISIBLE else View.GONE
        binding.btnToggleMarkAllWatched.text = if (allMarkedWatched) "↺ Bỏ đánh dấu" else "✓ Đã xem hết"
        binding.btnToggleMarkAllWatched.background = ThemeManager.pillDrawable(this, p, active = false, 10f)
        binding.btnToggleMarkAllWatched.setTextColor(if (allMarkedWatched) p.textMuted else p.accentFrom)
        binding.btnToggleMarkAllWatched.setOnClickListener {
            pendingFocusTag = "detail_mark_all"
            if (allMarkedWatched) {
                PrefsStore.clearWatchedEpisodes(movie.id)
                Toast.makeText(this, "Đã bỏ đánh dấu tất cả tập của bộ này", Toast.LENGTH_SHORT).show()
            } else {
                PrefsStore.markEpisodesWatched(movie.id, serverEpNums)
                Toast.makeText(this, "Đã đánh dấu đã xem ${serverEpNums.size} tập ✓", Toast.LENGTH_SHORT).show()
            }
            renderUi()
        }

        // Bộ chọn Phần (khi series KKPhim có nhiều phần)
        binding.seasonChipsContainer.removeAllViews()
        if (siblingSeasons.size > 1) {
            binding.seasonSelectorRow.visibility = View.VISIBLE
            binding.txtSeasonsLabel.setTextColor(p.textMuted)
            siblingSeasons.forEachIndexed { idx, seasonMovie ->
                val seasonNum = MovieRepository.extractSeasonNumber(seasonMovie.title, seasonMovie.slug) ?: (idx + 1)
                val active = (seasonMovie.slug != null && seasonMovie.slug == movie.slug) || seasonMovie.id == movie.id
                val seasonTag = "detail_season_$seasonNum"
                val btn = Button(this).apply {
                    tag = seasonTag
                    text = getString(R.string.detail_season_chip, seasonNum)
                    isAllCaps = false
                    textSize = 11f
                    typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                    minHeight = 0
                    minimumHeight = ThemeManager.dp(context, 32f)
                    setPadding(
                        ThemeManager.dp(context, 12f),
                        ThemeManager.dp(context, 4f),
                        ThemeManager.dp(context, 12f),
                        ThemeManager.dp(context, 4f)
                    )
                    background = if (active) {
                        ThemeManager.accentGradientDrawable(context, p, 12f)
                    } else {
                        ThemeManager.pillDrawable(context, p, active = false, radiusDp = 12f)
                    }
                    setTextColor(if (active) Color.WHITE else p.textMain)
                    isFocusable = true
                    setOnClickListener {
                        if (!active) {
                            pendingFocusTag = seasonTag
                            movie = seasonMovie
                            serverGroups = emptyList()
                            hasUserPickedAudioTab = false
                            epRangeIdx = 0
                            loadFullDetail()
                        }
                    }
                }
                binding.seasonChipsContainer.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = ThemeManager.dp(this@MovieDetailActivity, 6f) }
                )
            }
        } else {
            binding.seasonSelectorRow.visibility = View.GONE
        }

        // 2 Nguồn chính: Thuyết Minh (mặc định) & Vietsub
        binding.audioGroupContainer.removeAllViews()
        val audioTabs = listOf(
            Triple(true, "Thuyết Minh (${dubIndices.size})", "detail_audio_dub"),
            Triple(false, "Vietsub (${subIndices.size})", "detail_audio_sub")
        )
        for ((idx, tab) in audioTabs.withIndex()) {
            val (isDubTab, label, tagStr) = tab
            val active = selectedAudioIsDub == isDubTab
            val tabBtn = Button(this).apply {
                tag = tagStr
                text = label
                isAllCaps = false
                textSize = 12f
                typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                minHeight = 0
                minimumHeight = ThemeManager.dp(context, 38f)
                background = if (active) {
                    ThemeManager.accentGradientDrawable(context, p, 14f)
                } else {
                    ThemeManager.pillDrawable(context, p, active = false, radiusDp = 14f)
                }
                setTextColor(if (active) Color.WHITE else p.textMain)
                isFocusable = true
                setOnClickListener {
                    pendingFocusTag = tagStr
                    hasUserPickedAudioTab = true
                    selectedAudioIsDub = isDubTab
                    val targetPool = if (isDubTab) dubIndices else subIndices
                    if (targetPool.isNotEmpty()) {
                        activeServerIdx = pickPreferredServerInPool(targetPool, isDubTab)
                    }
                    epRangeIdx = 0
                    renderUi()
                }
            }
            binding.audioGroupContainer.addView(
                tabBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = ThemeManager.dp(this@MovieDetailActivity, 8f)
                }
            )
        }

        // Thông báo trạng thái khi 1 trong 2 nguồn chưa có bản dịch/thuyết minh
        when {
            noDirectStreamOnLoadedMovie -> {
                binding.txtAudioServerNotice.text =
                    "Phim này trên nguồn hiện tại chỉ có liên kết nhúng mã hóa, chưa có luồng phát trực tiếp (.m3u8/.mp4)."
                binding.txtAudioServerNotice.setTextColor(p.textMuted)
                binding.txtAudioServerNotice.visibility = View.VISIBLE
            }
            activeGroupIndices.isEmpty() && visibleServerIndices.isNotEmpty() -> {
                val missingName = if (selectedAudioIsDub) "Thuyết Minh" else "Vietsub"
                val availName = if (selectedAudioIsDub) "Vietsub" else "Thuyết Minh"
                binding.txtAudioServerNotice.text =
                    "Phim hiện chưa có máy chủ $missingName — hãy chuyển sang nguồn $availName bên cạnh."
                binding.txtAudioServerNotice.setTextColor(p.textMuted)
                binding.txtAudioServerNotice.visibility = View.VISIBLE
            }
            !hasUserPickedAudioTab && !selectedAudioIsDub && dubIndices.isEmpty() && subIndices.isNotEmpty() -> {
                binding.txtAudioServerNotice.text =
                    "Chưa có bản Thuyết Minh cho phim này • Đang tự động chọn nguồn Vietsub."
                binding.txtAudioServerNotice.setTextColor(p.textMuted)
                binding.txtAudioServerNotice.visibility = View.VISIBLE
            }
            else -> binding.txtAudioServerNotice.visibility = View.GONE
        }

        // Hiển thị số tập mới nhất trước theo thứ tự giảm dần (Tập N -> Tập 1)
        val displayIndices = if (totalEpCount > 0) {
            PlayerUtils.descendingEpisodeDisplayIndices(eps, totalEpCount)
        } else {
            emptyList()
        }
        val ranges = PlayerUtils.buildDescendingEpisodeRanges(displayIndices, eps, PlayerUtils.EP_PAGE_SIZE)
        if (epRangeIdx !in ranges.indices) epRangeIdx = 0

        binding.epRangeContainer.removeAllViews()
        if (ranges.size > 1) {
            binding.epRangeScroll.visibility = View.VISIBLE
            ranges.forEachIndexed { idx, slice ->
                val active = idx == epRangeIdx
                val rngTag = "detail_rng_$idx"
                val btn = Button(this).apply {
                    tag = rngTag
                    text = slice.label
                    isAllCaps = false
                    textSize = 11f
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(
                        ThemeManager.dp(context, 10f),
                        ThemeManager.dp(context, 5f),
                        ThemeManager.dp(context, 10f),
                        ThemeManager.dp(context, 5f)
                    )
                    background = ThemeManager.pillDrawable(context, p, active = active, radiusDp = 10f)
                    setTextColor(if (active) Color.WHITE else p.textMain)
                    isFocusable = true
                    setOnClickListener {
                        pendingFocusTag = rngTag
                        epRangeIdx = idx
                        renderUi()
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = ThemeManager.dp(this@MovieDetailActivity, 6f) }
                binding.epRangeContainer.addView(btn, lp)
            }
        } else {
            binding.epRangeScroll.visibility = View.GONE
        }

        // Episode grid (mới nhất trước; đánh dấu tập đang xem, đã lưu offline & đã xem qua)
        val slice = ranges.getOrNull(epRangeIdx)
        val rStart = slice?.startPos ?: 0
        val rEnd = slice?.endExclusive ?: displayIndices.size
        binding.episodeGridContainer.removeAllViews()
        for (pos in rStart until rEnd) {
            val idx = displayIndices[pos]
            val ep = eps.getOrNull(idx)
            val epNum = PlayerUtils.extractEpisodeNumber(ep, idx)
            val isWatching = prog?.episode == epNum
            val isWatched = watchedEps.contains(epNum)
            val isOffline = offlineMap.containsKey(HlsOfflineManager.buildEpisodeKey(movie.id, epNum))
            val baseLabel = when {
                ep == null || ep.name.isBlank() -> "Tập $epNum"
                ep.name.trim().all { it.isDigit() } -> "Tập ${ep.name.trim()}"
                else -> ep.name
            }
            val label = if (isWatched && !isWatching) "$baseLabel ✓" else baseLabel
            val btn = Button(this).apply {
                tag = "detail_ep_$epNum"
                text = label
                isAllCaps = false
                textSize = 11f
                isSingleLine = true
                minHeight = 0
                minimumHeight = ThemeManager.dp(context, 38f)
                background = when {
                    isWatching -> ThemeManager.accentGradientDrawable(context, p, 12f)
                    isOffline -> focusableEpisodeDrawable(
                        radiusPx = ThemeManager.dp(context, 12f).toFloat(),
                        fillColor = Color.argb(40, 16, 185, 129),
                        normalStrokeColor = Color.parseColor("#10B981"),
                        normalStrokeWidth = 2,
                        focusStrokeColor = p.accentFrom
                    )
                    isWatched -> focusableEpisodeDrawable(
                        radiusPx = ThemeManager.dp(context, 12f).toFloat(),
                        fillColor = if (p.isDark) Color.argb(38, 148, 163, 184) else Color.argb(36, 100, 116, 139),
                        normalStrokeColor = p.glassSubtleBorder,
                        normalStrokeWidth = 1,
                        focusStrokeColor = p.accentFrom
                    )
                    else -> ThemeManager.glassPanelDrawable(context, p, 12f, isCard = true)
                }
                setTextColor(
                    when {
                        isWatching -> Color.WHITE
                        isOffline -> Color.parseColor("#10B981")
                        isWatched -> p.textMuted
                        else -> p.textMain
                    }
                )
                isFocusable = true
                setOnClickListener { openPlayer(epNum, activeServerIdx) }
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = LinearLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                val m = ThemeManager.dp(this@MovieDetailActivity, 4f)
                setMargins(m, m, m, m)
            }
            binding.episodeGridContainer.addView(btn, lp)
        }

        val restoreTag = pendingFocusTag
        if (restoreTag != null) {
            pendingFocusTag = null
            binding.detailRoot.post {
                binding.detailRoot.findViewWithTag<View>(restoreTag)?.requestFocus()
            }
        }
    }

    private fun applyDescriptionState(p: com.hoathinh3d.donghua.core.ThemePalette) {
        binding.txtDetailDescription.maxLines = if (isDescriptionExpanded) Int.MAX_VALUE else 3
        binding.btnDetailReadMore.background = ThemeManager.navTabDrawable(this, p, active = false, radiusDp = 10f)
        binding.btnDetailReadMore.setTextColor(p.accentFrom)
        binding.btnDetailReadMore.text = if (isDescriptionExpanded) "Thu gọn -" else "Xem thêm +"
        binding.txtDetailDescription.post {
            val layout = binding.txtDetailDescription.layout
            val truncated = layout != null && layout.lineCount > 0 &&
                (layout.lineCount > 3 || layout.getEllipsisCount(layout.lineCount - 1) > 0)
            binding.btnDetailReadMore.visibility =
                if (isDescriptionExpanded || truncated) View.VISIBLE else View.GONE
        }
    }

    private fun renderDetailSkeleton(p: com.hoathinh3d.donghua.core.ThemePalette, isLite: Boolean) {
        val container = binding.detailSkeletonContainer
        val cols = binding.episodeGridContainer.columnCount.coerceIn(4, 8)
        val rows = 2
        val key = "${p.preset.wireValue}|${p.isDark}|$cols|$isLite"
        container.visibility = View.VISIBLE
        if (lastDetailSkeletonKey != key || container.childCount == 0) {
            lastDetailSkeletonKey = key
            container.removeAllViews()
            val gap = ThemeManager.dp(this, 8f)
            val pillH = ThemeManager.dp(this, 38f)
            val fillColor = if (p.isDark) Color.argb(46, 255, 255, 255) else Color.argb(36, 15, 23, 42)
            for (r in 0 until rows) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { if (r < rows - 1) bottomMargin = gap }
                }
                for (c in 0 until cols) {
                    row.addView(View(this).apply {
                        background = GradientDrawable().apply {
                            cornerRadius = ThemeManager.dp(this@MovieDetailActivity, 12f).toFloat()
                            setColor(fillColor)
                        }
                        layoutParams = LinearLayout.LayoutParams(0, pillH, 1f).apply {
                            if (c < cols - 1) marginEnd = gap
                        }
                    })
                }
                container.addView(row)
            }
        }
        if (isLite) {
            detailSkeletonAnimator?.cancel()
            detailSkeletonAnimator = null
            container.alpha = 1f
        } else if (detailSkeletonAnimator?.isRunning != true) {
            detailSkeletonAnimator?.cancel()
            detailSkeletonAnimator = ObjectAnimator.ofFloat(container, View.ALPHA, 0.9f, 0.42f).apply {
                duration = 750L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        }
    }

    private fun hideDetailSkeleton() {
        detailSkeletonAnimator?.cancel()
        detailSkeletonAnimator = null
        if (binding.detailSkeletonContainer.visibility != View.GONE) {
            binding.detailSkeletonContainer.visibility = View.GONE
            binding.detailSkeletonContainer.alpha = 1f
        }
    }

    private fun openPlayer(episode: Int, serverIdx: Int, resumeTimeSec: Double = -1.0) {
        if (!isDetailLoading && serverGroups.isNotEmpty() && MovieRepository.visibleServerIndices(serverGroups, serverIdx).isEmpty()) {
            Toast.makeText(
                this,
                "Phim này chưa có luồng phát trực tiếp (.m3u8/.mp4) trên nguồn hiện tại",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val resolvedServerIdx = MovieRepository.resolveServerIdxForEpisode(
            serverGroups = serverGroups,
            preferredServerIdx = serverIdx,
            targetEpNum = episode
        )
        val enriched = movie.copy(
            serverGroups = if (serverGroups.isNotEmpty()) serverGroups else movie.serverGroups
        )
        startActivity(PlayerActivity.createIntent(this, enriched, episode, resolvedServerIdx, resumeTimeSec))
    }

    override fun onDestroy() {
        detailLoadJob?.cancel()
        seasonLoadJob?.cancel()
        prewarmJob?.cancel()
        detailSkeletonAnimator?.cancel()
        detailSkeletonAnimator = null
        super.onDestroy()
    }

    private fun focusableEpisodeDrawable(
        radiusPx: Float,
        fillColor: Int,
        normalStrokeColor: Int,
        normalStrokeWidth: Int,
        focusStrokeColor: Int
    ): StateListDrawable {
        val normal = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(fillColor)
            setStroke(normalStrokeWidth, normalStrokeColor)
        }
        val focused = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(fillColor)
            setStroke(ThemeManager.dp(this@MovieDetailActivity, 2.5f).coerceAtLeast(3), focusStrokeColor)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }
}
