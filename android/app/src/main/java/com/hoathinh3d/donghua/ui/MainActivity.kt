package com.hoathinh3d.donghua.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hoathinh3d.donghua.BuildConfig
import com.hoathinh3d.donghua.R
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.LanSyncManager
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.core.ThemeManager
import com.hoathinh3d.donghua.core.ThemePalette
import com.hoathinh3d.donghua.data.model.AppSettings
import com.hoathinh3d.donghua.data.model.CatalogAudioFilter
import com.hoathinh3d.donghua.data.model.CatalogSortMode
import com.hoathinh3d.donghua.data.model.CatalogStatusFilter
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.OfflineEpisodeRecord
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.model.SettingsSubtab
import com.hoathinh3d.donghua.data.model.UserProfile
import com.hoathinh3d.donghua.data.model.WatchProgress
import com.hoathinh3d.donghua.data.offline.HlsOfflineManager
import com.hoathinh3d.donghua.data.source.MovieRepository
import com.hoathinh3d.donghua.databinding.ActivityMainBinding
import com.hoathinh3d.donghua.databinding.LayoutMainGenrePickerBinding
import com.hoathinh3d.donghua.databinding.LayoutMainSearchOverlayBinding
import com.hoathinh3d.donghua.databinding.LayoutMainSourcePickerBinding
import com.hoathinh3d.donghua.player.PlayerActivity
import com.hoathinh3d.donghua.ui.detail.MovieDetailActivity
import com.hoathinh3d.donghua.ui.favorites.FavoritesFragment
import com.hoathinh3d.donghua.ui.history.HistoryFragment
import com.hoathinh3d.donghua.ui.home.HomeFragment
import com.hoathinh3d.donghua.ui.schedule.ScheduleFragment
import com.hoathinh3d.donghua.ui.settings.SettingsFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MainTab { HOME, SCHEDULE, HISTORY, FAVORITES, SETTINGS }

interface AppHost {
    fun getState(): MainState
    fun getPalette(): ThemePalette
    fun getChromeInsets(): Pair<Int, Int>
    fun onMainContentScroll(dy: Int, scrollY: Int)
    fun selectGenre(genreId: String)
    fun openGenrePickerOverlay()
    fun syncWebGenresNow()
    fun setCatalogStatusFilter(filter: CatalogStatusFilter)
    fun setCatalogAudioFilter(filter: CatalogAudioFilter)
    fun setCatalogSortMode(mode: CatalogSortMode)
    fun resetHomeLatestFilter()
    fun resetCatalogFilters()
    fun setSearchSourceFilter(sourceName: String?)
    fun loadMoreCatalog()
    fun openSourcePicker(triggerView: View? = null)
    fun selectSource(sourceId: String)
    fun openMovieDetail(movie: DonghuaMovie)
    fun quickPlayMovie(movie: DonghuaMovie, episode: Int = 1, serverIdx: Int = -1, resumeTimeSec: Double = -1.0)
    fun resolveMovieForProgress(progress: WatchProgress): DonghuaMovie
    fun toggleFavorite(movieId: String)
    fun checkFavoritesNewEpisodes()
    fun playOfflineRecord(record: OfflineEpisodeRecord)
    fun removeOfflineRecord(key: String)
    fun removeHistoryItem(donghuaId: String)
    fun removeHistoryItems(donghuaIds: Collection<String>, toastMessage: String = "Đã xóa phim khỏi lịch sử xem")
    fun clearHistory()
    fun clearSearch()
    fun updateSettings(transform: (AppSettings) -> AppSettings)
    fun refreshSources()
    fun refreshCustomMovies()
    fun reloadAllPersistedState()
    fun reloadActiveSourceFeed()
    fun updateUser(user: UserProfile?)
    fun openGoogleLoginDialog()
    fun checkAppUpdate(manual: Boolean = false)
    fun syncRemoteDomainsManual()
    fun navigateTab(tab: MainTab)
    fun setSettingsSubtab(subtab: SettingsSubtab)
    fun closeSettingsDetail()
    fun openSamplePlayer()
    fun showToast(msg: String)
}

class MainActivity : AppCompatActivity(), AppHost {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    @get:JvmName("currentUiState")
    private val state: MainState get() = viewModel.currentState
    private var searchOverlayBinding: LayoutMainSearchOverlayBinding? = null
    private var sourcePickerBinding: LayoutMainSourcePickerBinding? = null
    private var genrePickerBinding: LayoutMainGenrePickerBinding? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var toastHideRunnable: Runnable? = null
    private var tvRailFocusRunnable: Runnable? = null
    private var insetTopPx = 0
    private var insetBottomPx = 0
    private var insetLeftPx = 0
    private var insetRightPx = 0
    private var chromeTopPx = 0
    private var chromeBottomPx = 0
    private var isChromeCollapsed = false
    private var isSearchOverlayOpen = false
    private var isSourcePickerOpen = false
    private var isGenrePickerOpen = false
    private var lastSourceTriggerView: View? = null
    private var pendingInstallManifest: com.hoathinh3d.donghua.core.UpdateManifest? = null

    private val voiceSearchLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val spoken = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        if (spoken.isEmpty()) {
            showToast("Không nhận diện được giọng nói, hãy thử lại")
            return@registerForActivityResult
        }
        val sb = ensureSearchOverlayBinding()
        sb.editSearch.setText(spoken)
        sb.editSearch.setSelection(spoken.length)
        viewModel.submitSearchNow(spoken)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val firstLaunch = viewModel.initIfNeeded { mode -> DeviceProfileResolver.resolve(this, mode) }
        val savedSettings = state.settings
        val initialSource = state.activeSourceId

