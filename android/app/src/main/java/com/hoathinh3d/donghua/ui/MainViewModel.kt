package com.hoathinh3d.donghua.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.data.model.AppSettings
import com.hoathinh3d.donghua.data.model.CatalogAudioFilter
import com.hoathinh3d.donghua.data.model.CatalogSortMode
import com.hoathinh3d.donghua.data.model.CatalogStatusFilter
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.DonghuaSource
import com.hoathinh3d.donghua.data.model.FavoriteEpisodeMeta
import com.hoathinh3d.donghua.data.model.GenreItem
import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.model.OfflineEpisodeRecord
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.SettingsSubtab
import com.hoathinh3d.donghua.data.model.UserProfile
import com.hoathinh3d.donghua.data.model.WatchProgress
import com.hoathinh3d.donghua.data.source.MovieRepository
import com.hoathinh3d.donghua.data.source.VietnameseSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainState(
    val activeTab: MainTab = MainTab.HOME,
    val settingsSubtab: SettingsSubtab = SettingsSubtab.PLAYER,
    val isSettingsDetailOpen: Boolean = false,
    val sources: List<DonghuaSource> = emptyList(),
    val activeSourceId: String = "YanHH3DNow",
    val genres: List<GenreItem> = InitialData.GENRES_DATA,
    val selectedGenre: String = "Tất cả",
    val genresLastSyncAtMs: Long = 0L,
    val searchQuery: String = "",
    val favorites: List<String> = emptyList(),
    val favoriteMoviesMap: Map<String, DonghuaMovie> = emptyMap(),
    val favoriteMetaMap: Map<String, FavoriteEpisodeMeta> = emptyMap(),
    val offlineEpisodes: Map<String, OfflineEpisodeRecord> = emptyMap(),
    val watchHistory: Map<String, WatchProgress> = emptyMap(),
    val allMovies: List<DonghuaMovie> = emptyList(),
    val trendingTop10: List<DonghuaMovie> = emptyList(),
    val activeGenreMovies: List<DonghuaMovie>? = null,
    val statusCatalogMovies: List<DonghuaMovie>? = null,
    val remoteSearchResults: List<DonghuaMovie> = emptyList(),
    val catalogStatusFilter: CatalogStatusFilter = CatalogStatusFilter.ALL,
    val catalogAudioFilter: CatalogAudioFilter = CatalogAudioFilter.ALL,
    val catalogSortMode: CatalogSortMode = CatalogSortMode.DEFAULT,
    val searchSourceFilter: String? = null,
    val catalogPage: Int = 1,
    val catalogTotalPages: Int = 1,
    val statusPage: Int = 1,
    val statusTotalPages: Int = 1,
    val genrePage: Int = 1,
    val genreTotalPages: Int = 1,
    val isLoadingFeed: Boolean = false,
    val isLoadingGenre: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isSearching: Boolean = false,
    val isCheckingFavUpdates: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val user: UserProfile? = null,
    val resolvedDevice: ResolvedDeviceProfile = ResolvedDeviceProfile.MOBILE
) {
    val activeCatalogPage: Int
        get() = when {
            selectedGenre != "Tất cả" -> genrePage
            catalogStatusFilter != CatalogStatusFilter.ALL && statusCatalogMovies != null -> statusPage
            else -> catalogPage
        }
    val activeCatalogTotalPages: Int
        get() = when {
            selectedGenre != "Tất cả" -> genreTotalPages
            catalogStatusFilter != CatalogStatusFilter.ALL && statusCatalogMovies != null -> statusTotalPages
            else -> catalogTotalPages
        }
    val hasMoreCatalogPages: Boolean
        get() = searchQuery.trim().isEmpty() && activeCatalogPage < activeCatalogTotalPages
}

class MainViewModel : ViewModel() {

    private val _state = MutableStateFlow(MainState())
    val stateFlow: StateFlow<MainState> = _state.asStateFlow()
    val currentState: MainState get() = _state.value

    private var initialized = false
    private var feedJob: Job? = null
    private var searchJob: Job? = null
    private var genreJob: Job? = null
    private var statusFilterJob: Job? = null
    private var loadMoreJob: Job? = null
    private var prefetchJob: Job? = null
    private var realtimeTrendingJob: Job? = null
    var lastRealtimeSyncMs: Long = 0L