        setupHeaderAndNav()
        ThemeManager.applyRoundedOutline(binding.imgHeaderAvatar, 10f)
        if (!DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, savedSettings.reducedMotion)) {
            ThemeManager.applyRoundedOutline(binding.headerContainer, 24f)
            ThemeManager.applyRoundedOutline(binding.headerSourcePill, 18f)
            ThemeManager.applyRoundedOutline(binding.bottomNavContainer, 30f)
            ThemeManager.applyRoundedOutline(binding.tvNavRail, 24f)
            ThemeManager.applyRoundedOutline(binding.btnCollapsedSearch, 24f)
            ThemeManager.applyRoundedOutline(binding.btnCollapsedSource, 24f)
        }

        val updateChromeMeasure = {
            val isTv = state.resolvedDevice == ResolvedDeviceProfile.TV
            if (!isChromeCollapsed &&
                binding.headerContainer.visibility == View.VISIBLE &&
                (isTv || binding.bottomNavContainer.visibility == View.VISIBLE)
            ) {
                val headerBottom = if (binding.headerContainer.bottom > 0) {
                    binding.headerContainer.bottom + ThemeManager.dp(this, if (isTv) 8f else 10f)
                } else {
                    insetTopPx + ThemeManager.dp(this, if (isTv) 74f else 72f)
                }
                if (isTv) {
                    val contentLp = binding.contentContainer.layoutParams as FrameLayout.LayoutParams
                    if (contentLp.topMargin != headerBottom) {
                        contentLp.topMargin = headerBottom
                        binding.contentContainer.layoutParams = contentLp
                    }
                }
                val topMeasured = if (isTv) 0 else headerBottom
                val botMeasured = if (isTv) {
                    insetBottomPx + ThemeManager.dp(this, 20f)
                } else if (binding.bottomNavContainer.height > 0 && binding.rootContainer.height > 0) {
                    (binding.rootContainer.height - binding.bottomNavContainer.top) + ThemeManager.dp(this, 10f)
                } else {
                    insetBottomPx + ThemeManager.dp(this, 92f)
                }
                if (topMeasured != chromeTopPx || botMeasured != chromeBottomPx) {
                    chromeTopPx = topMeasured
                    chromeBottomPx = botMeasured
                    val toastLp = binding.toastBanner.layoutParams as FrameLayout.LayoutParams
                    toastLp.topMargin = (if (isTv) headerBottom else chromeTopPx) + ThemeManager.dp(this, 4f)
                    binding.toastBanner.layoutParams = toastLp
                    val current = supportFragmentManager.findFragmentById(R.id.contentContainer)
                    (current as? ChromeInsetsListener)?.onChromeInsetsChanged(chromeTopPx, chromeBottomPx)
                }
            }
        }
        binding.headerContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateChromeMeasure() }
        binding.bottomNavContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateChromeMeasure() }

        ThemeManager.applyEdgeToEdgePadding(binding.rootContainer) { top, bottom, left, right ->
            insetTopPx = top
            insetBottomPx = bottom
            insetLeftPx = left
            insetRightPx = right
            applySystemBarOffsets()
            binding.rootContainer.post { updateChromeMeasure() }
        }
        applyThemeAndDeviceLayout()
        if (supportFragmentManager.findFragmentById(R.id.contentContainer) == null) {
            showTabFragment(state.activeTab)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var prevState: MainState? = null
                viewModel.stateFlow.collect { next ->
                    if (prevState != next) {
                        val old = prevState
                        prevState = next
                        if (old != null) {
                            if (old.activeSourceId != next.activeSourceId || old.sources != next.sources) {
                                setupSourceSpinner()
                            }
                            if (old.activeTab != next.activeTab) {
                                updateBottomNavUi()
                            }
                            if (isGenrePickerOpen && old.genres != next.genres) {
                                renderGenrePickerContent()
                            }
                            notifyActiveFragment()
                        }
                    }
                }
            }
        }
        if (state.resolvedDevice == ResolvedDeviceProfile.TV) {
            binding.tvRailHome.post {
                if (!isSourcePickerOpen && !isGenrePickerOpen && !isSearchOverlayOpen) {
                    binding.tvRailHome.requestFocus()
                }
            }
        }
        if (firstLaunch) {
            viewModel.loadLiveDonghuaFeed(initialSource, silentOnSuccess = true) { msg -> showToast(msg) }
        }
        startRealtimeTrendingSync()
        lifecycleScope.launch(Dispatchers.IO) {
            com.hoathinh3d.donghua.core.AppUpdateChecker.cleanupOldUpdates(this@MainActivity)
        }
        if (savedSettings.autoUpdateApp) {
            lifecycleScope.launch {
                delay(4500L)
                if (!isFinishing && !isDestroyed) {
                    checkAppUpdate(manual = false)
                }
            }
        } else {
            lifecycleScope.launch {
                delay(1800L)
                if (!isFinishing && !isDestroyed) {
                    syncRemoteDomainsQuietly()
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isGenrePickerOpen -> closeGenrePickerOverlay()
                    isSourcePickerOpen -> closeSourcePickerOverlay()
                    isSearchOverlayOpen -> closeSearchOverlay()
                    state.searchQuery.trim().isNotEmpty() -> clearSearch()
                    state.activeTab == MainTab.SETTINGS &&
                        state.resolvedDevice == ResolvedDeviceProfile.MOBILE &&
                        state.isSettingsDetailOpen -> closeSettingsDetail()
                    state.activeTab != MainTab.HOME -> navigateTab(MainTab.HOME)
                    else -> {
                        if (state.resolvedDevice == ResolvedDeviceProfile.TV) {
                            showExitConfirmDialog()
                        } else {
                            finish()
                        }
                    }
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        val autoClear = state.settings.autoClearCacheOnExit
        com.hoathinh3d.donghua.core.AppCacheCleanupManager.preserveUpdateApk = false
        com.hoathinh3d.donghua.core.AppCacheCleanupManager.markSessionActive(this, autoClear)
        com.hoathinh3d.donghua.core.AppExitCleanupService.syncState(this, autoClear)
    }

    override fun onPause() {
        tvRailFocusRunnable?.let { mainHandler.removeCallbacks(it) }
        tvRailFocusRunnable = null
        PrefsStore.flushPendingWrites()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        viewModel.syncFromPrefsOnResume()
        setupSourceSpinner()
        updateBottomNavUi()
        notifyActiveFragment()
        if (!state.isLoadingFeed && System.currentTimeMillis() - viewModel.lastRealtimeSyncMs >= 45_000L) {
            syncRealtimeTrendingNow(state.activeSourceId)
        }
        val pendingManifest = pendingInstallManifest
        if (pendingManifest != null &&
            (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
                packageManager.canRequestPackageInstalls())
        ) {
            pendingInstallManifest = null
            startDownloadAndInstallUpdate(pendingManifest)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        viewModel.setResolvedDevice(DeviceProfileResolver.resolve(this, state.settings.deviceMode))
        applyThemeAndDeviceLayout()
        notifyActiveFragment()
    }

    private fun ensureSearchOverlayBinding(): LayoutMainSearchOverlayBinding {
        searchOverlayBinding?.let { return it }
        val b = LayoutMainSearchOverlayBinding.bind(binding.stubSearchOverlay.inflate())
        searchOverlayBinding = b
        b.btnCloseSearchOverlay.setOnClickListener { closeSearchOverlay() }
        b.btnClearSearch.setOnClickListener { clearSearch() }
        b.btnVoiceSearch.setOnClickListener { startVoiceSearch() }
        b.editSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                b.btnClearSearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                b.searchSuggestionsPanel.visibility = if (q.trim().isEmpty()) View.VISIBLE else View.GONE
                if (q.trim().isEmpty()) {
                    renderSearchSuggestions()
                }
                viewModel.onSearchInputChanged(q)
            }
        })
        b.editSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val q = b.editSearch.text?.toString()?.trim().orEmpty()
                if (q.isNotEmpty()) {
                    viewModel.submitSearchNow(q)
                }
                true
            } else false
        }
        if (!DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)) {
            ThemeManager.applyRoundedOutline(b.floatingSearchContainer, 24f)
        }
        styleSearchOverlayTheme(b)
        applySearchOverlayOffsets(b)
        return b
    }

    private fun ensureSourcePickerBinding(): LayoutMainSourcePickerBinding {
        sourcePickerBinding?.let { return it }
        val b = LayoutMainSourcePickerBinding.bind(binding.stubSourcePicker.inflate())
        sourcePickerBinding = b
        b.sourcePickerScrim.setOnClickListener { closeSourcePickerOverlay() }
        b.btnCloseSourcePicker.setOnClickListener { closeSourcePickerOverlay() }
        if (!DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)) {
            ThemeManager.applyRoundedOutline(b.floatingSourcePickerContainer, 22f)
        }
        return b
    }

    private fun ensureGenrePickerBinding(): LayoutMainGenrePickerBinding {
        genrePickerBinding?.let { return it }
        val b = LayoutMainGenrePickerBinding.bind(binding.stubGenrePicker.inflate())
        genrePickerBinding = b
        b.genrePickerScrim.setOnClickListener { closeGenrePickerOverlay() }
        b.btnCloseGenrePicker.setOnClickListener { closeGenrePickerOverlay() }
        b.btnSyncGenresNow.setOnClickListener { syncWebGenresNow() }
        if (!DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)) {
            ThemeManager.applyRoundedOutline(b.floatingGenrePickerContainer, 22f)
        }
        return b
    }

    private fun styleSearchOverlayTheme(b: LayoutMainSearchOverlayBinding) {
        val p = getPalette()
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)
        b.floatingSearchContainer.background = ThemeManager.liquidGlassSheetDrawable(this, p, 24f, liteRender = isLite, elevatedOpacity = true)
        b.searchBarBox.background = ThemeManager.glassPanelDrawable(this, p, 16f, isCard = true, liteRender = isLite)
        b.imgSearchIcon.imageTintList = ThemeManager.tintColorState(p.textMuted)
        b.editSearch.setTextColor(p.textMain)
        b.editSearch.setHintTextColor(p.textMuted)
        b.btnVoiceSearch.imageTintList = ThemeManager.tintColorState(p.accentFrom)
        b.btnVoiceSearch.background = ThemeManager.navTabDrawable(this, p, active = false, 10f, liteRender = isLite)
        b.txtSearchSourceCount.setTextColor(p.accentFrom)
        b.btnClearSearch.setTextColor(p.textMuted)
        b.btnClearSearch.background = ThemeManager.navTabDrawable(this, p, active = false, 10f)
        b.btnCloseSearchOverlay.setTextColor(p.accentFrom)
        b.btnCloseSearchOverlay.background = ThemeManager.pillDrawable(this, p, active = false, 14f)
        val enabledCount = state.sources.count { it.enabled }
        b.txtSearchSourceCount.text = formatSourceCountLabel(enabledCount, state.sources.size)
        renderSearchSuggestions()
    }

    private fun applySearchOverlayOffsets(b: LayoutMainSearchOverlayBinding) {
        val isTv = state.resolvedDevice == ResolvedDeviceProfile.TV
        val sideMargin = ThemeManager.dp(this, if (isTv) 20f else 12f)
        val tvRailOffset = if (isTv) ThemeManager.dp(this, 174f) else 0
        val searchOvLp = b.floatingSearchContainer.layoutParams as FrameLayout.LayoutParams
        searchOvLp.leftMargin = (if (isTv) tvRailOffset else sideMargin) + insetLeftPx
        searchOvLp.rightMargin = sideMargin + insetRightPx
        searchOvLp.topMargin = ThemeManager.dp(this, 8f) + insetTopPx
        b.floatingSearchContainer.layoutParams = searchOvLp
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (state.resolvedDevice == ResolvedDeviceProfile.TV &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
            !isSourcePickerOpen &&
            !isGenrePickerOpen &&
            !isSearchOverlayOpen
        ) {
            val cur = currentFocus
            if (cur != null && isDescendantOf(cur, binding.contentContainer)) {
                val nextLeft = cur.focusSearch(View.FOCUS_LEFT)
                if (nextLeft == null ||
                    isDescendantOf(nextLeft, binding.tvNavRail) ||
                    !isDescendantOf(nextLeft, binding.contentContainer)
                ) {
                    tvRailViewForTab(state.activeTab).requestFocus()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun tvRailViewForTab(tab: MainTab): View = when (tab) {
        MainTab.HOME -> binding.tvRailHome
        MainTab.SCHEDULE -> binding.tvRailSchedule
        MainTab.HISTORY -> binding.tvRailHistory
        MainTab.FAVORITES -> binding.tvRailFavorites
        MainTab.SETTINGS -> binding.tvRailSettings
    }

    private fun isDescendantOf(child: View?, ancestor: View): Boolean {
        var cur: Any? = child
        while (cur is View) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    private fun findFirstFocusableIn(root: View?): View? {
        if (root == null || root.visibility != View.VISIBLE) return null
        val isContainerScroller = root is androidx.recyclerview.widget.RecyclerView ||
            root is android.widget.ScrollView ||
            root is android.widget.HorizontalScrollView ||
            root is androidx.swiperefreshlayout.widget.SwipeRefreshLayout
        if (root is ViewGroup) {
            if (root.descendantFocusability == ViewGroup.FOCUS_BLOCK_DESCENDANTS) return null
            if (!isContainerScroller && root.isFocusable && (root.isClickable || root.hasOnClickListeners())) {
                return root
            }
            for (i in 0 until root.childCount) {
                findFirstFocusableIn(root.getChildAt(i))?.let { return it }
            }
        } else if (root.isFocusable) {
            return root
        }
        return null
    }

    private fun focusActiveTabContent() {
        binding.contentContainer.post {
            val fragRoot = supportFragmentManager.findFragmentById(R.id.contentContainer)?.view ?: return@post
            findFirstFocusableIn(fragRoot)?.requestFocus()
        }
    }

    private fun setupHeaderAndNav() {
        binding.btnBrandHome.setOnClickListener { navigateTab(MainTab.HOME) }
        binding.btnQuickTheme.setOnClickListener {
            if (state.resolvedDevice == ResolvedDeviceProfile.TV) {
                openSearchOverlay()
            } else {
                toggleQuickDarkMode()
            }
        }
        binding.btnQuickTheme.setOnLongClickListener {
            if (state.resolvedDevice == ResolvedDeviceProfile.TV) {
                false
            } else {
                showQuickThemePickerDialog()
                true
            }
        }
        binding.headerSourcePill.setOnClickListener { openSourcePickerOverlay(binding.headerSourcePill) }
        binding.btnBottomSearch.setOnClickListener { openSearchOverlay() }
        binding.btnCollapsedSearch.setOnClickListener { openSearchOverlay() }
        binding.btnCollapsedSource.setOnClickListener { openSourcePickerOverlay(binding.btnCollapsedSource) }

        binding.navHome.setOnClickListener { navigateTab(MainTab.HOME) }
        binding.navSchedule.setOnClickListener { navigateTab(MainTab.SCHEDULE) }
        binding.navHistory.setOnClickListener { navigateTab(MainTab.HISTORY) }
        binding.navFavorites.setOnClickListener { navigateTab(MainTab.FAVORITES) }
        binding.navSettings.setOnClickListener { navigateTab(MainTab.SETTINGS) }

        val railTabs = listOf(
            MainTab.HOME to binding.tvRailHome,
            MainTab.SCHEDULE to binding.tvRailSchedule,
            MainTab.HISTORY to binding.tvRailHistory,
            MainTab.FAVORITES to binding.tvRailFavorites,
            MainTab.SETTINGS to binding.tvRailSettings
        )
        for ((tab, railView) in railTabs) {
            railView.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    tvRailFocusRunnable?.let { mainHandler.removeCallbacks(it) }
                    tvRailFocusRunnable = null
                    return@setOnFocusChangeListener
                }
                if (state.resolvedDevice == ResolvedDeviceProfile.TV &&
                    !isSourcePickerOpen &&
                    !isGenrePickerOpen &&
                    !isSearchOverlayOpen &&
                    state.activeTab != tab
                ) {
                    tvRailFocusRunnable?.let { mainHandler.removeCallbacks(it) }
                    val pending = Runnable {
                        tvRailFocusRunnable = null
                        if (!isFinishing && !isDestroyed && railView.hasFocus() && state.activeTab != tab) {
                            navigateTab(tab)
                        }
                    }
                    tvRailFocusRunnable = pending
                    mainHandler.postDelayed(pending, 75L)
                }
            }
            railView.setOnClickListener {
                tvRailFocusRunnable?.let { mainHandler.removeCallbacks(it) }
                tvRailFocusRunnable = null
                if (state.activeTab != tab) {
                    navigateTab(tab)
                }
                if (state.resolvedDevice == ResolvedDeviceProfile.TV) {
                    focusActiveTabContent()
                }
            }
            railView.setOnKeyListener { _, keyCode, event ->
                if (state.resolvedDevice == ResolvedDeviceProfile.TV &&
                    event.action == KeyEvent.ACTION_DOWN &&
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                ) {
                    tvRailFocusRunnable?.let { mainHandler.removeCallbacks(it) }
                    tvRailFocusRunnable = null
                    if (state.activeTab != tab) {
                        navigateTab(tab)
                    }
                    focusActiveTabContent()
                    true
                } else {
                    false
                }
            }
        }
        binding.tvRailExit.setOnClickListener { showExitConfirmDialog() }

        setupSourceSpinner()
    }

    private fun formatSourceCountLabel(enabledCount: Int, totalCount: Int): String =
        if (enabledCount == totalCount) "$totalCount nguồn" else "$enabledCount/$totalCount nguồn"

    private fun setupSourceSpinner() {
        val enabled = state.sources.filter { it.enabled }
        val activeSrc = enabled.firstOrNull { it.id == state.activeSourceId } ?: enabled.firstOrNull()
        val p = getPalette()
        binding.txtHeaderSourceName.text = activeSrc?.name ?: state.activeSourceId
        binding.txtHeaderSourceName.setTextColor(p.textMain)
        binding.imgHeaderSourceChevron.imageTintList = ThemeManager.tintColorState(p.textMuted)
        val countLabel = formatSourceCountLabel(enabled.size, state.sources.size)
        binding.txtHeaderSourceCount.text = countLabel
        searchOverlayBinding?.txtSearchSourceCount?.text = countLabel
        if (isSourcePickerOpen) {
            renderSourcePickerContent()
        }
    }

    private fun applySystemBarOffsets() {
        val isTv = state.resolvedDevice == ResolvedDeviceProfile.TV
        val sideMargin = ThemeManager.dp(this, if (isTv) 20f else 12f)
        val tvRailOffset = if (isTv) ThemeManager.dp(this, 174f) else 0

        val contentLp = binding.contentContainer.layoutParams as FrameLayout.LayoutParams
        val targetLeft = tvRailOffset + (if (isTv) insetLeftPx else 0)
        val targetTop = if (isTv) {
            if (binding.headerContainer.bottom > 0) {
                binding.headerContainer.bottom + ThemeManager.dp(this, 8f)
            } else {
                ThemeManager.dp(this, 74f) + insetTopPx
            }
        } else 0
        if (contentLp.leftMargin != targetLeft || contentLp.topMargin != targetTop) {
            contentLp.leftMargin = targetLeft
            contentLp.topMargin = targetTop
            binding.contentContainer.layoutParams = contentLp
        }

        val railLp = binding.tvNavRail.layoutParams as FrameLayout.LayoutParams
        railLp.leftMargin = ThemeManager.dp(this, 12f) + insetLeftPx
        binding.tvNavRail.layoutParams = railLp

        val hdrLp = binding.headerContainer.layoutParams as FrameLayout.LayoutParams
        hdrLp.leftMargin = (if (isTv) tvRailOffset else sideMargin) + insetLeftPx
        hdrLp.rightMargin = sideMargin + insetRightPx
        hdrLp.topMargin = ThemeManager.dp(this, 8f) + insetTopPx
        binding.headerContainer.layoutParams = hdrLp

        searchOverlayBinding?.let { applySearchOverlayOffsets(it) }

        val sourcePillLp = binding.btnCollapsedSource.layoutParams as FrameLayout.LayoutParams
        sourcePillLp.topMargin = ThemeManager.dp(this, 10f) + insetTopPx
        sourcePillLp.rightMargin = sideMargin + insetRightPx
        binding.btnCollapsedSource.layoutParams = sourcePillLp

        val navLp = binding.bottomNavContainer.layoutParams as FrameLayout.LayoutParams
        val navSide = ThemeManager.dp(this, if (isTv) 36f else 14f)
        navLp.leftMargin = navSide + insetLeftPx
        navLp.rightMargin = navSide + insetRightPx
        navLp.bottomMargin = ThemeManager.dp(this, if (isTv) 14f else 12f) + insetBottomPx
        binding.bottomNavContainer.layoutParams = navLp

        val searchPillLp = binding.btnCollapsedSearch.layoutParams as FrameLayout.LayoutParams
        searchPillLp.bottomMargin = ThemeManager.dp(this, if (isTv) 14f else 12f) + insetBottomPx
        searchPillLp.rightMargin = (if (isTv) sideMargin else navSide) + insetRightPx
        binding.btnCollapsedSearch.layoutParams = searchPillLp

        val toastLp = binding.toastBanner.layoutParams as FrameLayout.LayoutParams
        toastLp.topMargin = maxOf(chromeTopPx, ThemeManager.dp(this, 76f) + insetTopPx)
        binding.toastBanner.layoutParams = toastLp
    }

    private fun applyThemeAndDeviceLayout() {
        val p = getPalette()
        ThemeManager.applySystemBars(window, p)
        binding.rootContainer.background = ThemeManager.rootBackground(p)
        applySystemBarOffsets()

        val isLite = DeviceProfileResolver.shouldUseReducedMotion(
            this,
            state.resolvedDevice,
            state.settings.reducedMotion
        )
        binding.orbsContainer.visibility = if (state.settings.ambientOrbs && !isLite) View.VISIBLE else View.GONE
        if (state.settings.ambientOrbs && !isLite) {
            ThemeManager.applyOrbBlur(binding.orb1, state.settings.glassBlur)
            ThemeManager.applyOrbBlur(binding.orb2, state.settings.glassBlur)
            ThemeManager.applyOrbBlur(binding.orb3, state.settings.glassBlur)
        }

        val isTv = state.resolvedDevice == ResolvedDeviceProfile.TV
        binding.headerContainer.background = ThemeManager.liquidGlassSheetDrawable(this, p, 24f, liteRender = isLite, elevatedOpacity = isTv)
        binding.btnBrandHome.background = ThemeManager.navTabDrawable(this, p, active = false, 16f, liteRender = isLite)
        binding.txtHeaderBrand.text = getString(R.string.app_brand_title)
        binding.txtHeaderBrand.setTextColor(p.accentFrom)
        binding.txtHeaderBadge.text = getString(R.string.app_brand_badge)
        binding.txtHeaderBadge.background = ThemeManager.accentGradientDrawable(this, p, 8f)
        binding.txtHeaderSub.visibility = View.GONE

        searchOverlayBinding?.let { styleSearchOverlayTheme(it) }

        binding.btnQuickTheme.background = ThemeManager.pillDrawable(this, p, active = false, 17f)
        if (isTv) {
            binding.imgQuickThemeIcon.setImageResource(R.drawable.ic_lg_search)
            binding.btnQuickTheme.contentDescription = getString(R.string.search_label)
            binding.imgQuickThemeIcon.contentDescription = getString(R.string.search_label)
        } else {
            binding.imgQuickThemeIcon.setImageResource(if (p.isDark) R.drawable.ic_theme_moon else R.drawable.ic_theme_sun)
            binding.btnQuickTheme.contentDescription = "Đổi giao diện Sáng / Tối"
            binding.imgQuickThemeIcon.contentDescription = "Đổi giao diện"
        }
        binding.imgQuickThemeIcon.imageTintList = ThemeManager.tintColorState(p.accentFrom)
        binding.headerSourcePill.background = ThemeManager.pillDrawable(this, p, active = false, 18f)
        binding.txtHeaderSourceCount.background = ThemeManager.navTabDrawable(this, p, active = true, 10f)
        binding.txtHeaderSourceCount.setTextColor(p.accentFrom)
        setupSourceSpinner()

        binding.btnBottomSearch.background = ThemeManager.pillDrawable(this, p, active = false, 16f)
        binding.imgBottomSearchIcon.imageTintList = ThemeManager.tintColorState(p.accentFrom)
        binding.btnCollapsedSearch.background = ThemeManager.liquidGlassSheetDrawable(this, p, 24f, liteRender = isLite, elevatedOpacity = true)
        binding.imgCollapsedSearchIcon.imageTintList = ThemeManager.tintColorState(p.accentFrom)
        binding.btnCollapsedSource.background = ThemeManager.liquidGlassSheetDrawable(this, p, 24f, liteRender = isLite, elevatedOpacity = true)
        binding.imgCollapsedSourceIcon.imageTintList = ThemeManager.tintColorState(p.accentFrom)

        binding.bottomNavContainer.background = ThemeManager.liquidGlassSheetDrawable(this, p, 30f, liteRender = isLite, elevatedOpacity = true)
        binding.tvNavRail.background = ThemeManager.liquidGlassSheetDrawable(this, p, 24f, liteRender = isLite, elevatedOpacity = true)
        val exitNormalTint = Color.parseColor(if (p.isDark) "#FCA5A5" else "#DC2626")
        binding.tvRailExit.background = ThemeManager.dangerSubtlePillDrawable(this, p, radiusDp = 16f)
        binding.tvRailExitIcon.imageTintList = ThemeManager.tintColorState(exitNormalTint)
        binding.tvRailExitLabel.setTextColor(exitNormalTint)
        binding.tvRailExit.setOnFocusChangeListener { _, hasFocus ->
            val tint = if (hasFocus) Color.WHITE else exitNormalTint
            binding.tvRailExitIcon.imageTintList = ThemeManager.tintColorState(tint)
            binding.tvRailExitLabel.setTextColor(tint)
        }

        if (isTv) {
            isChromeCollapsed = false
            binding.tvNavRail.visibility = View.VISIBLE
            binding.bottomNavContainer.visibility = View.GONE
            binding.btnCollapsedSearch.visibility = View.GONE
            binding.btnCollapsedSource.visibility = View.GONE
            binding.headerContainer.visibility = View.VISIBLE
            binding.headerContainer.alpha = 1f
            binding.headerContainer.translationY = 0f
        } else {
            binding.tvNavRail.visibility = View.GONE
            if (!isChromeCollapsed) {
                binding.bottomNavContainer.visibility = View.VISIBLE
            }
        }

        binding.toastBanner.background = ThemeManager.liquidGlassSheetDrawable(this, p, 22f)
        binding.toastBanner.setTextColor(p.textMain)

        updateBottomNavUi()
    }

    private fun featureAccentForTab(tab: MainTab, p: ThemePalette): Int {
        if (p.preset == com.hoathinh3d.donghua.data.model.ThemePreset.DARK) {
            return when (tab) {
                MainTab.HOME -> p.accentFrom
                MainTab.SCHEDULE -> Color.parseColor("#E8BA6B")
                MainTab.HISTORY -> Color.parseColor("#D99B52")
                MainTab.FAVORITES -> Color.parseColor("#E87478")
                MainTab.SETTINGS -> Color.parseColor("#D1A35E")
            }
        }
        return when (tab) {
            MainTab.HOME -> p.accentFrom
            MainTab.SCHEDULE -> Color.parseColor(if (p.isDark) "#4CC9D0" else "#2A93AE")
            MainTab.HISTORY -> Color.parseColor(if (p.isDark) "#A78BFA" else "#7459CF")
            MainTab.FAVORITES -> Color.parseColor(if (p.isDark) "#FB7185" else "#DF4E6C")
            MainTab.SETTINGS -> Color.parseColor(if (p.isDark) "#5AD1A4" else "#299D77")
        }
    }

    private fun updateBottomNavUi() {
        val p = getPalette()
        val enableTapFx = !DeviceProfileResolver.shouldUseReducedMotion(
            this,
            state.resolvedDevice,
            state.settings.reducedMotion
        )
        val tabs = listOf(
            Triple(MainTab.HOME, binding.navHome, binding.navHomeIcon to binding.navHomeLabel),
            Triple(MainTab.SCHEDULE, binding.navSchedule, binding.navScheduleIcon to binding.navScheduleLabel),
            Triple(MainTab.HISTORY, binding.navHistory, binding.navHistoryIcon to binding.navHistoryLabel),
            Triple(MainTab.FAVORITES, binding.navFavorites, binding.navFavoritesIcon to binding.navFavoritesLabel),
            Triple(MainTab.SETTINGS, binding.navSettings, binding.navSettingsIcon to binding.navSettingsLabel)
        )
        for ((tab, tabView, iconAndLabel) in tabs) {
            val active = state.activeTab == tab
            val (icon, lbl) = iconAndLabel
            val featCol = featureAccentForTab(tab, p)
            tabView.background = ThemeManager.navTabDrawable(this, p, active = active, radiusDp = 24f, liteRender = !enableTapFx)
            icon.background = ThemeManager.navFeatureIconDrawable(this, p, featCol, active = active, radiusDp = 12f)
            icon.imageTintList = ThemeManager.tintColorState(if (active) Color.WHITE else featCol)
            val restScale = if (active) 1.04f else 1.0f
            icon.scaleX = restScale
            icon.scaleY = restScale
            lbl.setTextColor(if (active) featCol else p.textMain)
            lbl.alpha = if (active) 1f else 0.88f
            lbl.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            ThemeManager.attachLiquidNavTapEffect(tabView, icon, enableTapFx)
        }
        ThemeManager.attachLiquidNavTapEffect(binding.btnBottomSearch, binding.imgBottomSearchIcon, enableTapFx)

        val railTabs = listOf(
            Triple(MainTab.HOME, binding.tvRailHome, binding.tvRailHomeIcon to binding.tvRailHomeLabel),
            Triple(MainTab.SCHEDULE, binding.tvRailSchedule, binding.tvRailScheduleIcon to binding.tvRailScheduleLabel),
            Triple(MainTab.HISTORY, binding.tvRailHistory, binding.tvRailHistoryIcon to binding.tvRailHistoryLabel),
            Triple(MainTab.FAVORITES, binding.tvRailFavorites, binding.tvRailFavoritesIcon to binding.tvRailFavoritesLabel),
            Triple(MainTab.SETTINGS, binding.tvRailSettings, binding.tvRailSettingsIcon to binding.tvRailSettingsLabel)
        )
        for ((tab, railView, iconAndLabel) in railTabs) {
            val active = state.activeTab == tab
            val (icon, lbl) = iconAndLabel
            val featCol = featureAccentForTab(tab, p)
            railView.background = ThemeManager.navTabDrawable(this, p, active = active, radiusDp = 16f, liteRender = !enableTapFx)
            icon.background = ThemeManager.navFeatureIconDrawable(this, p, featCol, active = active, radiusDp = 9f)
            icon.imageTintList = ThemeManager.tintColorState(if (active) Color.WHITE else featCol)
            lbl.setTextColor(if (active) featCol else p.textMain)
            lbl.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            ThemeManager.attachLiquidNavTapEffect(railView, icon, enableTapFx)
        }
    }

    private fun animDuration(normalMs: Long): Long {
        return if (DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)) {
            0L
        } else {
            normalMs
        }
    }

    private fun startVoiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Nói tên phim hoạt hình 3D cần tìm...")
        }
        val canResolve = intent.resolveActivity(packageManager) != null
        if (!canResolve) {
            showToast("Thiết bị chưa hỗ trợ hoặc chưa cài Google Voice Search!")
            return
        }
        try {
            voiceSearchLauncher.launch(intent)
        } catch (_: Exception) {
            showToast("Không thể kích hoạt tìm kiếm giọng nói trên thiết bị này")
        }
    }

    private fun setBackgroundChromeFocusBlocked(blocked: Boolean) {
        val mode = if (blocked) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        binding.headerContainer.descendantFocusability = mode
        binding.contentContainer.descendantFocusability = mode
        binding.bottomNavContainer.descendantFocusability = mode
        binding.tvNavRail.descendantFocusability = mode
        binding.btnCollapsedSearch.isFocusable = !blocked
        binding.btnCollapsedSource.isFocusable = !blocked
    }

    private fun releaseBackgroundFocusIfClear() {
        if (!isSourcePickerOpen && !isGenrePickerOpen && !isSearchOverlayOpen) {
            setBackgroundChromeFocusBlocked(false)
        }
    }

    private fun openSearchOverlay() {
        if (isSourcePickerOpen) closeSourcePickerOverlay()
        if (isGenrePickerOpen) closeGenrePickerOverlay()
        isSearchOverlayOpen = true
        setBackgroundChromeFocusBlocked(true)
        val sb = ensureSearchOverlayBinding()
        styleSearchOverlayTheme(sb)
        sb.searchSuggestionsPanel.visibility =
            if (sb.editSearch.text.isNullOrBlank()) View.VISIBLE else View.GONE
        sb.floatingSearchContainer.animate().cancel()
        val dur = animDuration(180L)
        if (dur == 0L) {
            sb.floatingSearchContainer.apply {
                visibility = View.VISIBLE
                alpha = 1f
                translationY = 0f
            }
        } else {
            sb.floatingSearchContainer.apply {
                visibility = View.VISIBLE
                alpha = 0f
                translationY = -ThemeManager.dp(this@MainActivity, 14f).toFloat()
                animate().alpha(1f).translationY(0f).setDuration(dur).start()
            }
        }
        sb.editSearch.post {
            sb.editSearch.requestFocus()
            sb.editSearch.setSelection(sb.editSearch.text?.length ?: 0)
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(sb.editSearch, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeSearchOverlay() {
        val sb = searchOverlayBinding ?: return
        if (!isSearchOverlayOpen && !sb.editSearch.hasFocus() &&
            sb.floatingSearchContainer.visibility != View.VISIBLE
        ) {
            return
        }
        isSearchOverlayOpen = false
        releaseBackgroundFocusIfClear()
        sb.editSearch.clearFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(sb.editSearch.windowToken, 0)
        sb.floatingSearchContainer.animate().cancel()
        val dur = animDuration(160L)
        if (dur == 0L) {
            sb.floatingSearchContainer.visibility = View.GONE
            sb.floatingSearchContainer.alpha = 1f
            sb.floatingSearchContainer.translationY = 0f
            if (state.resolvedDevice == ResolvedDeviceProfile.TV && !isSourcePickerOpen && !isGenrePickerOpen) {
                binding.btnQuickTheme.requestFocus()
            }
            return
        }
        sb.floatingSearchContainer.animate()
            .alpha(0f)
            .translationY(-ThemeManager.dp(this, 14f).toFloat())
            .setDuration(dur)
            .withEndAction {
                if (!isSearchOverlayOpen) {
                    sb.floatingSearchContainer.visibility = View.GONE
                    if (state.resolvedDevice == ResolvedDeviceProfile.TV && !isSourcePickerOpen && !isGenrePickerOpen) {
                        binding.btnQuickTheme.requestFocus()
                    }
                }
            }
            .start()
    }

    private fun renderSearchSuggestions() {
        val sb = searchOverlayBinding ?: return
        val p = getPalette()
        sb.txtSearchHotHeader.setTextColor(p.accentFrom)
        sb.txtSearchHistoryHeader.setTextColor(p.accentFrom)
        sb.btnClearSearchHistory.setTextColor(p.textMuted)
        sb.btnClearSearchHistory.background = ThemeManager.pillDrawable(this, p, active = false, 10f)

        // 1. Hot keywords chips
        sb.searchHotChipsContainer.removeAllViews()
        val chipMargin = ThemeManager.dp(this, 3f)
        for (kw in HOT_KEYWORDS) {
            val chip = TextView(this).apply {
                text = kw
                textSize = 11.5f
                setTextColor(p.textMain)
                background = ThemeManager.pillDrawable(this@MainActivity, p, active = false, 14f)
                setPadding(ThemeManager.dp(this@MainActivity, 10f), ThemeManager.dp(this@MainActivity, 5f), ThemeManager.dp(this@MainActivity, 10f), ThemeManager.dp(this@MainActivity, 5f))
                isFocusable = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(chipMargin, 0, chipMargin, 0)
                }
                setOnClickListener {
                    sb.editSearch.setText(kw)
                    sb.editSearch.setSelection(kw.length)
                    viewModel.submitSearchNow(kw)
                }
            }
            sb.searchHotChipsContainer.addView(chip)
        }

        // 2. Search History chips
        val history = PrefsStore.getSearchHistory()
        sb.searchHistoryChipsContainer.removeAllViews()
        if (history.isEmpty()) {
            sb.searchHistoryHeaderBox.visibility = View.GONE
            sb.searchHistoryChipsScroll.visibility = View.GONE
        } else {
            sb.searchHistoryHeaderBox.visibility = View.VISIBLE
            sb.searchHistoryChipsScroll.visibility = View.VISIBLE
            for (hItem in history) {
                val chipBox = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = ThemeManager.pillDrawable(this@MainActivity, p, active = false, 14f)
                    setPadding(ThemeManager.dp(this@MainActivity, 9f), ThemeManager.dp(this@MainActivity, 3f), ThemeManager.dp(this@MainActivity, 6f), ThemeManager.dp(this@MainActivity, 3f))
                    isFocusable = true
                    isClickable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(chipMargin, 0, chipMargin, 0)
                    }
                }
                val txtLabel = TextView(this).apply {
                    text = hItem
                    textSize = 11.5f
                    setTextColor(p.textMain)
                }
                val btnDel = TextView(this).apply {
                    text = " X"
                    textSize = 11f
                    setTextColor(p.textMuted)
                    setPadding(ThemeManager.dp(this@MainActivity, 4f), 0, ThemeManager.dp(this@MainActivity, 4f), 0)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        PrefsStore.removeSearchHistoryItem(hItem)
                        renderSearchSuggestions()
                    }
                }
                chipBox.addView(txtLabel)
                chipBox.addView(btnDel)
                chipBox.setOnClickListener {
                    sb.editSearch.setText(hItem)
                    sb.editSearch.setSelection(hItem.length)
                    viewModel.submitSearchNow(hItem)
                }
                sb.searchHistoryChipsContainer.addView(chipBox)
            }
        }

        sb.btnClearSearchHistory.setOnClickListener {
            PrefsStore.clearSearchHistory()
            renderSearchSuggestions()
        }
    }

    override fun onMainContentScroll(dy: Int, scrollY: Int) {
        val collapseAt = ThemeManager.dp(this, 36f)
        val topResetAt = ThemeManager.dp(this, 12f)
        val searchFocused = searchOverlayBinding?.editSearch?.hasFocus() == true
        if (isSearchOverlayOpen || searchFocused) {
            if (kotlin.math.abs(dy) > 4 || scrollY > collapseAt) {
                closeSearchOverlay()
                setChromeCollapsed(true)
            }
            return
        }
        when {
            scrollY <= topResetAt -> setChromeCollapsed(false)
            dy > 8 && scrollY > collapseAt -> setChromeCollapsed(true)
            dy < -18 -> setChromeCollapsed(false)
        }
    }

    private fun setChromeCollapsed(collapsed: Boolean) {
        if (state.resolvedDevice == ResolvedDeviceProfile.TV) return
        if (collapsed && (isSearchOverlayOpen || searchOverlayBinding?.editSearch?.hasFocus() == true)) return
        if (isChromeCollapsed == collapsed) return
        isChromeCollapsed = collapsed

        val dur = animDuration(210L)
        val collapseOutDur = animDuration(140L)
        val shiftPx = ThemeManager.dp(this, 22f).toFloat()
        if (collapsed) {
            binding.headerContainer.animate().cancel()
            binding.bottomNavContainer.animate().cancel()
            binding.btnCollapsedSearch.animate().cancel()
            binding.btnCollapsedSource.animate().cancel()
            if (dur == 0L) {
                binding.headerContainer.visibility = View.GONE
                binding.bottomNavContainer.visibility = View.GONE
                binding.btnCollapsedSearch.apply {
                    alpha = 1f; scaleX = 1f; scaleY = 1f; visibility = View.VISIBLE
                }
                binding.btnCollapsedSource.apply {
                    alpha = 1f; scaleX = 1f; scaleY = 1f; visibility = View.VISIBLE
                }
                return
            }
            binding.headerContainer.animate()
                .alpha(0f)
                .translationY(-shiftPx)
                .setDuration(dur)
                .withEndAction {
                    if (isChromeCollapsed) binding.headerContainer.visibility = View.GONE
                }
                .start()

            binding.bottomNavContainer.animate()
                .alpha(0f)
                .translationY(shiftPx)
                .setDuration(dur)
                .withEndAction {
                    if (isChromeCollapsed) binding.bottomNavContainer.visibility = View.GONE
                }
                .start()

            binding.btnCollapsedSearch.apply {
                alpha = 0f
                scaleX = 0.78f
                scaleY = 0.78f
                visibility = View.VISIBLE
                animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(dur).start()
            }

            binding.btnCollapsedSource.apply {
                alpha = 0f
                scaleX = 0.78f
                scaleY = 0.78f
                visibility = View.VISIBLE
                animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(dur).start()
            }
        } else {
            binding.btnCollapsedSearch.animate().cancel()
            binding.btnCollapsedSource.animate().cancel()
            binding.headerContainer.animate().cancel()
            binding.bottomNavContainer.animate().cancel()
            if (dur == 0L) {
                binding.btnCollapsedSearch.visibility = View.GONE
                binding.btnCollapsedSource.visibility = View.GONE
                binding.headerContainer.apply { visibility = View.VISIBLE; alpha = 1f; translationY = 0f }
                binding.bottomNavContainer.apply { visibility = View.VISIBLE; alpha = 1f; translationY = 0f }
                return
            }
            binding.btnCollapsedSearch.animate()
                .alpha(0f)
                .scaleX(0.78f)
                .scaleY(0.78f)
                .setDuration(collapseOutDur)
                .withEndAction {
                    if (!isChromeCollapsed) binding.btnCollapsedSearch.visibility = View.GONE
                }
                .start()

            binding.btnCollapsedSource.animate()
                .alpha(0f)
                .scaleX(0.78f)
                .scaleY(0.78f)
                .setDuration(collapseOutDur)
                .withEndAction {
                    if (!isChromeCollapsed) binding.btnCollapsedSource.visibility = View.GONE
                }
                .start()

            binding.headerContainer.apply {
                visibility = View.VISIBLE
                alpha = 0f
                translationY = -shiftPx
                animate().alpha(1f).translationY(0f).setDuration(dur).start()
            }

            binding.bottomNavContainer.apply {
                visibility = View.VISIBLE
                alpha = 0f
                translationY = shiftPx
                animate().alpha(1f).translationY(0f).setDuration(dur).start()
            }
        }
    }

    override fun openSourcePicker(triggerView: View?) {
        openSourcePickerOverlay(triggerView)
    }

    private fun openSourcePickerOverlay(triggerView: View? = null) {
        val enabled = state.sources.filter { it.enabled }
        if (enabled.isEmpty()) {
            showToast("Chưa có nguồn phim nào được bật!")
            return
        }
        if (isSearchOverlayOpen) closeSearchOverlay()
        if (isGenrePickerOpen) closeGenrePickerOverlay()
        if (isSourcePickerOpen) {
            closeSourcePickerOverlay()
            return
        }
        lastSourceTriggerView = triggerView
        isSourcePickerOpen = true
        setBackgroundChromeFocusBlocked(true)

        val sp = ensureSourcePickerBinding()
        val p = getPalette()
        val isTv = state.resolvedDevice == ResolvedDeviceProfile.TV
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)
        sp.sourcePickerScrim.setBackgroundColor(
            Color.argb(if (p.isDark) 156 else 118, 8, 12, 22)
        )
        sp.floatingSourcePickerContainer.background =
            ThemeManager.liquidGlassSheetDrawable(this, p, 22f, liteRender = isLite, elevatedOpacity = true)
        sp.txtSourcePickerTitle.setTextColor(p.textMain)
        sp.txtSourcePickerSubtitle.setTextColor(p.textMuted)
        sp.txtSourcePickerCount.background = ThemeManager.navTabDrawable(this, p, active = true, 10f, liteRender = isLite)
        sp.txtSourcePickerCount.setTextColor(p.accentFrom)
        sp.btnCloseSourcePicker.background = ThemeManager.pillDrawable(this, p, active = false, 12f, liteRender = isLite)
        sp.btnCloseSourcePicker.setTextColor(p.textMain)

        val dm = resources.displayMetrics
        val lp = sp.floatingSourcePickerContainer.layoutParams as FrameLayout.LayoutParams
        val maxAvailW = (dm.widthPixels - ThemeManager.dp(this, 24f)).coerceAtLeast(ThemeManager.dp(this, 240f))
        if (isTv) {
            lp.width = minOf(ThemeManager.dp(this, 500f), maxAvailW)
            lp.gravity = android.view.Gravity.CENTER
            lp.topMargin = 0
            lp.rightMargin = 0
        } else {
            lp.width = minOf(ThemeManager.dp(this, 360f), maxAvailW)
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.END
            lp.rightMargin = ThemeManager.dp(this, 12f) + insetRightPx
            lp.topMargin = if (isChromeCollapsed) {
                insetTopPx + ThemeManager.dp(this, 64f)
            } else {
                maxOf(chromeTopPx, insetTopPx + ThemeManager.dp(this, 74f))
            }
        }
        sp.floatingSourcePickerContainer.layoutParams = lp

        val maxListH = minOf((dm.heightPixels * 0.58f).toInt(), ThemeManager.dp(this, 390f))
        val scrollLp = sp.sourcePickerScrollView.layoutParams
        if (enabled.size > 4) {
            scrollLp.height = maxListH
        } else {
            scrollLp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        sp.sourcePickerScrollView.layoutParams = scrollLp

        val focusTarget = renderSourcePickerContent()
        sp.floatingSourcePickerOverlay.visibility = View.VISIBLE
        sp.floatingSourcePickerContainer.animate().cancel()
        val dur = animDuration(175L)
        if (dur == 0L) {
            sp.floatingSourcePickerOverlay.alpha = 1f
            sp.floatingSourcePickerContainer.apply {
                alpha = 1f; scaleX = 1f; scaleY = 1f; translationY = 0f
            }
        } else {
            sp.floatingSourcePickerOverlay.alpha = 0f
            sp.floatingSourcePickerOverlay.animate().alpha(1f).setDuration(dur).start()
            sp.floatingSourcePickerContainer.apply {
                pivotX = if (isTv) lp.width * 0.5f else lp.width.toFloat()
                pivotY = if (isTv) ThemeManager.dp(this@MainActivity, 90f).toFloat() else 0f
                alpha = 0f
                scaleX = 0.88f
                scaleY = 0.88f
                translationY = if (isTv) 0f else -ThemeManager.dp(this@MainActivity, 8f).toFloat()
                animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(dur).start()
            }
        }
        focusTarget?.post { focusTarget.requestFocus() }
    }

    private fun sourceBadgeCode(src: com.hoathinh3d.donghua.data.model.DonghuaSource): String = when {
        src.id == "YanHH3DNow" -> "YN"
        src.id == "YanHH3D" -> "YV"
        src.id == "Phim500" -> "500"
        src.id == "NguonC" -> "NC"
        src.id == "KKPhim" -> "KK"
        src.isCustom -> "WEB"
        else -> src.name.take(2).uppercase()
    }

    private fun extractDomainLabel(url: String): String {
        if (url.isBlank()) return ""
        return runCatching {
            java.net.URI(url).host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: url
        }.getOrDefault(url.removePrefix("https://").removePrefix("http://").substringBefore('/'))
    }

    private fun pingDisplayColor(ping: String, p: ThemePalette): Int {
        val ms = Regex("""\d+""").find(ping)?.value?.toIntOrNull()
        return when {
            ping.contains("Lỗi", ignoreCase = true) -> Color.parseColor("#F43F5E")
            ms != null && ms <= 150 -> Color.parseColor(if (p.isDark) "#34D399" else "#059669")
            ms != null -> Color.parseColor("#F59E0B")
            else -> p.textMuted
        }
    }

    private fun renderSourcePickerContent(): View? {
        val sp = sourcePickerBinding ?: return null
        val enabled = state.sources.filter { it.enabled }
        val disabledCount = (state.sources.size - enabled.size).coerceAtLeast(0)
        val p = getPalette()
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)
        val countLabel = formatSourceCountLabel(enabled.size, state.sources.size)
        val activeName = enabled.firstOrNull { it.id == state.activeSourceId }?.name ?: state.activeSourceId
        sp.txtSourcePickerSubtitle.text = "Đang dùng: $activeName • Nhấn để chuyển kho phim"
        sp.txtSourcePickerCount.text = countLabel
        if (disabledCount > 0) {
            sp.txtSourcePickerHint.visibility = View.VISIBLE
            sp.txtSourcePickerHint.text = "Đã ẩn $disabledCount nguồn đang tắt (bật lại trong Quản lý nguồn Web)"
            sp.txtSourcePickerHint.setTextColor(p.textMuted)
        } else {
            sp.txtSourcePickerHint.visibility = View.GONE
        }
        sp.sourcePickerListContainer.removeAllViews()
        var activeRowView: View? = null

        val rowViews = ArrayList<LinearLayout>(enabled.size)
        enabled.forEachIndexed { idx, src ->
            val selected = src.id == state.activeSourceId
            val isPreferredDefault = src.id == state.settings.preferredSource
            val row = LinearLayout(this).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                background = ThemeManager.navTabDrawable(this@MainActivity, p, active = selected, radiusDp = 16f, liteRender = isLite)
                val padH = ThemeManager.dp(context, 12f)
                val padV = ThemeManager.dp(context, 10f)
                setPadding(padH, padV, padH, padV)
                setOnFocusChangeListener { v, hasFocus ->
                    if (hasFocus) {
                        v.requestRectangleOnScreen(android.graphics.Rect(0, 0, v.width, v.height), false)
                    }
                }
                setOnClickListener {
                    closeSourcePickerOverlay()
                    if (src.id != state.activeSourceId) {
                        selectSource(src.id)
                    }
                }
            }

            val iconBoxSize = ThemeManager.dp(this, 38f)
            val iconTv = TextView(this).apply {
                text = sourceBadgeCode(src)
                textSize = if (sourceBadgeCode(src).length >= 3) 10.5f else 12.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                if (selected) {
                    setTextColor(Color.WHITE)
                    background = ThemeManager.accentGradientDrawable(this@MainActivity, p, 12f, liteRender = isLite)
                } else {
                    setTextColor(p.accentFrom)
                    background = ThemeManager.pillDrawable(this@MainActivity, p, active = false, 12f, liteRender = isLite)
                }
                layoutParams = LinearLayout.LayoutParams(iconBoxSize, iconBoxSize).apply {
                    marginEnd = ThemeManager.dp(this@MainActivity, 10f)
                }
            }
            row.addView(iconTv)

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = ThemeManager.dp(this@MainActivity, 8f)
                }
            }
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val nameTv = TextView(this).apply {
                text = src.name
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(if (selected) p.accentFrom else p.textMain)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = ThemeManager.dp(this@MainActivity, 6f) }
            }
            val roleText = when {
                src.isCustom -> "+WEB"
                isPreferredDefault -> "MẶC ĐỊNH"
                idx == 0 -> "CHÍNH"
                else -> "CHÍNH THỨC"
            }
            val roleBadge = TextView(this).apply {
                text = roleText
                textSize = 9f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(if (isPreferredDefault || selected) p.accentFrom else p.textMuted)
                background = ThemeManager.pillDrawable(this@MainActivity, p, active = false, 8f, liteRender = isLite)
                setPadding(ThemeManager.dp(context, 6f), ThemeManager.dp(context, 2f), ThemeManager.dp(context, 6f), ThemeManager.dp(context, 2f))
            }
            titleRow.addView(nameTv)
            titleRow.addView(roleBadge)

            val domainLabel = extractDomainLabel(src.url)
            val metaRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = ThemeManager.dp(this@MainActivity, 2f) }
            }
            val hostQualityTv = TextView(this).apply {
                text = buildString {
                    if (domainLabel.isNotBlank()) append(domainLabel).append(" • ")
                    append(src.quality)
                }
                textSize = 11f
                setTextColor(p.textMuted)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val pingTv = TextView(this).apply {
                text = " • ${src.ping}"
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(pingDisplayColor(src.ping, p))
                maxLines = 1
            }
            metaRow.addView(hostQualityTv)
            metaRow.addView(pingTv)

            textCol.addView(titleRow)
            textCol.addView(metaRow)
            if (src.desc.isNotBlank()) {
                val descTv = TextView(this).apply {
                    text = src.desc
                    textSize = 10.5f
                    setTextColor(p.textMuted)
                    alpha = 0.85f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = ThemeManager.dp(this@MainActivity, 2f) }
                }
                textCol.addView(descTv)
            }
            row.addView(textCol)

            val badge = TextView(this).apply {
                text = if (selected) "✓ Đang dùng" else "Chuyển ›"
                textSize = 10.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                if (selected) {
                    setTextColor(Color.WHITE)
                    background = ThemeManager.accentGradientDrawable(this@MainActivity, p, 10f, liteRender = isLite)
                } else {
                    setTextColor(p.textMain)
                    background = ThemeManager.pillDrawable(this@MainActivity, p, active = false, 10f, liteRender = isLite)
                }
                setPadding(ThemeManager.dp(context, 9f), ThemeManager.dp(context, 5f), ThemeManager.dp(context, 9f), ThemeManager.dp(context, 5f))
            }
            row.addView(badge)
            if (selected) activeRowView = row

            rowViews.add(row)
            sp.sourcePickerListContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = ThemeManager.dp(this@MainActivity, 8f) }
            )
        }

        sp.sourcePickerFooterRow.removeAllViews()
        val footerButtons = mutableListOf<TextView>()
        if (isChromeCollapsed) {
            val openBarBtn = TextView(this).apply {
                id = View.generateViewId()
                text = "Mở thanh điều hướng"
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(p.accentFrom)
                gravity = android.view.Gravity.CENTER
                isFocusable = true
                isClickable = true
                background = ThemeManager.pillDrawable(this@MainActivity, p, active = false, 12f, liteRender = isLite)
                setPadding(ThemeManager.dp(context, 10f), ThemeManager.dp(context, 8f), ThemeManager.dp(context, 10f), ThemeManager.dp(context, 8f))
                setOnClickListener {
                    closeSourcePickerOverlay()
                    setChromeCollapsed(false)
                }
            }
            footerButtons.add(openBarBtn)
            sp.sourcePickerFooterRow.addView(
                openBarBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = ThemeManager.dp(this@MainActivity, 6f)
                }
            )
        }
        val manageSourcesBtn = TextView(this).apply {
            id = View.generateViewId()
            text = "Quản lý nguồn Web"
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(p.textMain)
            gravity = android.view.Gravity.CENTER
            isFocusable = true
            isClickable = true
            background = ThemeManager.pillDrawable(this@MainActivity, p, active = false, 12f, liteRender = isLite)
            setPadding(ThemeManager.dp(context, 10f), ThemeManager.dp(context, 8f), ThemeManager.dp(context, 10f), ThemeManager.dp(context, 8f))
            setOnClickListener {
                closeSourcePickerOverlay()
                navigateTab(MainTab.SETTINGS)
                setSettingsSubtab(SettingsSubtab.SOURCES)
            }
        }
        footerButtons.add(manageSourcesBtn)
        sp.sourcePickerFooterRow.addView(
            manageSourcesBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        // Ràng buộc D-Pad 4 hướng bên trong hộp Chọn nguồn phim (tránh trôi focus ra ngoài trên MiTV4)
        val closeId = sp.btnCloseSourcePicker.id
        val firstRowId = rowViews.firstOrNull()?.id ?: footerButtons.first().id
        val lastRowId = rowViews.lastOrNull()?.id ?: closeId
        val firstFooterId = footerButtons.first().id

        sp.btnCloseSourcePicker.apply {
            nextFocusUpId = closeId
            nextFocusLeftId = closeId
            nextFocusRightId = closeId
            nextFocusDownId = firstRowId
        }
        rowViews.forEachIndexed { idx, row ->
            row.nextFocusLeftId = row.id
            row.nextFocusRightId = row.id
            row.nextFocusUpId = if (idx == 0) closeId else rowViews[idx - 1].id
            row.nextFocusDownId = if (idx == rowViews.lastIndex) firstFooterId else rowViews[idx + 1].id
        }
        footerButtons.forEachIndexed { idx, btn ->
            btn.nextFocusUpId = lastRowId
            btn.nextFocusDownId = btn.id
            btn.nextFocusLeftId = if (idx == 0) btn.id else footerButtons[idx - 1].id
            btn.nextFocusRightId = if (idx == footerButtons.lastIndex) btn.id else footerButtons[idx + 1].id
        }

        return activeRowView ?: rowViews.firstOrNull()
    }

    private fun closeSourcePickerOverlay() {
        val sp = sourcePickerBinding ?: return
        if (!isSourcePickerOpen && sp.floatingSourcePickerOverlay.visibility != View.VISIBLE) return
        isSourcePickerOpen = false
        releaseBackgroundFocusIfClear()
        val restoreView = lastSourceTriggerView
        lastSourceTriggerView = null
        val restoreFocus = {
            if (state.resolvedDevice == ResolvedDeviceProfile.TV &&
                !isGenrePickerOpen && !isSearchOverlayOpen
            ) {
                val ok = restoreView?.takeIf { it.isAttachedToWindow && it.isFocusable }?.requestFocus() == true
                if (!ok) binding.headerSourcePill.requestFocus()
            }
        }
        val dur = animDuration(135L)
        sp.floatingSourcePickerOverlay.animate().cancel()
        sp.floatingSourcePickerContainer.animate().cancel()
        if (dur == 0L) {
            sp.floatingSourcePickerOverlay.visibility = View.GONE
            sp.floatingSourcePickerOverlay.alpha = 1f
            sp.floatingSourcePickerContainer.apply {
                alpha = 1f; scaleX = 1f; scaleY = 1f; translationY = 0f
            }
            restoreFocus()
            return
        }
        sp.floatingSourcePickerContainer.animate()
            .alpha(0f)
            .scaleX(0.90f)
            .scaleY(0.90f)
            .setDuration(dur)
            .start()
        sp.floatingSourcePickerOverlay.animate()
            .alpha(0f)
            .setDuration(dur)
            .withEndAction {
                if (!isSourcePickerOpen) {
                    sp.floatingSourcePickerOverlay.visibility = View.GONE
                    sp.floatingSourcePickerOverlay.alpha = 1f
                    sp.floatingSourcePickerContainer.apply {
                        alpha = 1f; scaleX = 1f; scaleY = 1f; translationY = 0f
                    }
                    restoreFocus()
                }
            }
            .start()
    }

    private fun showTabFragment(tab: MainTab) {
        val fragment: Fragment = when (tab) {
            MainTab.HOME -> HomeFragment()
            MainTab.SCHEDULE -> ScheduleFragment()
            MainTab.HISTORY -> HistoryFragment()
            MainTab.FAVORITES -> FavoritesFragment()
            MainTab.SETTINGS -> SettingsFragment()
        }
        val tx = supportFragmentManager.beginTransaction()
        if (!DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)) {
            tx.setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
        }
        tx.replace(R.id.contentContainer, fragment).commit()
    }

    private fun notifyActiveFragment() {
        val current = supportFragmentManager.findFragmentById(R.id.contentContainer)
        (current as? RefreshableTab)?.refreshUi()
    }

    private fun startRealtimeTrendingSync() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(60_000L)
                    if (!state.isLoadingFeed) {
                        syncRealtimeTrendingNow(state.activeSourceId)
                    }
                }
            }
        }
    }

    private fun syncRealtimeTrendingNow(sourceId: String) {
        viewModel.syncRealtimeTrendingNow(sourceId) {
            if (isGenrePickerOpen) {
                renderGenrePickerContent()
            }
        }
    }

    private fun loadLiveDonghuaFeed(sourceId: String, retryAttempt: Int = 0, silentOnSuccess: Boolean = false) {
        viewModel.loadLiveDonghuaFeed(sourceId, retryAttempt, silentOnSuccess) { msg -> showToast(msg) }
    }

    // =====================================================
    // AppHost implementation
    // =====================================================
    override fun getState(): MainState = state
    override fun getPalette(): ThemePalette = ThemeManager.palette(
        themeWire = state.settings.theme,
        glassBlurPx = state.settings.glassBlur,
        glassOpacityPct = state.settings.glassOpacity,
        darkModeWire = state.settings.darkMode,
        isSystemDark = ThemeManager.isSystemDarkMode(this),
        liteRender = DeviceProfileResolver.shouldUseReducedMotion(
            this,
            state.resolvedDevice,
            state.settings.reducedMotion
        )
    )
    override fun getChromeInsets(): Pair<Int, Int> {
        if (state.resolvedDevice == ResolvedDeviceProfile.TV) {
            val bot = if (chromeBottomPx > 0) chromeBottomPx else insetBottomPx + ThemeManager.dp(this, 20f)
            return 0 to bot
        }
        val fallbackTop = insetTopPx + ThemeManager.dp(this, 72f)
        val fallbackBot = insetBottomPx + ThemeManager.dp(this, 92f)
        return (if (chromeTopPx > 0) chromeTopPx else fallbackTop) to
            (if (chromeBottomPx > 0) chromeBottomPx else fallbackBot)
    }

    override fun selectGenre(genreId: String) {
        if (isGenrePickerOpen) closeGenrePickerOverlay()
        viewModel.selectGenre(genreId)
    }

    override fun openGenrePickerOverlay() {
        if (isSearchOverlayOpen) closeSearchOverlay()
        if (isSourcePickerOpen) closeSourcePickerOverlay()
        if (isGenrePickerOpen) {
            closeGenrePickerOverlay()
            return
        }
        isGenrePickerOpen = true
        setBackgroundChromeFocusBlocked(true)

        val gp = ensureGenrePickerBinding()
        val p = getPalette()
        val isTv = state.resolvedDevice == ResolvedDeviceProfile.TV
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)
        gp.genrePickerScrim.setBackgroundColor(
            Color.argb(if (p.isDark) 156 else 118, 8, 12, 22)
        )
        gp.floatingGenrePickerContainer.background =
            ThemeManager.liquidGlassSheetDrawable(this, p, 22f, liteRender = isLite, elevatedOpacity = true)
        gp.txtGenrePickerTitle.setTextColor(p.textMain)
        gp.txtGenrePickerSyncStatus.setTextColor(p.accentFrom)
        gp.btnSyncGenresNow.background = ThemeManager.pillDrawable(this, p, active = false, radiusDp = 12f, liteRender = isLite)
        gp.btnSyncGenresNow.setTextColor(p.accentFrom)
        gp.btnCloseGenrePicker.background = ThemeManager.pillDrawable(this, p, active = false, radiusDp = 12f, liteRender = isLite)
        gp.btnCloseGenrePicker.setTextColor(p.textMain)

        val dm = resources.displayMetrics
        val maxAvailW = (dm.widthPixels - ThemeManager.dp(this, 24f)).coerceAtLeast(ThemeManager.dp(this, 260f))
        val targetW = when (state.resolvedDevice) {
            ResolvedDeviceProfile.MOBILE -> minOf(ThemeManager.dp(this, 390f), maxAvailW)
            ResolvedDeviceProfile.TABLET -> minOf(ThemeManager.dp(this, 500f), maxAvailW)
            ResolvedDeviceProfile.TV -> minOf(ThemeManager.dp(this, 600f), maxAvailW)
        }
        val maxH = (dm.heightPixels * 0.78f).toInt()
        val lp = gp.floatingGenrePickerContainer.layoutParams as FrameLayout.LayoutParams
        lp.width = targetW
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        lp.gravity = android.view.Gravity.CENTER
        gp.floatingGenrePickerContainer.layoutParams = lp
        (gp.genrePickerGridContainer.parent as? android.widget.ScrollView)?.let { sv ->
            sv.layoutParams = sv.layoutParams.apply {
                height = minOf(maxH, ThemeManager.dp(this@MainActivity, 440f))
            }
        }

        val focusTarget = renderGenrePickerContent()
        gp.floatingGenrePickerOverlay.visibility = View.VISIBLE
        gp.floatingGenrePickerContainer.animate().cancel()
        val dur = animDuration(165L)
        if (dur == 0L) {
            gp.floatingGenrePickerOverlay.alpha = 1f
            gp.floatingGenrePickerContainer.apply { alpha = 1f; scaleX = 1f; scaleY = 1f }
        } else {
            gp.floatingGenrePickerOverlay.alpha = 0f
            gp.floatingGenrePickerOverlay.animate().alpha(1f).setDuration(dur).start()
            gp.floatingGenrePickerContainer.apply {
                alpha = 0f
                scaleX = 0.92f
                scaleY = 0.92f
                animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(dur).start()
            }
        }
        if (isTv) focusTarget?.post { focusTarget.requestFocus() }
        // Đồng bộ nền theo thời gian thực ngay khi mở bảng Thể loại phim
        syncRealtimeTrendingNow(state.activeSourceId)
    }

    private fun renderGenrePickerContent(): View? {
        val gp = genrePickerBinding ?: return null
        val p = getPalette()
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)
        val srcName = state.sources.firstOrNull { it.id == state.activeSourceId }?.name ?: state.activeSourceId
        val syncTimeStr = if (state.genresLastSyncAtMs > 0L) {
            android.text.format.DateFormat.format("HH:mm:ss", java.util.Date(state.genresLastSyncAtMs)).toString()
        } else {
            "Đang kết nối"
        }
        gp.txtGenrePickerSyncStatus.text = "🟢 Đồng bộ từ $srcName • $syncTimeStr"

        val cols = when (state.resolvedDevice) {
            ResolvedDeviceProfile.MOBILE -> 2
            ResolvedDeviceProfile.TABLET -> 3
            ResolvedDeviceProfile.TV -> 4
        }
        val gap = ThemeManager.dp(this, 7f)
        val container = gp.genrePickerGridContainer
        container.removeAllViews()

        val list = state.genres.ifEmpty { com.hoathinh3d.donghua.data.model.InitialData.GENRES_DATA }
        var focusTarget: View? = null
        val rowsList = list.chunked(cols)
        val cellGrid = ArrayList<List<TextView?>>(rowsList.size)

        rowsList.forEachIndexed { rIdx, rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (rIdx > 0) topMargin = gap }
            }
            val rowCells = ArrayList<TextView?>(cols)
            for (c in 0 until cols) {
                val item = rowItems.getOrNull(c)
                if (item != null) {
                    val active = state.selectedGenre == item.id
                    val displayLabel = if (item.id == "Tất cả") "Tất cả phim" else item.label
                    val chip = TextView(this).apply {
                        id = View.generateViewId()
                        text = if (active) "✓ $displayLabel" else displayLabel
                        textSize = 12f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                        setTextColor(if (active) Color.WHITE else p.textMain)
                        background = ThemeManager.pillDrawable(this@MainActivity, p, active = active, radiusDp = 14f, liteRender = isLite)
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        isFocusable = true
                        isClickable = true
                        val padH = ThemeManager.dp(context, 10f)
                        val padV = ThemeManager.dp(context, 9f)
                        setPadding(padH, padV, padH, padV)
                        setOnFocusChangeListener { v, hasFocus ->
                            if (hasFocus) v.requestRectangleOnScreen(android.graphics.Rect(0, 0, v.width, v.height), false)
                        }
                        setOnClickListener { selectGenre(item.id) }
                    }
                    if (active) focusTarget = chip
                    if (focusTarget == null) focusTarget = chip
                    rowCells.add(chip)
                    row.addView(
                        chip,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (c > 0) marginStart = gap
                        }
                    )
                } else {
                    rowCells.add(null)
                    row.addView(
                        View(this),
                        LinearLayout.LayoutParams(0, 0, 1f).apply {
                            if (c > 0) marginStart = gap
                        }
                    )
                }
            }
            cellGrid.add(rowCells)
            container.addView(row)
        }

        // Gắn D-Pad 4 hướng bên trong bảng Thể loại phim (MiTV4)
        val syncId = gp.btnSyncGenresNow.id
        val closeId = gp.btnCloseGenrePicker.id
        val firstCellId = cellGrid.firstOrNull()?.firstOrNull()?.id ?: syncId
        gp.btnSyncGenresNow.apply {
            nextFocusUpId = syncId
            nextFocusLeftId = syncId
            nextFocusRightId = closeId
            nextFocusDownId = firstCellId
        }
        gp.btnCloseGenrePicker.apply {
            nextFocusUpId = closeId
            nextFocusLeftId = syncId
            nextFocusRightId = closeId
            nextFocusDownId = firstCellId
        }
        cellGrid.forEachIndexed { rIdx, rowCells ->
            rowCells.forEachIndexed { cIdx, cell ->
                if (cell != null) {
                    val leftCell = (cIdx - 1 downTo 0).firstNotNullOfOrNull { rowCells.getOrNull(it) } ?: cell
                    val rightCell = (cIdx + 1 until cols).firstNotNullOfOrNull { rowCells.getOrNull(it) } ?: cell
                    val upCell = if (rIdx == 0) {
                        if (cIdx >= cols / 2) gp.btnCloseGenrePicker else gp.btnSyncGenresNow
                    } else {
                        cellGrid[rIdx - 1].getOrNull(cIdx) ?: cellGrid[rIdx - 1].filterNotNull().lastOrNull() ?: gp.btnSyncGenresNow
                    }
                    val downCell = if (rIdx == cellGrid.lastIndex) {
                        cell
                    } else {
                        cellGrid[rIdx + 1].getOrNull(cIdx) ?: cellGrid[rIdx + 1].filterNotNull().lastOrNull() ?: cell
                    }
                    cell.nextFocusLeftId = leftCell.id
                    cell.nextFocusRightId = rightCell.id
                    cell.nextFocusUpId = upCell.id
                    cell.nextFocusDownId = downCell.id
                }
            }
        }
        return focusTarget
    }

    private fun closeGenrePickerOverlay() {
        val gp = genrePickerBinding ?: return
        if (!isGenrePickerOpen && gp.floatingGenrePickerOverlay.visibility != View.VISIBLE) return
        isGenrePickerOpen = false
        releaseBackgroundFocusIfClear()
        val dur = animDuration(130L)
        gp.floatingGenrePickerOverlay.animate().cancel()
        gp.floatingGenrePickerContainer.animate().cancel()
        if (dur == 0L) {
            gp.floatingGenrePickerOverlay.visibility = View.GONE
            gp.floatingGenrePickerOverlay.alpha = 1f
            gp.floatingGenrePickerContainer.apply { alpha = 1f; scaleX = 1f; scaleY = 1f }
            return
        }
        gp.floatingGenrePickerContainer.animate()
            .alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(dur).start()
        gp.floatingGenrePickerOverlay.animate()
            .alpha(0f)
            .setDuration(dur)
            .withEndAction {
                if (!isGenrePickerOpen) {
                    gp.floatingGenrePickerOverlay.visibility = View.GONE
                    gp.floatingGenrePickerOverlay.alpha = 1f
                    gp.floatingGenrePickerContainer.apply { alpha = 1f; scaleX = 1f; scaleY = 1f }
                }
            }
            .start()
    }

    override fun syncWebGenresNow() {
        val srcName = state.sources.firstOrNull { it.id == state.activeSourceId }?.name ?: state.activeSourceId
        genrePickerBinding?.txtGenrePickerSyncStatus?.text = "Đang đồng bộ từ $srcName..."
        viewModel.syncWebGenresNow { syncedName ->
            if (isGenrePickerOpen) renderGenrePickerContent()
            showToast("Đã đồng bộ thể loại & phim mới từ $syncedName")
        }
    }

    override fun setCatalogStatusFilter(filter: CatalogStatusFilter) {
        viewModel.setCatalogStatusFilter(filter)
    }

    override fun setCatalogAudioFilter(filter: CatalogAudioFilter) {
        viewModel.setCatalogAudioFilter(filter)
    }

    override fun setCatalogSortMode(mode: CatalogSortMode) {
        viewModel.setCatalogSortMode(mode)
    }

    override fun resetHomeLatestFilter() {
        viewModel.resetHomeLatestFilter()
    }

    override fun resetCatalogFilters() {
        viewModel.resetCatalogFilters()
    }

    override fun setSearchSourceFilter(sourceName: String?) {
        viewModel.setSearchSourceFilter(sourceName)
    }

    override fun loadMoreCatalog() {
        viewModel.loadMoreCatalog()
    }

    override fun selectSource(sourceId: String) {
        updateSettings { it.copy(preferredSource = sourceId) }
        viewModel.selectSource(sourceId) { msg -> showToast(msg) }
    }

    override fun openMovieDetail(movie: DonghuaMovie) {
        startActivity(MovieDetailActivity.createIntent(this, movie))
    }

    override fun quickPlayMovie(movie: DonghuaMovie, episode: Int, serverIdx: Int, resumeTimeSec: Double) {
        startActivity(PlayerActivity.createIntent(this, movie, episode, serverIdx, resumeTimeSec))
    }

    override fun resolveMovieForProgress(progress: WatchProgress): DonghuaMovie =
        viewModel.resolveMovieForProgress(progress)

    override fun toggleFavorite(movieId: String) {
        val isFav = viewModel.toggleFavorite(movieId)
        updateBottomNavUi()
        showToast(getString(if (isFav) R.string.detail_added_favorite_toast else R.string.detail_removed_favorite_toast))
    }

    override fun checkFavoritesNewEpisodes() {
        viewModel.checkFavoritesNewEpisodes { msg -> showToast(msg) }
    }

    override fun playOfflineRecord(record: OfflineEpisodeRecord) {
        val existing = state.allMovies.firstOrNull { it.id == record.donghuaId }
        val offlineServer = ServerGroup(
            serverName = "${record.serverName} (Offline)",
            episodes = listOf(
                com.hoathinh3d.donghua.data.model.EpisodeItem(
                    name = record.episodeName,
                    slug = "tap-${record.episodeNum}",
                    linkM3u8 = record.streamUrl
                )
            )
        )
        val movieToPlay = existing?.copy(serverGroups = listOf(offlineServer)) ?: DonghuaMovie(
            id = record.donghuaId,
            title = record.title,
            originalTitle = "Phát từ bộ nhớ đệm Offline",
            studio = "Offline Cache",
            latestEp = record.episodeNum,
            totalEp = record.episodeNum,
            rating = 9.8,
            views = "Offline",
            viewsNum = 0.0,
            quality = "Offline HLS",
            audioModes = listOf("Thuyết Minh"),
            sources = listOf("Offline"),
            genres = listOf("Tu Tiên"),
            scheduleDay = "Chủ Nhật",
            scheduleTime = "00:00",
            poster = record.poster,
            streamIndex = 0,
            serverGroups = listOf(offlineServer)
        )
        quickPlayMovie(movieToPlay, record.episodeNum, 0)
    }

    override fun removeOfflineRecord(key: String) {
        HlsOfflineManager.removeOfflineEpisode(this, key)
        viewModel.updateState { it.copy(offlineEpisodes = PrefsStore.getOfflineEpisodes()) }
        showToast("Đã xóa bản lưu offline")
    }

    override fun removeHistoryItem(donghuaId: String) {
        viewModel.removeHistoryItem(donghuaId)
        showToast("Đã xóa phim khỏi lịch sử xem")
    }

    override fun removeHistoryItems(donghuaIds: Collection<String>, toastMessage: String) {
        viewModel.removeHistoryItems(donghuaIds)
        if (toastMessage.isNotBlank()) {
            showToast(toastMessage)
        }
    }

    override fun clearHistory() {
        viewModel.clearHistory()
        showToast("Đã xóa toàn bộ lịch sử xem")
    }

    override fun clearSearch() {
        searchOverlayBinding?.editSearch?.setText("")
        viewModel.clearSearch()
    }

    private fun toggleQuickDarkMode() {
        val isCurrentlyDark = getPalette().isDark
        val nextPreset = if (isCurrentlyDark) {
            com.hoathinh3d.donghua.data.model.ThemePreset.PEARL
        } else {
            com.hoathinh3d.donghua.data.model.ThemePreset.DARK
        }
        val nextDarkWire = if (nextPreset == com.hoathinh3d.donghua.data.model.ThemePreset.DARK) "dark" else "light"
        updateSettings { it.copy(theme = nextPreset.wireValue, darkMode = nextDarkWire) }
        showToast("Đã bật: ${nextPreset.displayName}")
    }

    private fun showQuickThemePickerDialog() {
        val presets = com.hoathinh3d.donghua.data.model.ThemePreset.entries
        val labels = presets.map { "${it.displayName} — ${it.desc}" }.toTypedArray()
        val curIdx = if (getPalette().isDark) 1 else 0
        AlertDialog.Builder(this)
            .setTitle("Chọn Chế Độ Giao Diện")
            .setSingleChoiceItems(labels, curIdx) { dlg, which ->
                val picked = presets[which]
                val nextDark = if (picked == com.hoathinh3d.donghua.data.model.ThemePreset.DARK) "dark" else "light"
                updateSettings { it.copy(theme = picked.wireValue, darkMode = nextDark) }
                showToast("Đã chuyển giao diện: ${picked.displayName}")
                dlg.dismiss()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showExitConfirmDialog() {
        val p = getPalette()
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(this, state.resolvedDevice, state.settings.reducedMotion)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = ThemeManager.dp(context, 22f)
            setPadding(pad, pad, pad, pad)
            background = ThemeManager.liquidGlassSheetDrawable(context, p, 24f, liteRender = isLite, elevatedOpacity = true)
        }
        val titleTv = TextView(this).apply {
            text = "Thoát Hoạt Hình 3D?"
            textSize = 17.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(p.textMain)
        }
        val msgTv = TextView(this).apply {
            text = if (state.settings.autoClearCacheOnExit) {
                "Tiến độ xem và lịch sử đã được lưu an toàn. Bộ nhớ đệm tạm sẽ tự động được dọn sạch khi thoát."
            } else {
                "Tiến độ xem, lịch sử và bộ nhớ đệm HLS của bạn đã được lưu an toàn."
            }
            textSize = 13f
            setTextColor(p.textMuted)
            setPadding(0, ThemeManager.dp(context, 8f), 0, ThemeManager.dp(context, 18f))
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
        }
        val dialog = AlertDialog.Builder(this).setView(box).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        val padH = ThemeManager.dp(this, 18f)
        val stayBtn = android.widget.Button(this).apply {
            text = "Ở lại"
            isAllCaps = false
            textSize = 13.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(p.textMain)
            setPadding(padH, 0, padH, 0)
            background = ThemeManager.pillDrawable(context, p, active = false, radiusDp = 14f, liteRender = isLite)
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        val exitBtn = android.widget.Button(this).apply {
            text = "Thoát ứng dụng"
            isAllCaps = false
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(ThemeManager.dp(context, 22f), 0, ThemeManager.dp(context, 22f), 0)
            background = ThemeManager.dangerGradientDrawable(context, p, 14f, liteRender = isLite)
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                finishAndRemoveTask()
            }
        }
        val stayId = View.generateViewId()
        val exitId = View.generateViewId()
        stayBtn.id = stayId
        exitBtn.id = exitId
        stayBtn.nextFocusRightId = exitId
        exitBtn.nextFocusLeftId = stayId
        val btnH = ThemeManager.dp(this, 46f)
        btnRow.addView(
            stayBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, btnH).apply {
                marginEnd = ThemeManager.dp(this@MainActivity, 12f)
            }
        )
        btnRow.addView(
            exitBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, btnH)
        )
        box.addView(titleTv)
        box.addView(msgTv)
        box.addView(btnRow)
        dialog.show()
        exitBtn.post { exitBtn.requestFocus() }
    }

    override fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModel.updateSettings({ DeviceProfileResolver.resolve(this, it) }, transform)
        applyThemeAndDeviceLayout()
        notifyActiveFragment()
    }

    override fun refreshSources() {
        val fallbackSrc = viewModel.refreshSources()
        if (fallbackSrc != null) {
            selectSource(fallbackSrc)
            return
        }
        setupSourceSpinner()
    }

    override fun refreshCustomMovies() {
        viewModel.refreshCustomMovies()
    }

    override fun reloadAllPersistedState() {
        val sourceChanged = viewModel.reloadAllPersistedState { DeviceProfileResolver.resolve(this, it) }
        applyThemeAndDeviceLayout()
        updateBottomNavUi()
        notifyActiveFragment()
        if (sourceChanged) {
            loadLiveDonghuaFeed(state.activeSourceId)
        }
    }

    override fun reloadActiveSourceFeed() {
        loadLiveDonghuaFeed(state.activeSourceId)
    }

    override fun updateUser(user: UserProfile?) {
        PrefsStore.saveUser(user)
        viewModel.updateState { it.copy(user = user) }
    }

    override fun openGoogleLoginDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = ThemeManager.dp(context, 16f)
            setPadding(p, p, p, p)
        }
        val current = state.user
        val nameInput = EditText(this).apply {
            hint = "Tên hiển thị (VD: Đạo Hữu Tu Tiên)"
            if (current != null) setText(current.name)
        }
        val emailInput = EditText(this).apply {
            hint = "Email đồng bộ (VD: tenban@gmail.com)"
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            if (current != null) setText(current.email)
        }
        box.addView(nameInput)
        box.addView(emailInput)

        AlertDialog.Builder(this)
            .setTitle(if (current == null) "Liên kết Email Đồng Bộ" else "Cập nhật Email Đồng Bộ")
            .setMessage("Sao lưu lịch sử xem, yêu thích, cài đặt & gửi mã đồng bộ qua tài khoản Email")
            .setView(box)
            .setNegativeButton("Hủy", null)
            .setPositiveButton("Lưu & Đồng bộ") { _, _ ->
                val finalName = nameInput.text.toString().trim().ifEmpty { "Đạo Hữu Tu Tiên" }
                val rawEmail = emailInput.text.toString().trim()
                val finalEmail = if (rawEmail.contains("@") && rawEmail.contains(".")) {
                    rawEmail
                } else if (rawEmail.isEmpty()) {
                    "daohuu.donghua3d@gmail.com"
                } else {
                    "$rawEmail@gmail.com"
                }
                val newUser = UserProfile(
                    name = finalName,
                    email = finalEmail,
                    avatar = finalName.first().uppercaseChar().toString(),
                    lastSync = System.currentTimeMillis()
                )
                PrefsStore.saveUser(newUser)
                val ts = PrefsStore.saveCloudSnapshot()
                val synced = newUser.copy(lastSync = ts)
                PrefsStore.saveUser(synced)
                viewModel.updateState { it.copy(user = synced) }
                showToast("Đã liên kết Email ${synced.email} & sao lưu dữ liệu!")
            }
            .show()
    }

    private fun onRemoteDomainsMaybeChanged(beforeUrl: String?, forceReloadIfChanged: Boolean = true) {
        viewModel.refreshSources()
        val afterUrl = state.sources.firstOrNull { it.id == state.activeSourceId }?.url
        if (!beforeUrl.isNullOrBlank() && !afterUrl.isNullOrBlank() && !beforeUrl.equals(afterUrl, ignoreCase = true)) {
            com.hoathinh3d.donghua.core.AppCacheRegistry.onTrimMemory(clearAll = true)
            if (forceReloadIfChanged) {
                loadLiveDonghuaFeed(state.activeSourceId, silentOnSuccess = true)
                showToast("Đã đồng bộ tên miền nguồn mới nhất")
            }
        }
    }

    private suspend fun syncRemoteDomainsQuietly() {
        val manifestUrl = com.hoathinh3d.donghua.core.AppUpdateChecker.resolveEffectiveManifestUrl(
            state.settings.updateManifestUrl
        )
        val beforeUrl = state.sources.firstOrNull { it.id == state.activeSourceId }?.url
        val res = withContext(Dispatchers.IO) {
            com.hoathinh3d.donghua.core.AppUpdateChecker.syncRemoteSourceDomains(manifestUrl)
        }
        if (res.ok && res.sourcesChanged && !isFinishing && !isDestroyed) {
            onRemoteDomainsMaybeChanged(beforeUrl, forceReloadIfChanged = true)
        }
    }

    override fun syncRemoteDomainsManual() {
        val manifestUrl = com.hoathinh3d.donghua.core.AppUpdateChecker.resolveEffectiveManifestUrl(
            state.settings.updateManifestUrl
        )
        val beforeUrl = state.sources.firstOrNull { it.id == state.activeSourceId }?.url
        showToast("Đang đồng bộ tên miền nguồn từ máy chủ...")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                com.hoathinh3d.donghua.core.AppUpdateChecker.syncRemoteSourceDomains(manifestUrl)
            }
            if (isFinishing || isDestroyed) return@launch
            when {
                !res.ok -> showToast("Chưa thể đồng bộ tên miền: ${res.errorReason ?: "Lỗi mạng"}")
                res.sourcesChanged -> {
                    onRemoteDomainsMaybeChanged(beforeUrl, forceReloadIfChanged = true)
                    showToast("Đã cập nhật tên miền mới (${res.domainsCount} nguồn)!")
                }
                else -> showToast("Tên miền các nguồn đang ở bản mới nhất (${res.domainsCount} nguồn)")
            }
        }
    }

    override fun checkAppUpdate(manual: Boolean) {
        val manifestUrl = com.hoathinh3d.donghua.core.AppUpdateChecker.resolveEffectiveManifestUrl(
            state.settings.updateManifestUrl
        )
        val beforeUrl = state.sources.firstOrNull { it.id == state.activeSourceId }?.url

        if (manifestUrl.substringBefore('?').endsWith(".apk", ignoreCase = true)) {
            if (manual) {
                val directManifest = com.hoathinh3d.donghua.core.UpdateManifest(
                    versionCode = BuildConfig.VERSION_CODE + 1,
                    versionName = "Mới (APK trực tiếp)",
                    apkUrl = manifestUrl,
                    changelog = "Tải và cài đặt trực tiếp từ URL đã cấu hình."
                )
                showAvailableUpdateDialog(directManifest)
            }
            return
        }

        if (manual) {
            showToast("Đang kiểm tra phiên bản mới trên GitHub...")
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                com.hoathinh3d.donghua.core.AppUpdateChecker.checkForUpdate(manifestUrl)
            }
            if (isFinishing || isDestroyed) return@launch
            onRemoteDomainsMaybeChanged(beforeUrl, forceReloadIfChanged = true)
            when (result) {
                is com.hoathinh3d.donghua.core.UpdateCheckResult.Available -> {
                    showAvailableUpdateDialog(result.manifest)
                }
                is com.hoathinh3d.donghua.core.UpdateCheckResult.UpToDate -> {
                    if (manual) {
                        showToast("Bạn đang dùng phiên bản mới nhất trên Git (v${result.currentVersion}, build ${BuildConfig.VERSION_CODE})")
                    }
                }
                is com.hoathinh3d.donghua.core.UpdateCheckResult.NotConfigured -> {
                    if (manual) showToast(result.reason)
                }
                is com.hoathinh3d.donghua.core.UpdateCheckResult.Error -> {
                    if (manual) showToast(result.reason)
                }
            }
        }
    }

    private fun showAvailableUpdateDialog(manifest: com.hoathinh3d.donghua.core.UpdateManifest) {
        if (isFinishing || isDestroyed) return
        val note = manifest.changelog.ifBlank { "Cải thiện hiệu năng & sửa lỗi." }
        val shaNote = if (manifest.sha256.isNotBlank()) {
            "\n• Xác thực SHA-256: Bật (${manifest.sha256.take(12)}...)"
        } else ""
        AlertDialog.Builder(this)
            .setTitle("Có phiên bản mới: v${manifest.versionName}")
            .setMessage(
                "Hiện tại: v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})\n" +
                    "Mới nhất: v${manifest.versionName} (build ${manifest.versionCode})$shaNote\n\n$note"
            )
            .setNegativeButton("Để sau", null)
            .setPositiveButton("Tải & Cài đặt") { _, _ ->
                startDownloadAndInstallUpdate(manifest)
            }
            .show()
    }

    private fun startDownloadAndInstallUpdate(manifest: com.hoathinh3d.donghua.core.UpdateManifest) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            pendingInstallManifest = manifest
            AlertDialog.Builder(this)
                .setTitle("Cấp quyền cài đặt APK")
                .setMessage("Android yêu cầu bật quyền 'Cài đặt ứng dụng không rõ nguồn gốc' cho HoatHinh3D để tự cập nhật. Sau khi bật và quay lại, app sẽ tự tải về và cài đặt ngay.")
                .setNegativeButton("Hủy") { _, _ -> pendingInstallManifest = null }
                .setPositiveButton("Mở Cài đặt") { _, _ ->
                    runCatching {
                        startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                android.net.Uri.parse("package:$packageName")
                            )
                        )
                    }.onFailure {
                        pendingInstallManifest = null
                        showToast("Vui lòng bật quyền Cài đặt nguồn không xác định trong Cài đặt hệ thống")
                    }
                }
                .show()
            return
        }

        pendingInstallManifest = null
        val statusTv = android.widget.TextView(this).apply {
            text = "Đang tải v${manifest.versionName} từ GitHub..."
            val p = ThemeManager.dp(context, 16f)
            setPadding(p, p, p, p)
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Đang tải bản cập nhật")
            .setView(statusTv)
            .setCancelable(false)
            .create()
        progressDialog.show()

        lifecycleScope.launch {
            val dlResult = withContext(Dispatchers.IO) {
                com.hoathinh3d.donghua.core.AppUpdateChecker.downloadApkDetailed(
                    this@MainActivity,
                    manifest
                ) { pct, downloaded, total ->
                    val dlMb = String.format(java.util.Locale.US, "%.1f", downloaded / (1024.0 * 1024.0))
                    val line = if (pct >= 0 && total > 0L) {
                        val totalMb = String.format(java.util.Locale.US, "%.1f", total / (1024.0 * 1024.0))
                        "Đang tải v${manifest.versionName}... $pct% ($dlMb / $totalMb MB)"
                    } else {
                        "Đang tải v${manifest.versionName}... $dlMb MB"
                    }
                    runOnUiThread {
                        if (progressDialog.isShowing) {
                            statusTv.text = line
                        }
                    }
                }
            }
            val apkFile = when (dlResult) {
                is com.hoathinh3d.donghua.core.ApkDownloadResult.Success -> dlResult.file
                is com.hoathinh3d.donghua.core.ApkDownloadResult.Failure -> {
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    showOtaFailureDialog(manifest, dlResult.userMessage, dlResult.technicalDetail, dlResult.fallbackBrowserUrl)
                    return@launch
                }
            }
            if (!apkFile.exists()) {
                if (progressDialog.isShowing) progressDialog.dismiss()
                showOtaFailureDialog(manifest, "Tệp APK đã tải không còn trên bộ nhớ tạm.", "File missing", manifest.apkUrl)
                return@launch
            }
            if (manifest.sha256.isNotBlank()) {
                if (progressDialog.isShowing) {
                    statusTv.text = "Đang xác thực toàn vẹn SHA-256..."
                }
                val validSha = withContext(Dispatchers.IO) {
                    com.hoathinh3d.donghua.core.AppUpdateChecker.verifySha256(apkFile, manifest.sha256)
                }
                if (!validSha) {
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    runCatching { apkFile.delete() }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Lỗi bảo mật cập nhật")
                        .setMessage("Tệp APK tải về không khớp mã kiểm tra toàn vẹn SHA-256. Đã hủy cài đặt để đảm bảo an toàn.")
                        .setPositiveButton("Thử tải lại") { _, _ ->
                            startDownloadAndInstallUpdate(manifest)
                        }
                        .setNegativeButton("Đóng", null)
                        .show()
                    return@launch
                }
            }
            if (progressDialog.isShowing) {
                progressDialog.dismiss()
            }
            com.hoathinh3d.donghua.core.AppCacheCleanupManager.preserveUpdateApk = true
            val primaryLaunch = runCatching {
                startActivity(
                    com.hoathinh3d.donghua.core.AppUpdateChecker.buildInstallIntent(
                        this@MainActivity,
                        apkFile
                    )
                )
            }
            if (primaryLaunch.isFailure) {
                val fallbackLaunch = runCatching {
                    startActivity(
                        com.hoathinh3d.donghua.core.AppUpdateChecker.buildFallbackInstallIntent(
                            this@MainActivity,
                            apkFile
                        )
                    )
                }
                if (fallbackLaunch.isFailure) {
                    val errMsg = primaryLaunch.exceptionOrNull()?.message
                        ?: fallbackLaunch.exceptionOrNull()?.message
                        ?: "Thiết bị chặn cài đặt tự động"
                    showInstallPermissionOrFallbackDialog(manifest, errMsg)
                }
            }
        }
    }

    private fun openExternalDownloadUrl(url: String) {
        val launched = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        }
        if (launched.isFailure) {
            showToast("Không có trình duyệt trên thiết bị để mở liên kết tải APK.")
        }
    }

    private fun showOtaFailureDialog(
        manifest: com.hoathinh3d.donghua.core.UpdateManifest,
        userMessage: String,
        technicalDetail: String,
        browserUrl: String
    ) {
        if (isFinishing || isDestroyed) return
        val detailNote = if (technicalDetail.isNotBlank()) "\n\nChi tiết: $technicalDetail" else ""
        AlertDialog.Builder(this)
            .setTitle("Không tải được bản cập nhật")
            .setMessage(
                "$userMessage$detailNote\n\nBạn có thể bấm 'Thử lại' hoặc chọn 'Mở trình duyệt' để tải trực tiếp tệp HoatHinh3d.apk."
            )
            .setPositiveButton("Thử lại") { _, _ ->
                startDownloadAndInstallUpdate(manifest)
            }
            .setNeutralButton("Mở trình duyệt") { _, _ ->
                openExternalDownloadUrl(browserUrl)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showInstallPermissionOrFallbackDialog(
        manifest: com.hoathinh3d.donghua.core.UpdateManifest,
        errMsg: String
    ) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Không mở được trình cài đặt APK")
            .setMessage(
                "Lỗi: $errMsg\n\nNếu đang dùng MiTV4 / Android 6, hãy kiểm tra bật 'Nguồn không xác định' trong Cài đặt -> Bảo mật, hoặc tải bằng trình duyệt."
            )
            .setPositiveButton("Mở Bảo mật") { _, _ ->
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
                }.onFailure {
                    showToast("Vui lòng vào Cài đặt hệ thống -> Bảo mật -> Bật Nguồn không xác định")
                }
            }
            .setNeutralButton("Mở trình duyệt") { _, _ ->
                openExternalDownloadUrl(manifest.apkUrl)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    override fun navigateTab(tab: MainTab) {
        closeSearchOverlay()
        closeGenrePickerOverlay()
        closeSourcePickerOverlay()
        if (state.activeTab == tab) {
            setChromeCollapsed(false)
            if (tab == MainTab.SETTINGS &&
                state.resolvedDevice == ResolvedDeviceProfile.MOBILE &&
                state.isSettingsDetailOpen
            ) {
                closeSettingsDetail()
            }
            return
        }
        viewModel.navigateTab(tab)
        setChromeCollapsed(false)
        updateBottomNavUi()
        showTabFragment(tab)
    }

    override fun setSettingsSubtab(subtab: SettingsSubtab) {
        viewModel.setSettingsSubtab(subtab)
    }

    override fun closeSettingsDetail() {
        viewModel.closeSettingsDetail()
    }

    override fun openSamplePlayer() {
        val latestProg = state.watchHistory.values.maxByOrNull { it.updatedAt }
        if (latestProg != null) {
            quickPlayMovie(resolveMovieForProgress(latestProg), latestProg.episode, -1, latestProg.currentTime)
            return
        }
        val first = state.allMovies.firstOrNull()
        if (first != null) {
            quickPlayMovie(first, 1, -1)
        } else {
            showToast("Đang nạp kho phim, vui lòng thử lại sau giây lát!")
        }
    }

    override fun showToast(msg: String) {
        binding.toastBanner.text = "✓ $msg"
        binding.toastBanner.visibility = View.VISIBLE
        toastHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { binding.toastBanner.visibility = View.GONE }
        toastHideRunnable = r
        mainHandler.postDelayed(r, 3000L)
    }

    override fun onDestroy() {
        PrefsStore.flushPendingWrites()
        mainHandler.removeCallbacksAndMessages(null)
        LanSyncManager.stopLanSyncServer()
        if (isFinishing) {
            if (state.settings.autoClearCacheOnExit) {
                com.hoathinh3d.donghua.core.AppExitCleanupService.syncState(applicationContext, false)
                com.hoathinh3d.donghua.core.AppCacheCleanupManager.clearOnAppExit(applicationContext, waitShortMs = 450L)
            } else {
                com.hoathinh3d.donghua.core.AppCacheCleanupManager.clearPendingFlag(applicationContext)
            }
        }
        super.onDestroy()
    }

    companion object {
        val HOT_KEYWORDS = listOf(
            "Đấu Phá Thương Khung",
            "Tiên Nghịch",
            "Thế Giới Hoàn Mỹ",
            "Thôn Phệ Tinh Không",
            "Già Thiên",
            "Phàm Nhân Tu Tiên",
            "Bách Luyện Thành Thần",
            "Vạn Giới Độc Tôn",
            "Tuyệt Thế Đường Môn",
            "Nhất Niệm Vĩnh Hằng"
        )
    }
}

interface RefreshableTab {
    fun refreshUi()
}

interface ChromeInsetsListener {
    fun onChromeInsetsChanged(topPx: Int, bottomPx: Int)
}