    fun initIfNeeded(deviceResolver: (String?) -> ResolvedDeviceProfile): Boolean {
        if (initialized) return false
        initialized = true
        val loadedSources = PrefsStore.getSources()
        val savedSettings = PrefsStore.getSettings()
        val preferredOk = loadedSources.firstOrNull { it.id == savedSettings.preferredSource && it.enabled }
        val initialSource = preferredOk?.id
            ?: loadedSources.firstOrNull { it.enabled }?.id
            ?: loadedSources.firstOrNull()?.id
            ?: "YanHH3DNow"

        _state.value = MainState(
            sources = loadedSources,
            activeSourceId = initialSource,
            settings = savedSettings,
            favorites = PrefsStore.getFavorites(),
            favoriteMoviesMap = PrefsStore.getFavoriteMoviesMap(),
            favoriteMetaMap = PrefsStore.getFavoriteMetaMap(),
            offlineEpisodes = PrefsStore.getOfflineEpisodes(),
            watchHistory = PrefsStore.getHistory(),
            allMovies = PrefsStore.getAllMovies(),
            user = PrefsStore.getUser(),
            resolvedDevice = deviceResolver(savedSettings.deviceMode)
        )
        return true
    }

    fun syncFromPrefsOnResume(): Boolean {
        val freshHistory = PrefsStore.getHistory()
        val historyChanged = freshHistory != _state.value.watchHistory
        _state.update {
            it.copy(
                watchHistory = freshHistory,
                favorites = PrefsStore.getFavorites(),
                favoriteMoviesMap = PrefsStore.getFavoriteMoviesMap(),
                favoriteMetaMap = PrefsStore.getFavoriteMetaMap(),
                offlineEpisodes = PrefsStore.getOfflineEpisodes(),
                sources = PrefsStore.getSources()
            )
        }
        if (historyChanged) maybeAutoCloudSync()
        return historyChanged
    }

    fun setResolvedDevice(resolved: ResolvedDeviceProfile) {
        if (_state.value.resolvedDevice != resolved) {
            _state.update { it.copy(resolvedDevice = resolved) }
        }
    }

    fun updateState(transform: (MainState) -> MainState) {
        _state.update(transform)
    }

    fun loadLiveDonghuaFeed(
        sourceId: String,
        retryAttempt: Int = 0,
        silentOnSuccess: Boolean = false,
        onToast: (String) -> Unit
    ) {
        loadMoreJob?.cancel()
        prefetchJob?.cancel()
        feedJob?.cancel()
        _state.update { it.copy(isLoadingFeed = true, isLoadingMore = false) }
        feedJob = viewModelScope.launch {
            try {
                val (pageRes, catsTask, top10Task) = coroutineScope {
                    val mDef = async { MovieRepository.fetchDonghuaPage(1, 30, sourceId, bypassCache = true) }
                    val cDef = async { MovieRepository.fetchCategoriesForSource(sourceId, forceRefresh = true) }
                    val tDef = async { MovieRepository.fetchRealtimeTrendingTop10(sourceId) }
                    Triple(mDef.await(), cDef.await(), tDef.await())
                }
                if (_state.value.activeSourceId != sourceId) return@launch
                val genres = catsTask.ifEmpty { InitialData.GENRES_DATA }
                val moviesTask = pageRes.movies
                val srcObj = _state.value.sources.firstOrNull { it.id == sourceId }
                val srcLabel = srcObj?.name ?: sourceId

                val customOnly = PrefsStore.getCustomMovies().filter { m ->
                    val belongsToSource = m.sources.any {
                        it.equals(sourceId, ignoreCase = true) ||
                            (srcLabel.isNotBlank() && it.equals(srcLabel, ignoreCase = true))
                    }
                    belongsToSource && (!MovieRepository.isDeadOrBlankPoster(m.poster) || !m.customWebUrl.isNullOrBlank())
                }
                val mergedCatalog = when {
                    moviesTask.isNotEmpty() -> MovieRepository.mergeCatalogPages(moviesTask, customOnly)
                    customOnly.isNotEmpty() -> customOnly
                    else -> _state.value.allMovies
                }

                val nowMs = System.currentTimeMillis()
                lastRealtimeSyncMs = nowMs
                _state.update { st ->
                    st.copy(
                        genres = genres,
                        genresLastSyncAtMs = nowMs,
                        allMovies = mergedCatalog,
                        trendingTop10 = if (top10Task.isNotEmpty()) top10Task else st.trendingTop10,
                        activeGenreMovies = null,
                        catalogPage = pageRes.page,
                        catalogTotalPages = pageRes.totalPages,
                        genrePage = 1,
                        genreTotalPages = 1,
                        isLoadingFeed = false,
                        isLoadingMore = false
                    )
                }

                if (mergedCatalog.isNotEmpty()) {
                    if (!silentOnSuccess) {
                        onToast("Đã nạp ${mergedCatalog.size} phim từ nguồn $srcLabel")
                    }
                    if (pageRes.page == 1 && pageRes.totalPages > 1) {
                        prefetchJob?.cancel()
                        prefetchJob = viewModelScope.launch {
                            delay(700L)
                            if (_state.value.activeSourceId == sourceId) {
                                runCatching { MovieRepository.fetchDonghuaPage(2, 30, sourceId) }
                            }
                        }
                    }
                    val favs = PrefsStore.getFavorites()
                    if (favs.isNotEmpty()) {
                        val pool = mergedCatalog + top10Task + _state.value.favoriteMoviesMap.values
                        val backfilled = PrefsStore.backfillFavoriteMovies(pool)
                        val favCheck = MovieRepository.checkFavoritesNewEpisodes(favs, pool, 3)
                        _state.update { st ->
                            st.copy(
                                favoriteMoviesMap = backfilled,
                                favoriteMetaMap = favCheck.metaMap
                            )
                        }
                        if (favCheck.newlyUpdatedTitles.isNotEmpty()) {
                            onToast("Yêu thích có tập mới: ${favCheck.newlyUpdatedTitles.take(2).joinToString(", ")}")
                        }
                    }
                } else if (retryAttempt == 0 && _state.value.activeSourceId == sourceId) {
                    delay(3500L)
                    if (_state.value.activeSourceId == sourceId && !_state.value.isLoadingFeed) {
                        loadLiveDonghuaFeed(sourceId, retryAttempt = 1, silentOnSuccess = silentOnSuccess, onToast = onToast)
                    }
                } else {
                    onToast("Chưa kết nối được nguồn $srcLabel — vui lòng kiểm tra lại kết nối mạng")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppDiagnostics.log("Feed", "Lỗi nạp feed ($sourceId): ${t.javaClass.simpleName}: ${t.message}")
                _state.update { it.copy(isLoadingFeed = false, isLoadingMore = false) }
            }
        }
    }

    fun syncRealtimeTrendingNow(sourceId: String, onGenresRefreshed: (() -> Unit)? = null) {
        realtimeTrendingJob?.cancel()
        realtimeTrendingJob = viewModelScope.launch {
            lastRealtimeSyncMs = System.currentTimeMillis()
            val cur = _state.value
            val activeSelected = cur.selectedGenre
            val genreObj = if (activeSelected != "Tất cả") {
                cur.genres.firstOrNull { it.id == activeSelected }
            } else null

            val (freshTop10, freshCats, freshGenreRes) = coroutineScope {
                val topDef = async {
                    runCatching { MovieRepository.fetchRealtimeTrendingTop10(sourceId) }.getOrDefault(emptyList())
                }
                val catDef = async {
                    runCatching { MovieRepository.fetchCategoriesForSource(sourceId, forceRefresh = true) }.getOrDefault(emptyList())
                }
                val genreDef = async {
                    if (genreObj != null) {
                        runCatching {
                            MovieRepository.fetchGenrePage(sourceId, genreObj, 1, 30, forceRefresh = true)
                        }.getOrNull()
                    } else null
                }
                Triple(topDef.await(), catDef.await(), genreDef.await())
            }
            val nowMs = System.currentTimeMillis()
            _state.update { st ->
                var next = st
                if (freshTop10.isNotEmpty() && freshTop10 != st.trendingTop10) {
                    next = next.copy(trendingTop10 = freshTop10)
                }
                if (freshCats.isNotEmpty()) {
                    next = next.copy(genres = freshCats, genresLastSyncAtMs = nowMs)
                }
                if (freshGenreRes != null && freshGenreRes.movies.isNotEmpty() &&
                    st.selectedGenre == activeSelected && st.genrePage == 1 &&
                    freshGenreRes.movies != st.activeGenreMovies
                ) {
                    next = next.copy(
                        activeGenreMovies = freshGenreRes.movies,
                        genreTotalPages = maxOf(st.genreTotalPages, freshGenreRes.totalPages)
                    )
                }
                next
            }
            onGenresRefreshed?.invoke()
        }
    }

    fun onSearchInputChanged(q: String) {
        if (q == _state.value.searchQuery) return
        _state.update { it.copy(searchQuery = q) }
        if (q.trim().isNotEmpty() && _state.value.activeTab != MainTab.HOME) {
            navigateTab(MainTab.HOME)
        }
        searchJob?.cancel()
        if (q.trim().isEmpty()) {
            _state.update {
                it.copy(
                    remoteSearchResults = emptyList(),
                    searchSourceFilter = null,
                    isSearching = false
                )
            }
        } else {
            searchJob = viewModelScope.launch {
                delay(350L)
                runLiveSearch(q.trim())
            }
        }
    }

    fun submitSearchNow(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        PrefsStore.addSearchHistory(trimmed)
        if (_state.value.activeTab != MainTab.HOME) navigateTab(MainTab.HOME)
        searchJob?.cancel()
        searchJob = viewModelScope.launch { runLiveSearch(trimmed) }
    }

    private suspend fun runLiveSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            PrefsStore.addSearchHistory(trimmed)
        }
        _state.update { it.copy(isSearching = true) }
        try {
            val results = MovieRepository.searchDonghua(query)
            _state.update { st ->
                val mergedCatalog = MovieRepository.mergeCatalogPages(st.allMovies, results)
                st.copy(
                    remoteSearchResults = results,
                    allMovies = mergedCatalog,
                    isSearching = false
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            _state.update { it.copy(isSearching = false) }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        _state.update {
            it.copy(
                searchQuery = "",
                remoteSearchResults = emptyList(),
                searchSourceFilter = null,
                isSearching = false
            )
        }
    }

    fun selectGenre(genreId: String) {
        _state.update { it.copy(selectedGenre = genreId, isLoadingMore = false) }
        genreJob?.cancel()
        loadMoreJob?.cancel()
        if (genreId == "Tất cả") {
            _state.update {
                it.copy(
                    activeGenreMovies = null,
                    isLoadingGenre = false,
                    genrePage = 1,
                    genreTotalPages = 1
                )
            }
            return
        }
        val cur = _state.value
        val genreObj = cur.genres.firstOrNull { it.id == genreId }
        val hasRemoteSpec = genreObj != null && (
            genreObj.sourceSlug != null || genreObj.wpCategoryId != null ||
                genreObj.wpStatusId != null || genreObj.yanCategoryId != null || genreObj.yanStatusId != null
            )
        if (!hasRemoteSpec) {
            _state.update {
                it.copy(
                    activeGenreMovies = null,
                    isLoadingGenre = false,
                    genrePage = 1,
                    genreTotalPages = 1
                )
            }
            return
        }
        _state.update { it.copy(isLoadingGenre = true, activeGenreMovies = null, genrePage = 1, genreTotalPages = 1) }
        val snapSource = cur.activeSourceId
        genreJob = viewModelScope.launch {
            val pageRes = MovieRepository.fetchGenrePage(snapSource, genreObj, 1, 30, forceRefresh = true)
            _state.update { st ->
                if (st.activeSourceId == snapSource && st.selectedGenre == genreId) {
                    st.copy(
                        activeGenreMovies = pageRes.movies,
                        genrePage = pageRes.page,
                        genreTotalPages = pageRes.totalPages,
                        isLoadingGenre = false
                    )
                } else st
            }
        }
    }

    fun syncWebGenresNow(onDone: (srcName: String) -> Unit) {
        val cur = _state.value
        val srcId = cur.activeSourceId
        val srcName = cur.sources.firstOrNull { it.id == srcId }?.name ?: srcId
        viewModelScope.launch {
            val freshCats = runCatching {
                MovieRepository.fetchCategoriesForSource(srcId, forceRefresh = true)
            }.getOrDefault(emptyList())
            if (freshCats.isNotEmpty()) {
                _state.update { it.copy(genres = freshCats, genresLastSyncAtMs = System.currentTimeMillis()) }
            }
            val nowState = _state.value
            val selectedObj = nowState.genres.firstOrNull { it.id == nowState.selectedGenre }
            if (nowState.selectedGenre != "Tất cả" && selectedObj != null) {
                val freshPage = runCatching {
                    MovieRepository.fetchGenrePage(srcId, selectedObj, 1, 30, forceRefresh = true)
                }.getOrNull()
                if (freshPage != null && freshPage.movies.isNotEmpty()) {
                    _state.update {
                        it.copy(
                            activeGenreMovies = freshPage.movies,
                            genrePage = freshPage.page,
                            genreTotalPages = freshPage.totalPages
                        )
                    }
                }
            }
            onDone(srcName)
        }
    }

    fun setCatalogStatusFilter(filter: CatalogStatusFilter) {
        val cur = _state.value
        if (cur.catalogStatusFilter == filter) return
        statusFilterJob?.cancel()
        if (filter == CatalogStatusFilter.ALL) {
            _state.update {
                it.copy(
                    catalogStatusFilter = CatalogStatusFilter.ALL,
                    statusCatalogMovies = null,
                    statusPage = 1,
                    statusTotalPages = 1,
                    isLoadingGenre = false
                )
            }
            return
        }
        _state.update {
            it.copy(
                catalogStatusFilter = filter,
                statusCatalogMovies = null,
                statusPage = 1,
                statusTotalPages = 1,
                isLoadingGenre = it.selectedGenre == "Tất cả"
            )
        }
        if (cur.selectedGenre != "Tất cả") return

        val snapshotSource = cur.activeSourceId
        statusFilterJob = viewModelScope.launch {
            try {
                val res = MovieRepository.fetchStatusCatalogPage(snapshotSource, filter, page = 1)
                _state.update { st ->
                    if (st.activeSourceId != snapshotSource ||
                        st.catalogStatusFilter != filter ||
                        st.selectedGenre != "Tất cả"
                    ) {
                        st
                    } else {
                        st.copy(
                            statusCatalogMovies = if (res.movies.isNotEmpty()) res.movies else null,
                            statusPage = if (res.movies.isNotEmpty()) res.page else 1,
                            statusTotalPages = if (res.movies.isNotEmpty()) res.totalPages else 1,
                            isLoadingGenre = false
                        )
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _state.update { it.copy(isLoadingGenre = false) }
            }
        }
    }

    fun setCatalogAudioFilter(filter: CatalogAudioFilter) {
        if (_state.value.catalogAudioFilter == filter) return
        _state.update { it.copy(catalogAudioFilter = filter) }
    }

    fun setCatalogSortMode(mode: CatalogSortMode) {
        if (_state.value.catalogSortMode == mode) return
        _state.update { it.copy(catalogSortMode = mode) }
    }

    fun resetHomeLatestFilter() {
        statusFilterJob?.cancel()
        val cur = _state.value
        if (cur.catalogStatusFilter == CatalogStatusFilter.ALL &&
            cur.catalogAudioFilter == CatalogAudioFilter.ALL &&
            cur.catalogSortMode == CatalogSortMode.DEFAULT &&
            cur.statusCatalogMovies == null &&
            !cur.isLoadingGenre
        ) {
            return
        }
        _state.update {
            it.copy(
                catalogStatusFilter = CatalogStatusFilter.ALL,
                catalogAudioFilter = CatalogAudioFilter.ALL,
                catalogSortMode = CatalogSortMode.DEFAULT,
                statusCatalogMovies = null,
                statusPage = 1,
                statusTotalPages = 1,
                isLoadingGenre = false
            )
        }
    }

    fun resetCatalogFilters() {
        statusFilterJob?.cancel()
        val genreChanged = _state.value.selectedGenre != "Tất cả"
        _state.update {
            it.copy(
                catalogStatusFilter = CatalogStatusFilter.ALL,
                catalogAudioFilter = CatalogAudioFilter.ALL,
                catalogSortMode = CatalogSortMode.DEFAULT,
                statusCatalogMovies = null,
                statusPage = 1,
                statusTotalPages = 1,
                searchSourceFilter = null,
                isLoadingGenre = false
            )
        }
        if (genreChanged) {
            selectGenre("Tất cả")
        }
    }

    fun setSearchSourceFilter(sourceName: String?) {
        val next = sourceName?.takeIf { it.isNotBlank() }
        if (_state.value.searchSourceFilter == next) return
        _state.update { it.copy(searchSourceFilter = next) }
    }

    fun loadMoreCatalog() {
        val cur = _state.value
        if (cur.isLoadingFeed || cur.isLoadingGenre || cur.isLoadingMore || cur.isSearching) return
        if (!cur.hasMoreCatalogPages) return

        val snapshotSourceId = cur.activeSourceId
        val snapshotGenre = cur.selectedGenre
        val snapshotStatus = cur.catalogStatusFilter
        val useStatusCatalog = snapshotGenre == "Tất cả" &&
            snapshotStatus != CatalogStatusFilter.ALL &&
            cur.statusCatalogMovies != null
        val nextPage = cur.activeCatalogPage + 1

        _state.update { it.copy(isLoadingMore = true) }

        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            try {
                if (useStatusCatalog) {
                    val pageRes = MovieRepository.fetchStatusCatalogPage(snapshotSourceId, snapshotStatus, nextPage)
                    _state.update { st ->
                        if (st.activeSourceId != snapshotSourceId ||
                            st.selectedGenre != snapshotGenre ||
                            st.catalogStatusFilter != snapshotStatus
                        ) {
                            st
                        } else {
                            val merged = MovieRepository.mergeCatalogPages(st.statusCatalogMovies.orEmpty(), pageRes.movies)
                            val newTotalPages = if (pageRes.movies.isNotEmpty()) {
                                maxOf(st.statusTotalPages, pageRes.totalPages)
                            } else st.statusPage
                            st.copy(
                                statusCatalogMovies = merged,
                                statusPage = if (pageRes.movies.isNotEmpty()) nextPage else st.statusPage,
                                statusTotalPages = newTotalPages,
                                isLoadingMore = false
                            )
                        }
                    }
                } else if (snapshotGenre == "Tất cả") {
                    val pageRes = MovieRepository.fetchDonghuaPage(nextPage, 30, snapshotSourceId)
                    _state.update { st ->
                        if (st.activeSourceId != snapshotSourceId || st.selectedGenre != snapshotGenre) st
                        else {
                            val merged = MovieRepository.mergeCatalogPages(st.allMovies, pageRes.movies)
                            val newTotalPages = if (pageRes.movies.isNotEmpty()) {
                                maxOf(st.catalogTotalPages, pageRes.totalPages)
                            } else st.catalogPage
                            st.copy(
                                allMovies = merged,
                                catalogPage = if (pageRes.movies.isNotEmpty()) nextPage else st.catalogPage,
                                catalogTotalPages = newTotalPages,
                                isLoadingMore = false
                            )
                        }
                    }
                } else {
                    val genreObj = _state.value.genres.firstOrNull { it.id == snapshotGenre }
                    if (genreObj == null) {
                        _state.update { it.copy(isLoadingMore = false) }
                        return@launch
                    }
                    val pageRes = MovieRepository.fetchGenrePage(snapshotSourceId, genreObj, nextPage, 30)
                    _state.update { st ->
                        if (st.activeSourceId != snapshotSourceId || st.selectedGenre != snapshotGenre) st
                        else {
                            val merged = MovieRepository.mergeCatalogPages(st.activeGenreMovies.orEmpty(), pageRes.movies)
                            val newTotalPages = if (pageRes.movies.isNotEmpty()) {
                                maxOf(st.genreTotalPages, pageRes.totalPages)
                            } else st.genrePage
                            st.copy(
                                activeGenreMovies = merged,
                                genrePage = if (pageRes.movies.isNotEmpty()) nextPage else st.genrePage,
                                genreTotalPages = newTotalPages,
                                isLoadingMore = false
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _state.update { it.copy(isLoadingMore = false) }
            }
        }
    }

    fun selectSource(sourceId: String, onToast: (String) -> Unit) {
        val sourceChanged = _state.value.activeSourceId != sourceId
        feedJob?.cancel()
        prefetchJob?.cancel()
        genreJob?.cancel()
        loadMoreJob?.cancel()
        statusFilterJob?.cancel()
        _state.update {
            it.copy(
                activeSourceId = sourceId,
                selectedGenre = "Tất cả",
                activeGenreMovies = null,
                statusCatalogMovies = null,
                allMovies = if (sourceChanged) emptyList() else it.allMovies,
                trendingTop10 = if (sourceChanged) emptyList() else it.trendingTop10,
                catalogStatusFilter = CatalogStatusFilter.ALL,
                catalogAudioFilter = CatalogAudioFilter.ALL,
                catalogSortMode = CatalogSortMode.DEFAULT,
                catalogPage = 1,
                catalogTotalPages = 1,
                statusPage = 1,
                statusTotalPages = 1,
                genrePage = 1,
                genreTotalPages = 1,
                isLoadingGenre = false,
                isLoadingMore = false
            )
        }
        val srcName = _state.value.sources.firstOrNull { it.id == sourceId }?.name ?: sourceId
        onToast("Đã kết nối nguồn ưu tiên: $srcName")
        loadLiveDonghuaFeed(sourceId, onToast = onToast)
    }

    fun resolveMovieForProgress(progress: WatchProgress): DonghuaMovie {
        val st = _state.value
        st.allMovies.firstOrNull { it.id == progress.donghuaId }?.let { return it }
        val normTitle = VietnameseSearch.removeVietnameseTones(progress.title)
        st.allMovies.firstOrNull {
            it.title.equals(progress.title, ignoreCase = true) ||
                (normTitle.isNotBlank() && VietnameseSearch.removeVietnameseTones(it.title) == normTitle)
        }?.let { return it }
        val safePoster = if (MovieRepository.isDeadOrBlankPoster(progress.poster)) "" else progress.poster
        val guessedSlug = when {
            progress.donghuaId.startsWith("yannow_") -> progress.donghuaId.removePrefix("yannow_")
            progress.donghuaId.startsWith("yan_") -> progress.donghuaId.removePrefix("yan_")
            else -> VietnameseSearch.removeVietnameseTones(progress.title).replace(Regex("[^a-z0-9]+"), "-").trim('-')
        }
        return DonghuaMovie(
            id = progress.donghuaId,
            slug = guessedSlug.ifBlank { null },
            title = progress.title.ifBlank { "HoatHinh3D" },
            originalTitle = "${progress.server} • ${progress.audio}",
            studio = progress.server.ifBlank { "HoatHinh3D" },
            latestEp = progress.episode.coerceAtLeast(1),
            totalEp = progress.episode.coerceAtLeast(1),
            rating = 9.7,
            views = "Đã xem",
            viewsNum = 1.0,
            quality = "1080p",
            audioModes = listOf(progress.audio.ifBlank { "Thuyết Minh" }),
            sources = listOf(st.activeSourceId),
            genres = listOf("Tu Tiên"),
            scheduleDay = "Hàng ngày",
            scheduleTime = "10:00",
            poster = safePoster,
            thumb = safePoster,
            streamIndex = 0
        )
    }

    private fun resolveMovieSnapshotById(movieId: String): DonghuaMovie? {
        val st = _state.value
        val pool = st.allMovies +
            st.trendingTop10 +
            st.activeGenreMovies.orEmpty() +
            st.remoteSearchResults
        return pool.firstOrNull { it.id == movieId || it.slug == movieId }
            ?: st.favoriteMoviesMap[movieId]
            ?: st.watchHistory[movieId]?.let { resolveMovieForProgress(it) }
    }

    fun toggleFavorite(movieId: String): Boolean {
        val snapshot = resolveMovieSnapshotById(movieId)
        val isFav = PrefsStore.toggleFavorite(movieId, snapshot)
        val favs = PrefsStore.getFavorites()
        val favMap = PrefsStore.getFavoriteMoviesMap()
        var metaMap = _state.value.favoriteMetaMap
        if (isFav) {
            metaMap = PrefsStore.markFavoriteEpisodeSeen(movieId, snapshot?.latestEp ?: 1)
        }
        _state.update { it.copy(favorites = favs, favoriteMoviesMap = favMap, favoriteMetaMap = metaMap) }
        maybeAutoCloudSync()
        return isFav
    }

    fun checkFavoritesNewEpisodes(onToast: (String) -> Unit) {
        val cur = _state.value
        if (cur.favorites.isEmpty()) return
        _state.update { it.copy(isCheckingFavUpdates = true) }
        viewModelScope.launch {
            try {
                val knownPool = cur.allMovies +
                    cur.trendingTop10 +
                    cur.activeGenreMovies.orEmpty() +
                    cur.remoteSearchResults +
                    cur.favoriteMoviesMap.values
                val res = MovieRepository.checkFavoritesNewEpisodes(cur.favorites, knownPool, 6)
                _state.update { st ->
                    val updatedMap = st.allMovies.map { m ->
                        res.updatedMovies.firstOrNull { it.id == m.id } ?: m
                    }
                    st.copy(
                        favoriteMetaMap = res.metaMap,
                        favoriteMoviesMap = PrefsStore.getFavoriteMoviesMap(),
                        allMovies = updatedMap,
                        isCheckingFavUpdates = false
                    )
                }
                val totalNew = res.metaMap.values.sumOf { it.newEpCount }
                when {
                    res.newlyUpdatedTitles.isNotEmpty() ->
                        onToast("Có tập mới: ${res.newlyUpdatedTitles.take(2).joinToString(", ")}")
                    totalNew > 0 ->
                        onToast("Mục Yêu thích đang có $totalNew tập mới chưa xem!")
                    else ->
                        onToast("Tất cả phim yêu thích đã cập nhật mới nhất!")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _state.update { it.copy(isCheckingFavUpdates = false) }
            }
        }
    }

    fun removeHistoryItem(donghuaId: String) {
        PrefsStore.removeHistoryItem(donghuaId)
        _state.update { it.copy(watchHistory = PrefsStore.getHistory()) }
        maybeAutoCloudSync()
    }

    fun removeHistoryItems(donghuaIds: Collection<String>) {
        PrefsStore.removeHistoryItems(donghuaIds)
        _state.update { it.copy(watchHistory = PrefsStore.getHistory()) }
        maybeAutoCloudSync()
    }

    fun clearHistory() {
        PrefsStore.clearHistory()
        _state.update { it.copy(watchHistory = emptyMap()) }
        maybeAutoCloudSync()
    }

    fun maybeAutoCloudSync() {
        val st = _state.value
        val u = st.user ?: return
        if (!st.settings.cloudAutoSync) return
        val ts = PrefsStore.saveCloudSnapshot()
        val synced = u.copy(lastSync = ts)
        PrefsStore.saveUser(synced)
        _state.update { it.copy(user = synced) }
    }

    fun updateSettings(
        deviceResolver: (String?) -> ResolvedDeviceProfile,
        transform: (AppSettings) -> AppSettings
    ) {
        val next = PrefsStore.saveSettings(transform(_state.value.settings))
        val nextDevice = deviceResolver(next.deviceMode)
        _state.update { it.copy(settings = next, resolvedDevice = nextDevice) }
        maybeAutoCloudSync()
    }

    fun refreshSources(): String? {
        val updatedSources = PrefsStore.getSources()
        val activeId = _state.value.activeSourceId
        val activeStillEnabled = updatedSources.any { it.id == activeId && it.enabled }
        _state.update { it.copy(sources = updatedSources) }
        maybeAutoCloudSync()
        if (!activeStillEnabled) {
            return updatedSources.firstOrNull { it.enabled }?.id?.takeIf { it != activeId }
        }
        return null
    }

    fun refreshCustomMovies() {
        val cur = _state.value
        val activeSrc = cur.sources.firstOrNull { it.id == cur.activeSourceId }
        val activeName = activeSrc?.name ?: cur.activeSourceId
        val customForActive = PrefsStore.getCustomMovies().filter { m ->
            m.sources.any {
                it.equals(cur.activeSourceId, ignoreCase = true) ||
                    it.equals(activeName, ignoreCase = true)
            }
        }
        if (customForActive.isNotEmpty()) {
            _state.update { it.copy(allMovies = MovieRepository.mergeCatalogPages(customForActive, it.allMovies)) }
        }
        maybeAutoCloudSync()
    }

    fun reloadAllPersistedState(deviceResolver: (String?) -> ResolvedDeviceProfile): Boolean {
        val loadedSources = PrefsStore.getSources()
        val savedSettings = PrefsStore.getSettings()
        val prevSourceId = _state.value.activeSourceId
        val preferredOk = loadedSources.firstOrNull { it.id == savedSettings.preferredSource && it.enabled }
        val targetSource = preferredOk?.id
            ?: loadedSources.firstOrNull { it.enabled }?.id
            ?: prevSourceId
        val sourceChanged = targetSource != prevSourceId

        _state.update { st ->
            st.copy(
                sources = loadedSources,
                activeSourceId = targetSource,
                settings = savedSettings,
                favorites = PrefsStore.getFavorites(),
                favoriteMoviesMap = PrefsStore.getFavoriteMoviesMap(),
                favoriteMetaMap = PrefsStore.getFavoriteMetaMap(),
                offlineEpisodes = PrefsStore.getOfflineEpisodes(),
                watchHistory = PrefsStore.getHistory(),
                allMovies = MovieRepository.mergeCatalogPages(PrefsStore.getCustomMovies(), st.allMovies),
                user = PrefsStore.getUser(),
                resolvedDevice = deviceResolver(savedSettings.deviceMode)
            )
        }
        return sourceChanged
    }

    fun navigateTab(tab: MainTab) {
        _state.update {
            it.copy(
                activeTab = tab,
                isSettingsDetailOpen = if (tab == MainTab.SETTINGS) false else it.isSettingsDetailOpen
            )
        }
    }

    fun setSettingsSubtab(subtab: SettingsSubtab) {
        _state.update { it.copy(settingsSubtab = subtab, isSettingsDetailOpen = true) }
    }

    fun closeSettingsDetail() {
        if (!_state.value.isSettingsDetailOpen) return
        _state.update { it.copy(isSettingsDetailOpen = false) }
    }

    fun cancelAllJobs() {
        searchJob?.cancel()
        genreJob?.cancel()
        statusFilterJob?.cancel()
        loadMoreJob?.cancel()
        realtimeTrendingJob?.cancel()
    }

    override fun onCleared() {
        cancelAllJobs()
        super.onCleared()
    }
}
