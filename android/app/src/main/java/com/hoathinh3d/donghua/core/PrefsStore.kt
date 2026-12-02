package com.hoathinh3d.donghua.core

import android.content.Context
import android.content.SharedPreferences
import com.hoathinh3d.donghua.data.model.AppSettings
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.DonghuaSource
import com.hoathinh3d.donghua.data.model.ExtensionSettings
import com.hoathinh3d.donghua.data.model.FavoriteEpisodeMeta
import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.model.OfflineEpisodeRecord
import com.hoathinh3d.donghua.data.model.ThemePreset
import com.hoathinh3d.donghua.data.model.UserProfile
import com.hoathinh3d.donghua.data.model.WatchProgress
import com.hoathinh3d.donghua.data.model.WpSourceRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

object PrefsStore {
    private const val PREF_NAME = "hh3d_prefs_store"
    private const val MAX_HISTORY_ITEMS = 120
    private const val MAX_WATCHED_SERIES = 120
    private const val PERSIST_DEBOUNCE_MS = 1500L
    private val writeLock = Any()
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var persistDebounceJob: Job? = null
    @Volatile private var dirtyHistory = false
    @Volatile private var dirtyWatched = false
    @Volatile private var dirtyFavoriteMovies = false

    object Keys {
        const val HISTORY = "hh3d_watch_history_v2"
        const val FAVORITES = "hh3d_favorites_v2"
        const val FAVORITE_MOVIES = "hh3d_favorite_movies_v1"
        const val FAVORITES_EP_META = "hh3d_favorites_ep_meta_v1"
        const val OFFLINE_EPISODES = "hh3d_offline_episodes_v1"
        const val WATCHED_EPISODES = "hh3d_watched_episodes_v1"
        const val SKIP_INTRO_MAP = "hh3d_skip_intro_sec_v1"
        const val SKIP_OUTRO_MAP = "hh3d_skip_outro_sec_v1"
        const val SOURCES = "hh3d_sources_list_v2"
        const val CUSTOM_MOVIES = "hh3d_custom_movies_v2"
        const val SETTINGS = "hh3d_app_settings_v2"
        const val GOOGLE_USER = "hh3d_google_user_v2"
        const val CLOUD_BACKUP = "hh3d_google_cloud_snapshot_v2"
        const val AUDIO_DEFAULT_TM_MIGRATED = "hh3d_audio_default_tm_v1"
        const val SOURCES_V4_TWO_ONLY = "hh3d_sources_v4_yanhh3d_nguonc_only"
        const val SOURCES_V5_YAN_NOW_NO_NGUONC = "hh3d_sources_v5_yan_now_no_nguonc"
        const val SOURCES_V57_WITH_VSMOV = "hh3d_sources_v57_with_vsmov"
        const val SOURCES_V59_WITH_500PHIM = "hh3d_sources_v59_with_500phim"
        const val SOURCES_V61_WITH_NGUONC_KKPHIM = "hh3d_sources_v61_with_nguonc_kkphim"
        const val SOURCES_V70_NO_VSMOV = "hh3d_sources_v70_no_vsmov"
        const val SOURCES_V79_YAN_YOU = "hh3d_sources_v79_yan_you"
        const val SOURCES_V86_NO_CUSTOM_WEB = "hh3d_sources_v86_no_custom_web"
        const val APPEARANCE_DEFAULTS_V45 = "hh3d_appearance_defaults_v45"
        const val APPEARANCE_TWO_MODES_V51 = "hh3d_appearance_2modes_v51"
        const val QUALITY_AUTO_DEFAULT_V55 = "hh3d_quality_auto_default_v55"
        const val QUALITY_AUTO_TM_DEFAULT_V58 = "hh3d_quality_auto_tm_default_v58"
        const val QUALITY_BEST_SOURCE_DEFAULT_V59 = "hh3d_quality_best_source_v59"
        const val AUTO_CLEAR_CACHE_DEFAULT_V76 = "hh3d_auto_clear_cache_default_v76"
        const val SEARCH_HISTORY = "hh3d_search_history_v1"
        const val REMOTE_SOURCE_DOMAINS = "hh3d_remote_source_domains_v1"
        const val REMOTE_DOMAIN_ALIASES = "hh3d_remote_domain_aliases_v1"
    }

    private lateinit var prefs: SharedPreferences

    fun isInitialized(): Boolean = ::prefs.isInitialized

    private val historyRam = ConcurrentHashMap<String, WatchProgress>()
    private val watchedEpisodesRam = ConcurrentHashMap<String, Set<Int>>()
    private val favoriteMoviesRam = ConcurrentHashMap<String, DonghuaMovie>()
    @Volatile private var historyLoaded = false
    @Volatile private var watchedLoaded = false
    @Volatile private var favoriteMoviesLoaded = false
    @Volatile private var cachedSearchHistory: List<String>? = null
    @Volatile private var cachedSkipIntroMap: Map<String, Int>? = null
    @Volatile private var cachedSkipOutroMap: Map<String, Int>? = null
    @Volatile private var cachedFavorites: List<String>? = null
    @Volatile private var cachedFavoriteMeta: Map<String, FavoriteEpisodeMeta>? = null
    @Volatile private var cachedOfflineEpisodes: Map<String, OfflineEpisodeRecord>? = null
    @Volatile private var cachedSources: List<DonghuaSource>? = null
    @Volatile private var cachedSettings: AppSettings? = null
    @Volatile private var cachedUser: UserProfile? = null
    @Volatile private var userCacheLoaded: Boolean = false
    @Volatile private var cachedCustomMovies: List<DonghuaMovie>? = null

    private fun invalidateInMemoryCaches() {
        synchronized(writeLock) {
            persistDebounceJob?.cancel()
            persistDebounceJob = null
            dirtyHistory = false
            dirtyWatched = false
            dirtyFavoriteMovies = false
            historyRam.clear()
            watchedEpisodesRam.clear()
            favoriteMoviesRam.clear()
            historyLoaded = false
            watchedLoaded = false
            favoriteMoviesLoaded = false
            cachedSearchHistory = null
            cachedSkipIntroMap = null
            cachedSkipOutroMap = null
            cachedFavorites = null
            cachedFavoriteMeta = null
            cachedOfflineEpisodes = null
            cachedSources = null
            cachedSettings = null
            cachedUser = null
            userCacheLoaded = false
            cachedCustomMovies = null
        }
    }

    private fun scheduleDebouncedPersist() {
        persistDebounceJob?.cancel()
        persistDebounceJob = persistScope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            flushPendingWrites()
        }
    }

    fun flushPendingWrites() {
        if (!::prefs.isInitialized) return
        synchronized(writeLock) {
            persistDebounceJob?.cancel()
            persistDebounceJob = null
            if (!dirtyHistory && !dirtyWatched && !dirtyFavoriteMovies) return
            val ed = prefs.edit()
            if (dirtyHistory) {
                val root = JSONObject()
                for ((k, v) in historyRam) {
                    root.put(k, watchProgressToJson(v))
                }
                ed.putString(Keys.HISTORY, root.toString())
                dirtyHistory = false
            }
            if (dirtyWatched) {
                val obj = JSONObject()
                for ((k, v) in watchedEpisodesRam) {
                    val arr = JSONArray()
                    v.forEach { arr.put(it) }
                    obj.put(k, arr)
                }
                ed.putString(Keys.WATCHED_EPISODES, obj.toString())
                dirtyWatched = false
            }
            if (dirtyFavoriteMovies) {
                val root = JSONObject()
                for ((k, v) in favoriteMoviesRam) {
                    root.put(k, movieToJson(v))
                }
                ed.putString(Keys.FAVORITE_MOVIES, root.toString())
                dirtyFavoriteMovies = false
            }
            ed.apply()
        }
    }

    fun init(context: Context) {
        if (!::prefs.isInitialized) {
            prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            invalidateInMemoryCaches()
            persistScope.launch {
                ensureHistoryLoaded()
                ensureWatchedLoaded()
                ensureFavoriteMoviesLoaded()
            }
        }
    }

    internal fun initForTest(mockPrefs: SharedPreferences) {
        prefs = mockPrefs
        invalidateInMemoryCaches()
    }

    private fun ensureHistoryLoaded() {
        if (historyLoaded) return
        synchronized(writeLock) {
            if (historyLoaded) return
            historyRam.clear()
            val raw = prefs.getString(Keys.HISTORY, null)
            if (raw != null) {
                runCatching {
                    val obj = JSONObject(raw)
                    for (k in obj.keys()) {
                        val p = obj.optJSONObject(k) ?: continue
                        historyRam[k] = WatchProgress(
                            donghuaId = p.optString("donghuaId", k),
                            title = p.optString("title", ""),
                            poster = p.optString("poster", ""),
                            episode = p.optInt("episode", 1),
                            currentTime = p.optDouble("currentTime", 0.0),
                            duration = p.optDouble("duration", 0.0),
                            progressPct = p.optInt("progressPct", 0),
                            server = p.optString("server", ""),
                            audio = p.optString("audio", "Thuyết Minh"),
                            updatedAt = p.optLong("updatedAt", 0L)
                        )
                    }
                }
            }
            historyLoaded = true
        }
    }

    // =====================================================
    // Watch History
    // =====================================================
    fun getHistory(): Map<String, WatchProgress> {
        ensureHistoryLoaded()
        return LinkedHashMap(historyRam)
    }

    fun saveProgress(progress: WatchProgress) {
        synchronized(writeLock) {
            ensureHistoryLoaded()
            historyRam[progress.donghuaId] = progress
            if (historyRam.size > MAX_HISTORY_ITEMS) {
                val keepKeys = historyRam.entries
                    .sortedByDescending { it.value.updatedAt }
                    .take(MAX_HISTORY_ITEMS)
                    .map { it.key }
                    .toHashSet()
                historyRam.keys.retainAll(keepKeys)
            }
            dirtyHistory = true
            scheduleDebouncedPersist()
        }
    }

    fun removeHistoryItem(donghuaId: String) {
        removeHistoryItems(listOf(donghuaId))
    }

    fun removeHistoryItems(donghuaIds: Collection<String>) {
        val cleanIds = donghuaIds.filter { it.isNotBlank() }
        if (cleanIds.isEmpty()) return
        synchronized(writeLock) {
            ensureHistoryLoaded()
            var removed = false
            for (id in cleanIds) {
                if (historyRam.remove(id) != null) removed = true
            }
            if (!removed) return
            dirtyHistory = true
            scheduleDebouncedPersist()
        }
    }

    fun clearHistory() {
        synchronized(writeLock) {
            historyRam.clear()
            historyLoaded = true
            dirtyHistory = false
            prefs.edit().remove(Keys.HISTORY).apply()
        }
    }

    // =====================================================
    // Search History
    // =====================================================
    private const val MAX_SEARCH_HISTORY = 10

    fun getSearchHistory(): List<String> {
        cachedSearchHistory?.let { return it }
        synchronized(writeLock) {
            cachedSearchHistory?.let { return it }
            val raw = prefs.getString(Keys.SEARCH_HISTORY, null)
            val parsed = if (raw == null) {
                emptyList()
            } else {
                try {
                    val arr = JSONArray(raw)
                    val list = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        val q = arr.optString(i, "").trim()
                        if (q.isNotEmpty()) list.add(q)
                    }
                    java.util.Collections.unmodifiableList(list)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            cachedSearchHistory = parsed
            return parsed
        }
    }

    fun addSearchHistory(query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return getSearchHistory()
        synchronized(writeLock) {
            val current = getSearchHistory().toMutableList()
            current.removeAll { it.equals(trimmed, ignoreCase = true) }
            current.add(0, trimmed)
            val capped = java.util.Collections.unmodifiableList(current.take(MAX_SEARCH_HISTORY))
            val arr = JSONArray()
            for (item in capped) {
                arr.put(item)
            }
            cachedSearchHistory = capped
            prefs.edit().putString(Keys.SEARCH_HISTORY, arr.toString()).apply()
            return capped
        }
    }

    fun removeSearchHistoryItem(query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return getSearchHistory()
        synchronized(writeLock) {
            val current = getSearchHistory().toMutableList()
            val removed = current.removeAll { it.equals(trimmed, ignoreCase = true) }
            if (!removed) return current
            val immutable = java.util.Collections.unmodifiableList(current)
            val arr = JSONArray()
            for (item in immutable) {
                arr.put(item)
            }
            cachedSearchHistory = immutable
            prefs.edit().putString(Keys.SEARCH_HISTORY, arr.toString()).apply()
            return immutable
        }
    }

    fun clearSearchHistory() {
        synchronized(writeLock) {
            cachedSearchHistory = emptyList()
            prefs.edit().remove(Keys.SEARCH_HISTORY).apply()
        }
    }

    private fun ensureWatchedLoaded() {
        if (watchedLoaded) return
        synchronized(writeLock) {
            if (watchedLoaded) return
            watchedEpisodesRam.clear()
            val raw = prefs.getString(Keys.WATCHED_EPISODES, null)
            if (raw != null) {
                runCatching {
                    val obj = JSONObject(raw)
                    for (k in obj.keys()) {
                        val arr = obj.optJSONArray(k) ?: continue
                        val set = LinkedHashSet<Int>(arr.length())
                        for (i in 0 until arr.length()) {
                            val ep = arr.optInt(i, -1)
                            if (ep > 0) set.add(ep)
                        }
                        if (set.isNotEmpty()) {
                            watchedEpisodesRam[k] = java.util.Collections.unmodifiableSet(set)
                        }
                    }
                }
            }
            watchedLoaded = true
        }
    }

    // =====================================================
    // Watched Episodes & Per-Series Skip Intro
    // =====================================================
    fun getAllWatchedEpisodesMap(): Map<String, Set<Int>> {
        ensureWatchedLoaded()
        return LinkedHashMap(watchedEpisodesRam)
    }

    fun getWatchedEpisodes(donghuaId: String): Set<Int> {
        if (donghuaId.isBlank()) return emptySet()
        ensureWatchedLoaded()
        return watchedEpisodesRam[donghuaId].orEmpty()
    }

    fun markEpisodeWatched(donghuaId: String, episodeNum: Int) {
        if (donghuaId.isBlank() || episodeNum <= 0) return
        synchronized(writeLock) {
            ensureWatchedLoaded()
            val set = watchedEpisodesRam[donghuaId]?.toMutableSet() ?: LinkedHashSet()
            if (!set.add(episodeNum)) return
            watchedEpisodesRam[donghuaId] = java.util.Collections.unmodifiableSet(set)
            if (watchedEpisodesRam.size > MAX_WATCHED_SERIES) {
                val iter = watchedEpisodesRam.keys.iterator()
                while (watchedEpisodesRam.size > MAX_WATCHED_SERIES && iter.hasNext()) {
                    val k = iter.next()
                    if (k != donghuaId) iter.remove()
                }
            }
            dirtyWatched = true
            scheduleDebouncedPersist()
        }
    }

    fun markEpisodesWatched(donghuaId: String, episodeNumbers: Collection<Int>) {
        if (donghuaId.isBlank() || episodeNumbers.isEmpty()) return
        synchronized(writeLock) {
            ensureWatchedLoaded()
            val set = watchedEpisodesRam[donghuaId]?.toMutableSet() ?: LinkedHashSet()
            var changed = false
            for (ep in episodeNumbers) {
                if (ep > 0 && set.add(ep)) changed = true
            }
            if (!changed) return
            watchedEpisodesRam[donghuaId] = java.util.Collections.unmodifiableSet(set.sorted().toCollection(LinkedHashSet()))
            if (watchedEpisodesRam.size > MAX_WATCHED_SERIES) {
                val iter = watchedEpisodesRam.keys.iterator()
                while (watchedEpisodesRam.size > MAX_WATCHED_SERIES && iter.hasNext()) {
                    val k = iter.next()
                    if (k != donghuaId) iter.remove()
                }
            }
            dirtyWatched = true
            scheduleDebouncedPersist()
        }
    }

    fun clearWatchedEpisodes(donghuaId: String) {
        if (donghuaId.isBlank()) return
        synchronized(writeLock) {
            ensureWatchedLoaded()
            if (watchedEpisodesRam.remove(donghuaId) == null) return
            dirtyWatched = true
            scheduleDebouncedPersist()
        }
    }

    private fun getSkipIntroMap(): Map<String, Int> {
        cachedSkipIntroMap?.let { return it }
        synchronized(writeLock) {
            cachedSkipIntroMap?.let { return it }
            val raw = prefs.getString(Keys.SKIP_INTRO_MAP, null)
            val parsed = if (raw == null) {
                emptyMap()
            } else {
                try {
                    val obj = JSONObject(raw)
                    val map = LinkedHashMap<String, Int>()
                    for (k in obj.keys()) {
                        map[k] = obj.optInt(k, 85).coerceIn(15, 240)
                    }
                    java.util.Collections.unmodifiableMap(map)
                } catch (_: Exception) {
                    emptyMap()
                }
            }
            cachedSkipIntroMap = parsed
            return parsed
        }
    }

    fun getMovieSkipIntroSec(donghuaId: String): Int {
        if (donghuaId.isBlank()) return 85
        return getSkipIntroMap()[donghuaId] ?: 85
    }

    fun setMovieSkipIntroSec(donghuaId: String, sec: Int) {
        if (donghuaId.isBlank()) return
        val clamped = sec.coerceIn(15, 240)
        synchronized(writeLock) {
            val current = getSkipIntroMap().toMutableMap()
            current[donghuaId] = clamped
            cachedSkipIntroMap = java.util.Collections.unmodifiableMap(current)
            val obj = JSONObject()
            for ((k, v) in current) {
                obj.put(k, v)
            }
            prefs.edit().putString(Keys.SKIP_INTRO_MAP, obj.toString()).apply()
        }
    }

    private fun getSkipOutroMap(): Map<String, Int> {
        cachedSkipOutroMap?.let { return it }
        synchronized(writeLock) {
            cachedSkipOutroMap?.let { return it }
            val raw = prefs.getString(Keys.SKIP_OUTRO_MAP, null)
            val parsed = if (raw == null) {
                emptyMap()
            } else {
                try {
                    val obj = JSONObject(raw)
                    val map = LinkedHashMap<String, Int>()
                    for (k in obj.keys()) {
                        map[k] = obj.optInt(k, 0).coerceIn(0, 90)
                    }
                    java.util.Collections.unmodifiableMap(map)
                } catch (_: Exception) {
                    emptyMap()
                }
            }
            cachedSkipOutroMap = parsed
            return parsed
        }
    }

    fun getMovieSkipOutroSec(donghuaId: String, settings: AppSettings = getSettings()): Int {
        if (donghuaId.isBlank()) {
            return if (settings.autoSkipOutro) settings.defaultOutroSec.coerceIn(10, 90) else 0
        }
        val custom = getSkipOutroMap()[donghuaId]
        return custom ?: if (settings.autoSkipOutro) settings.defaultOutroSec.coerceIn(10, 90) else 0
    }

    fun setMovieSkipOutroSec(donghuaId: String, sec: Int) {
        if (donghuaId.isBlank()) return
        val clamped = sec.coerceIn(0, 90)
        synchronized(writeLock) {
            val current = getSkipOutroMap().toMutableMap()
            current[donghuaId] = clamped
            cachedSkipOutroMap = java.util.Collections.unmodifiableMap(current)
            val obj = JSONObject()
            for ((k, v) in current) {
                obj.put(k, v)
            }
            prefs.edit().putString(Keys.SKIP_OUTRO_MAP, obj.toString()).apply()
        }
    }

    // =====================================================
    // Favorites
    // =====================================================
    fun getFavorites(): List<String> {
        cachedFavorites?.let { return it }
        synchronized(writeLock) {
            cachedFavorites?.let { return it }
            val raw = prefs.getString(Keys.FAVORITES, null)
            val parsed = if (raw == null) {
                emptyList()
            } else {
                try {
                    val arr = JSONArray(raw)
                    java.util.Collections.unmodifiableList(
                        List(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotBlank() }.distinct()
                    )
                } catch (_: Exception) {
                    emptyList()
                }
            }
            cachedFavorites = parsed
            return parsed
        }
    }

    private fun ensureFavoriteMoviesLoaded() {
        if (favoriteMoviesLoaded) return
        synchronized(writeLock) {
            if (favoriteMoviesLoaded) return
            favoriteMoviesRam.clear()
            val raw = prefs.getString(Keys.FAVORITE_MOVIES, null)
            if (raw != null) {
                runCatching {
                    val obj = JSONObject(raw)
                    for (k in obj.keys()) {
                        val mJson = obj.optJSONObject(k) ?: continue
                        favoriteMoviesRam[k] = movieFromJson(mJson)
                    }
                }
            }
            favoriteMoviesLoaded = true
        }
    }

    fun getFavoriteMoviesMap(): Map<String, DonghuaMovie> {
        ensureFavoriteMoviesLoaded()
        return LinkedHashMap(favoriteMoviesRam)
    }

    private fun saveFavoriteMoviesMap(map: Map<String, DonghuaMovie>) {
        favoriteMoviesRam.clear()
        favoriteMoviesRam.putAll(map)
        favoriteMoviesLoaded = true
        dirtyFavoriteMovies = true
        scheduleDebouncedPersist()
    }

    fun saveFavoriteMovieSnapshot(movie: DonghuaMovie) {
        if (movie.id.isBlank()) return
        synchronized(writeLock) {
            ensureFavoriteMoviesLoaded()
            favoriteMoviesRam[movie.id] = movie
            dirtyFavoriteMovies = true
            scheduleDebouncedPersist()
        }
    }

    fun backfillFavoriteMovies(candidates: List<DonghuaMovie>): Map<String, DonghuaMovie> {
        val favIds = getFavorites()
        if (favIds.isEmpty() || candidates.isEmpty()) return getFavoriteMoviesMap()
        synchronized(writeLock) {
            ensureFavoriteMoviesLoaded()
            var changed = false
            for (favId in favIds) {
                val found = candidates.firstOrNull { it.id == favId || it.slug == favId } ?: continue
                val prev = favoriteMoviesRam[favId]
                if (prev == null || found.latestEp > prev.latestEp || (prev.poster.isBlank() && found.poster.isNotBlank())) {
                    favoriteMoviesRam[favId] = if (found.id == favId) found else found.copy(id = favId)
                    changed = true
                }
            }
            if (changed) {
                dirtyFavoriteMovies = true
                scheduleDebouncedPersist()
            }
            return LinkedHashMap(favoriteMoviesRam)
        }
    }

    fun toggleFavorite(id: String, movieSnapshot: DonghuaMovie? = null): Boolean {
        synchronized(writeLock) {
            val favs = getFavorites().toMutableList()
            val idx = favs.indexOf(id)
            val isFav = if (idx >= 0) {
                favs.removeAt(idx)
                false
            } else {
                favs.add(0, id)
                true
            }
            val arr = JSONArray()
            favs.forEach { arr.put(it) }
            cachedFavorites = java.util.Collections.unmodifiableList(favs)
            prefs.edit().putString(Keys.FAVORITES, arr.toString()).apply()
            val favMap = getFavoriteMoviesMap().toMutableMap()
            if (isFav && movieSnapshot != null) {
                favMap[id] = if (movieSnapshot.id == id) movieSnapshot else movieSnapshot.copy(id = id)
                saveFavoriteMoviesMap(favMap)
            } else if (!isFav && favMap.remove(id) != null) {
                saveFavoriteMoviesMap(favMap)
            }
            return isFav
        }
    }

    // =====================================================
    // Favorite New-Episode Meta
    // =====================================================
    fun getFavoriteMetaMap(): Map<String, FavoriteEpisodeMeta> {
        cachedFavoriteMeta?.let { return it }
        synchronized(writeLock) {
            cachedFavoriteMeta?.let { return it }
            val raw = prefs.getString(Keys.FAVORITES_EP_META, null)
            val parsed = if (raw == null) {
                emptyMap()
            } else {
                try {
                    val obj = JSONObject(raw)
                    val map = LinkedHashMap<String, FavoriteEpisodeMeta>()
                    for (k in obj.keys()) {
                        val m = obj.optJSONObject(k) ?: continue
                        map[k] = FavoriteEpisodeMeta(
                            donghuaId = m.optString("donghuaId", k),
                            lastSeenEp = m.optInt("lastSeenEp", 1),
                            latestKnownEp = m.optInt("latestKnownEp", 1),
                            newEpCount = m.optInt("newEpCount", 0),
                            lastCheckedAt = m.optLong("lastCheckedAt", 0L)
                        )
                    }
                    java.util.Collections.unmodifiableMap(map)
                } catch (_: Exception) {
                    emptyMap()
                }
            }
            cachedFavoriteMeta = parsed
            return parsed
        }
    }

    fun saveFavoriteMetaMap(map: Map<String, FavoriteEpisodeMeta>) {
        synchronized(writeLock) {
            val root = JSONObject()
            for ((k, v) in map) {
                root.put(
                    k,
                    JSONObject().apply {
                        put("donghuaId", v.donghuaId)
                        put("lastSeenEp", v.lastSeenEp)
                        put("latestKnownEp", v.latestKnownEp)
                        put("newEpCount", v.newEpCount)
                        put("lastCheckedAt", v.lastCheckedAt)
                    }
                )
            }
            cachedFavoriteMeta = java.util.Collections.unmodifiableMap(LinkedHashMap(map))
            prefs.edit().putString(Keys.FAVORITES_EP_META, root.toString()).apply()
        }
    }

    fun markFavoriteEpisodeSeen(donghuaId: String, latestEp: Int): Map<String, FavoriteEpisodeMeta> {
        synchronized(writeLock) {
            val map = getFavoriteMetaMap().toMutableMap()
            val safeEp = latestEp.coerceAtLeast(1)
            val prevKnown = map[donghuaId]?.latestKnownEp ?: 1
            map[donghuaId] = FavoriteEpisodeMeta(
                donghuaId = donghuaId,
                lastSeenEp = safeEp,
                latestKnownEp = maxOf(safeEp, prevKnown),
                newEpCount = 0,
                lastCheckedAt = System.currentTimeMillis()
            )
            saveFavoriteMetaMap(map)
            return java.util.Collections.unmodifiableMap(map)
        }
    }

    // =====================================================
    // Offline HLS Episodes Index
    // =====================================================
    fun getOfflineEpisodes(): Map<String, OfflineEpisodeRecord> {
        cachedOfflineEpisodes?.let { return it }
        synchronized(writeLock) {
            cachedOfflineEpisodes?.let { return it }
            val raw = prefs.getString(Keys.OFFLINE_EPISODES, null)
            val parsed = if (raw == null) {
                emptyMap()
            } else {
                try {
                    val obj = JSONObject(raw)
                    val map = LinkedHashMap<String, OfflineEpisodeRecord>()
                    for (k in obj.keys()) {
                        val o = obj.optJSONObject(k) ?: continue
                        val urlsArr = o.optJSONArray("cachedUrls")
                        val urls = if (urlsArr != null) {
                            List(urlsArr.length()) { i -> urlsArr.optString(i) }
                        } else emptyList()
                        map[k] = OfflineEpisodeRecord(
                            key = o.optString("key", k),
                            donghuaId = o.optString("donghuaId", ""),
                            title = o.optString("title", ""),
                            poster = o.optString("poster", ""),
                            episodeNum = o.optInt("episodeNum", 1),
                            episodeName = o.optString("episodeName", ""),
                            serverName = o.optString("serverName", ""),
                            streamUrl = o.optString("streamUrl", ""),
                            localM3u8Path = o.optString("localM3u8Path", ""),
                            cachedUrls = urls,
                            segmentCount = o.optInt("segmentCount", 0),
                            approxBytes = o.optLong("approxBytes", 0L),
                            savedAt = o.optLong("savedAt", 0L)
                        )
                    }
                    java.util.Collections.unmodifiableMap(map)
                } catch (_: Exception) {
                    emptyMap()
                }
            }
            cachedOfflineEpisodes = parsed
            return parsed
        }
    }

    private fun serializeOfflineMap(map: Map<String, OfflineEpisodeRecord>): String {
        val root = JSONObject()
        for ((k, v) in map) {
            root.put(
                k,
                JSONObject().apply {
                    put("key", v.key)
                    put("donghuaId", v.donghuaId)
                    put("title", v.title)
                    put("poster", v.poster)
                    put("episodeNum", v.episodeNum)
                    put("episodeName", v.episodeName)
                    put("serverName", v.serverName)
                    put("streamUrl", v.streamUrl)
                    put("localM3u8Path", v.localM3u8Path)
                    put("cachedUrls", JSONArray(v.cachedUrls))
                    put("segmentCount", v.segmentCount)
                    put("approxBytes", v.approxBytes)
                    put("savedAt", v.savedAt)
                }
            )
        }
        return root.toString()
    }

    fun saveOfflineEpisode(record: OfflineEpisodeRecord) {
        synchronized(writeLock) {
            val map = getOfflineEpisodes().toMutableMap()
            map[record.key] = record
            cachedOfflineEpisodes = java.util.Collections.unmodifiableMap(map)
            prefs.edit().putString(Keys.OFFLINE_EPISODES, serializeOfflineMap(map)).apply()
        }
    }

    fun deleteOfflineEpisode(key: String) {
        synchronized(writeLock) {
            val map = getOfflineEpisodes().toMutableMap()
            if (map.remove(key) == null) return
            cachedOfflineEpisodes = java.util.Collections.unmodifiableMap(map)
            prefs.edit().putString(Keys.OFFLINE_EPISODES, serializeOfflineMap(map)).apply()
        }
    }

    // =====================================================
    // Sources
    // =====================================================
    fun getSources(): List<DonghuaSource> {
        cachedSources?.let { return it }
        synchronized(writeLock) {
            cachedSources?.let { return it }
            val raw = prefs.getString(Keys.SOURCES, null)
            if (raw != null) {
                try {
                    val arr = JSONArray(raw)
                    if (arr.length() > 0) {
                        val list = List(arr.length()) { i -> sourceFromJson(arr.getJSONObject(i)) }
                        if (!prefs.contains(Keys.SOURCES_V5_YAN_NOW_NO_NGUONC)) {
                            val migrated = InitialData.DEFAULT_BUILT_IN_SOURCES
                            saveSources(migrated)
                            prefs.edit()
                                .putString(Keys.SOURCES_V5_YAN_NOW_NO_NGUONC, "1")
                                .putString(Keys.SOURCES_V57_WITH_VSMOV, "1")
                                .putString(Keys.SOURCES_V59_WITH_500PHIM, "1")
                                .putString(Keys.SOURCES_V61_WITH_NGUONC_KKPHIM, "1")
                                .putString(Keys.SOURCES_V70_NO_VSMOV, "1")
                                .putString(Keys.SOURCES_V79_YAN_YOU, "1")
                                .putString(Keys.SOURCES_V86_NO_CUSTOM_WEB, "1")
                                .remove(Keys.CUSTOM_MOVIES)
                                .apply()
                            cachedCustomMovies = emptyList()
                            cachedSources = migrated
                            return migrated
                        }
                        if (!prefs.contains(Keys.SOURCES_V57_WITH_VSMOV) ||
                            !prefs.contains(Keys.SOURCES_V59_WITH_500PHIM) ||
                            !prefs.contains(Keys.SOURCES_V61_WITH_NGUONC_KKPHIM) ||
                            !prefs.contains(Keys.SOURCES_V70_NO_VSMOV) ||
                            !prefs.contains(Keys.SOURCES_V79_YAN_YOU) ||
                            !prefs.contains(Keys.SOURCES_V86_NO_CUSTOM_WEB)
                        ) {
                            val cleaned = list.filterNot {
                                it.isCustom ||
                                    it.id.equals("VSMov", ignoreCase = true) ||
                                    it.url.contains("vsmov.com", ignoreCase = true)
                            }.map { src ->
                                if (src.id == "YanHH3DNow" || src.url.contains("yanhh3d.now", ignoreCase = true)) {
                                    src.copy(
                                        url = com.hoathinh3d.donghua.data.source.YanHh3dNowScraper.migrateLegacyDomainUrl(src.url)
                                            .ifBlank { com.hoathinh3d.donghua.data.source.YanHh3dNowScraper.YAN_NOW_BASE },
                                        desc = src.desc.replace("yanhh3d.now", "yanhh3d.you", ignoreCase = true)
                                    )
                                } else {
                                    src
                                }
                            }
                            val existingIds = cleaned.map { it.id }.toHashSet()
                            val missingBuiltIns = InitialData.DEFAULT_BUILT_IN_SOURCES.filter { !existingIds.contains(it.id) }
                            val merged = if (missingBuiltIns.isNotEmpty()) {
                                cleaned + missingBuiltIns
                            } else {
                                cleaned
                            }
                            saveSources(merged)
                            val ed = prefs.edit()
                                .putString(Keys.SOURCES_V57_WITH_VSMOV, "1")
                                .putString(Keys.SOURCES_V59_WITH_500PHIM, "1")
                                .putString(Keys.SOURCES_V61_WITH_NGUONC_KKPHIM, "1")
                                .putString(Keys.SOURCES_V70_NO_VSMOV, "1")
                                .putString(Keys.SOURCES_V79_YAN_YOU, "1")
                                .putString(Keys.SOURCES_V86_NO_CUSTOM_WEB, "1")
                                .remove(Keys.CUSTOM_MOVIES)
                            val validIds = merged.map { it.id }.toHashSet()
                            val settingsRaw = prefs.getString(Keys.SETTINGS, null)
                            if (!settingsRaw.isNullOrBlank()) {
                                runCatching {
                                    val sObj = JSONObject(settingsRaw)
                                    val prefId = sObj.optString("preferredSource", "YanHH3DNow")
                                    if (prefId.isNotBlank() && !validIds.contains(prefId)) {
                                        sObj.put("preferredSource", "YanHH3DNow")
                                        ed.putString(Keys.SETTINGS, sObj.toString())
                                        cachedSettings = null
                                    }
                                }
                            }
                            ed.apply()
                            cachedCustomMovies = emptyList()
                            cachedSources = merged
                            return merged
                        }
                        val cleanBuiltIns = list.filterNot { it.isCustom }
                        val imm = java.util.Collections.unmodifiableList(
                            cleanBuiltIns.ifEmpty { InitialData.DEFAULT_BUILT_IN_SOURCES }
                        )
                        cachedSources = imm
                        return imm
                    }
                } catch (_: Exception) {
                }
            }
            prefs.edit()
                .putString(Keys.SOURCES_V5_YAN_NOW_NO_NGUONC, "1")
                .putString(Keys.SOURCES_V57_WITH_VSMOV, "1")
                .putString(Keys.SOURCES_V59_WITH_500PHIM, "1")
                .putString(Keys.SOURCES_V61_WITH_NGUONC_KKPHIM, "1")
                .putString(Keys.SOURCES_V70_NO_VSMOV, "1")
                .putString(Keys.SOURCES_V79_YAN_YOU, "1")
                .putString(Keys.SOURCES_V86_NO_CUSTOM_WEB, "1")
                .remove(Keys.CUSTOM_MOVIES)
                .apply()
            cachedCustomMovies = emptyList()
            saveSources(InitialData.DEFAULT_BUILT_IN_SOURCES)
            return InitialData.DEFAULT_BUILT_IN_SOURCES
        }
    }

    fun saveSources(sources: List<DonghuaSource>) {
        synchronized(writeLock) {
            val arr = JSONArray()
            sources.forEach { arr.put(sourceToJson(it)) }
            cachedSources = java.util.Collections.unmodifiableList(sources.toList())
            prefs.edit().putString(Keys.SOURCES, arr.toString()).apply()
        }
    }

    data class ToggleSourceResult(
        val ok: Boolean,
        val sources: List<DonghuaSource>,
        val reason: String? = null
    )

    fun toggleSourceEnabled(id: String): ToggleSourceResult {
        synchronized(writeLock) {
            val sources = getSources()
            val target = sources.firstOrNull { it.id == id }
                ?: return ToggleSourceResult(false, sources, "Không tìm thấy nguồn")
            val enabledCount = sources.count { it.enabled }
            if (target.enabled && enabledCount <= 1) {
                return ToggleSourceResult(false, sources, "Phải giữ ít nhất 1 nguồn phim hoạt động!")
            }
            val updated = sources.map { if (it.id == id) it.copy(enabled = !it.enabled) else it }
            saveSources(updated)
            return ToggleSourceResult(true, updated)
        }
    }

    fun deleteSource(id: String) {
        synchronized(writeLock) {
            val updated = getSources().filterNot { it.id == id }
            saveSources(updated)
        }
    }

    fun getRemoteSourceDomains(): Map<String, String> {
        if (!::prefs.isInitialized) return emptyMap()
        val raw = prefs.getString(Keys.REMOTE_SOURCE_DOMAINS, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>()
            for (k in obj.keys()) {
                val norm = RemoteSourceConfig.normalizeHttpBaseUrl(obj.optString(k))
                if (norm != null) map[k] = norm
            }
            map
        }.getOrDefault(emptyMap())
    }

    fun saveRemoteSourceDomains(domains: Map<String, String>) {
        if (!::prefs.isInitialized) return
        synchronized(writeLock) {
            val obj = JSONObject()
            for ((k, v) in domains) {
                val norm = RemoteSourceConfig.normalizeHttpBaseUrl(v)
                if (norm != null) obj.put(k, norm)
            }
            prefs.edit().putString(Keys.REMOTE_SOURCE_DOMAINS, obj.toString()).apply()
        }
    }

    fun getRemoteDomainAliases(): Map<String, String> {
        if (!::prefs.isInitialized) return emptyMap()
        val raw = prefs.getString(Keys.REMOTE_DOMAIN_ALIASES, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>()
            for (k in obj.keys()) {
                val host = RemoteSourceConfig.extractHost(k)
                val norm = RemoteSourceConfig.normalizeHttpBaseUrl(obj.optString(k))
                if (host.isNotBlank() && norm != null) map[host] = norm
            }
            map
        }.getOrDefault(emptyMap())
    }

    fun saveRemoteDomainAliases(aliases: Map<String, String>) {
        if (!::prefs.isInitialized) return
        synchronized(writeLock) {
            val obj = JSONObject()
            for ((k, v) in aliases) {
                val host = RemoteSourceConfig.extractHost(k)
                val norm = RemoteSourceConfig.normalizeHttpBaseUrl(v)
                if (host.isNotBlank() && norm != null) obj.put(host, norm)
            }
            prefs.edit().putString(Keys.REMOTE_DOMAIN_ALIASES, obj.toString()).apply()
        }
    }

    fun updateBuiltInSourceUrls(domains: Map<String, String>): Boolean {
        if (!::prefs.isInitialized || domains.isEmpty()) return false
        synchronized(writeLock) {
            val current = getSources()
            var changed = false
            val updated = current.map { src ->
                if (!src.isCustom) {
                    val overrideUrl = RemoteSourceConfig.normalizeHttpBaseUrl(domains[src.id])
                    if (overrideUrl != null && !src.url.equals(overrideUrl, ignoreCase = true)) {
                        changed = true
                        val oldHost = RemoteSourceConfig.extractHost(src.url)
                        val newHost = RemoteSourceConfig.extractHost(overrideUrl)
                        val updatedDesc = if (oldHost.isNotBlank() && newHost.isNotBlank()) {
                            src.desc.replace(oldHost, newHost, ignoreCase = true)
                        } else src.desc
                        src.copy(url = overrideUrl, desc = updatedDesc)
                    } else src
                } else {
                    src
                }
            }
            if (changed) {
                saveSources(updated)
            }
            return changed
        }
    }

    // =====================================================
    // Settings
    // =====================================================
    fun getSettings(): AppSettings {
        cachedSettings?.let { return it }
        synchronized(writeLock) {
            cachedSettings?.let { return it }
            val raw = prefs.getString(Keys.SETTINGS, null)
            if (raw == null) {
                prefs.edit()
                    .putString(Keys.AUDIO_DEFAULT_TM_MIGRATED, "1")
                    .putString(Keys.APPEARANCE_DEFAULTS_V45, "1")
                    .putString(Keys.APPEARANCE_TWO_MODES_V51, "1")
                    .putString(Keys.QUALITY_AUTO_DEFAULT_V55, "1")
                    .putString(Keys.QUALITY_AUTO_TM_DEFAULT_V58, "1")
                    .putString(Keys.QUALITY_BEST_SOURCE_DEFAULT_V59, "1")
                    .putString(Keys.AUTO_CLEAR_CACHE_DEFAULT_V76, "1")
                    .apply()
                return AppSettings().also { cachedSettings = it }
            }
            return try {
                val obj = JSONObject(raw)
                val rawThemeWire = obj.optString("theme", "pearl")
                val darkModeRaw = obj.optString("darkMode", "")
                val parsedTheme = ThemePreset.fromWire(rawThemeWire).wireValue
                val isSunsetDark = parsedTheme == ThemePreset.DARK.wireValue ||
                    (rawThemeWire.isBlank() && darkModeRaw == "dark")
                val theme = if (isSunsetDark) ThemePreset.DARK.wireValue else ThemePreset.PEARL.wireValue
                val darkMode = if (isSunsetDark) "dark" else "light"
                var defaultAudio = obj.optString("defaultAudio", "Thuyết Minh")
                if (defaultAudio != "Vietsub" && defaultAudio != "Thuyết Minh") {
                    defaultAudio = "Thuyết Minh"
                }
                var preferredSource = obj.optString("preferredSource", "YanHH3DNow")
                val validSourceIds = getSources().map { it.id }.toSet()
                if (preferredSource.isBlank() || !validSourceIds.contains(preferredSource)) {
                    preferredSource = "YanHH3DNow"
                }

                if (!prefs.contains(Keys.AUDIO_DEFAULT_TM_MIGRATED)) {
                    defaultAudio = "Thuyết Minh"
                    prefs.edit().putString(Keys.AUDIO_DEFAULT_TM_MIGRATED, "1").apply()
                }

                val extObj = obj.optJSONObject("extensions")
                val rawVoice = extObj?.optString("aiDubVoice", "female")?.trim()?.lowercase().orEmpty()
                val safeVoice = if (rawVoice == "male") "male" else "female"
                val extensions = ExtensionSettings(
                    adblock = extObj?.optBoolean("adblock", true) ?: true,
                    aiUpscale = extObj?.optBoolean("aiUpscale", false) ?: false,
                    bilingualSub = extObj?.optBoolean("bilingualSub", false) ?: false,
                    aiDubEnabled = extObj?.optBoolean("aiDubEnabled", false) ?: false,
                    aiDubVoice = safeVoice,
                    aiDubBgVolume = (extObj?.optInt("aiDubBgVolume", 25) ?: 25).coerceIn(10, 80),
                    aiDubWorkerUrl = extObj?.optString("aiDubWorkerUrl", "")?.trim().orEmpty(),
                    aiDubWhisperApiKey = extObj?.optString("aiDubWhisperApiKey", "")?.trim().orEmpty(),
                    aiDubLlmApiKey = extObj?.optString("aiDubLlmApiKey", "")?.trim().orEmpty(),
                    aiDubLlmModel = extObj?.optString("aiDubLlmModel", "")?.trim().orEmpty()
                )

                val needsV45Migration = !prefs.contains(Keys.APPEARANCE_DEFAULTS_V45)
                val needsTwoModesMigration = !prefs.contains(Keys.APPEARANCE_TWO_MODES_V51)
                val needsQualityAutoMigration = !prefs.contains(Keys.QUALITY_AUTO_DEFAULT_V55)
                val needsAutoTmMigration = !prefs.contains(Keys.QUALITY_AUTO_TM_DEFAULT_V58)
                val needsBestSourceMigration = !prefs.contains(Keys.QUALITY_BEST_SOURCE_DEFAULT_V59)
                val needsAutoClearCacheMigration = !prefs.contains(Keys.AUTO_CLEAR_CACHE_DEFAULT_V76)
                if (needsAutoTmMigration) {
                    defaultAudio = "Thuyết Minh"
                }
                val loaded = AppSettings(
                    deviceMode = obj.optString("deviceMode", "auto"),
                    theme = theme,
                    darkMode = darkMode,
                    glassBlur = if (needsV45Migration) 32 else obj.optInt("glassBlur", 32).coerceIn(8, 40),
                    glassOpacity = if (needsV45Migration) 52 else obj.optInt("glassOpacity", 52).coerceIn(10, 90),
                    ambientOrbs = if (needsV45Migration) true else obj.optBoolean("ambientOrbs", true),
                    preferredSource = preferredSource,
                    cloudAutoSync = obj.optBoolean("cloudAutoSync", true),
                    autoNext = obj.optBoolean("autoNext", true),
                    autoSkipIntro = obj.optBoolean("autoSkipIntro", false),
                    autoSkipOutro = obj.optBoolean("autoSkipOutro", false),
                    defaultOutroSec = obj.optInt("defaultOutroSec", 20).coerceIn(10, 90),
                    seekStep = obj.optInt("seekStep", 10),
                    bilingualSub = obj.optBoolean("bilingualSub", false),
                    defaultAudio = defaultAudio,
                    defaultQuality = if (needsQualityAutoMigration || needsAutoTmMigration || needsBestSourceMigration) {
                        "Nguồn tốt nhất"
                    } else {
                        obj.optString("defaultQuality", "Nguồn tốt nhất")
                    },
                    aspectRatio = obj.optString("aspectRatio", "16:9"),
                    volume = obj.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f),
                    playbackSpeed = obj.optDouble("playbackSpeed", 1.0).toFloat().coerceIn(0.25f, 2f),
                    extensions = extensions,
                    subtitleScale = obj.optDouble("subtitleScale", 0.055).toFloat().coerceIn(0.035f, 0.095f),
                    subtitleBottomPct = obj.optDouble("subtitleBottomPct", 0.08).toFloat().coerceIn(0.04f, 0.30f),
                    subtitleBgAlpha = obj.optInt("subtitleBgAlpha", 175).coerceIn(0, 240),
                    subtitleTextColor = obj.optInt("subtitleTextColor", -1),
                    reducedMotion = obj.optBoolean("reducedMotion", false),
                    nightModeDrc = obj.optBoolean("nightModeDrc", false),
                    autoClearCacheOnExit = if (needsAutoClearCacheMigration) true else obj.optBoolean("autoClearCacheOnExit", true),
                    autoUpdateApp = obj.optBoolean("autoUpdateApp", true),
                    updateManifestUrl = AppUpdateChecker.resolveEffectiveManifestUrl(obj.optString("updateManifestUrl", "")),
                    showHomeHero = if (needsV45Migration) true else obj.optBoolean("showHomeHero", true),
                    showHomeContinue = if (needsV45Migration) true else obj.optBoolean("showHomeContinue", true),
                    showHomeTrending = if (needsV45Migration) true else obj.optBoolean("showHomeTrending", true)
                )
                if (needsV45Migration || needsTwoModesMigration || needsQualityAutoMigration || needsAutoTmMigration || needsBestSourceMigration || needsAutoClearCacheMigration) {
                    prefs.edit()
                        .putString(Keys.SETTINGS, settingsToJson(loaded).toString())
                        .putString(Keys.APPEARANCE_DEFAULTS_V45, "1")
                        .putString(Keys.APPEARANCE_TWO_MODES_V51, "1")
                        .putString(Keys.QUALITY_AUTO_DEFAULT_V55, "1")
                        .putString(Keys.QUALITY_AUTO_TM_DEFAULT_V58, "1")
                        .putString(Keys.QUALITY_BEST_SOURCE_DEFAULT_V59, "1")
                        .putString(Keys.AUTO_CLEAR_CACHE_DEFAULT_V76, "1")
                        .apply()
                }
                cachedSettings = loaded
                loaded
            } catch (_: Exception) {
                AppSettings().also { cachedSettings = it }
            }
        }
    }

    fun saveSettings(updated: AppSettings): AppSettings {
        synchronized(writeLock) {
            cachedSettings = updated.copy(
                updateManifestUrl = AppUpdateChecker.resolveEffectiveManifestUrl(updated.updateManifestUrl)
            )
            prefs.edit()
                .putString(Keys.SETTINGS, settingsToJson(updated).toString())
                .putString(Keys.APPEARANCE_DEFAULTS_V45, "1")
                .putString(Keys.APPEARANCE_TWO_MODES_V51, "1")
                .putString(Keys.QUALITY_AUTO_DEFAULT_V55, "1")
                .putString(Keys.QUALITY_AUTO_TM_DEFAULT_V58, "1")
                .putString(Keys.QUALITY_BEST_SOURCE_DEFAULT_V59, "1")
                .putString(Keys.AUTO_CLEAR_CACHE_DEFAULT_V76, "1")
                .apply()
            return updated
        }
    }

    fun resetSettingsToDefaults(): AppSettings {
        val defaults = AppSettings()
        return saveSettings(defaults)
    }

    // =====================================================
    // Google User
    // =====================================================
    fun getUser(): UserProfile? {
        if (userCacheLoaded) return cachedUser
        synchronized(writeLock) {
            if (userCacheLoaded) return cachedUser
            val raw = prefs.getString(Keys.GOOGLE_USER, null)
            val parsed = if (raw == null) {
                null
            } else {
                try {
                    val obj = JSONObject(raw)
                    UserProfile(
                        name = obj.optString("name", "Đạo Hữu Tu Tiên"),
                        email = obj.optString("email", ""),
                        avatar = obj.optString("avatar", "Đ"),
                        lastSync = if (obj.isNull("lastSync")) null else obj.optLong("lastSync")
                    )
                } catch (_: Exception) {
                    null
                }
            }
            cachedUser = parsed
            userCacheLoaded = true
            return parsed
        }
    }

    fun saveUser(user: UserProfile?) {
        synchronized(writeLock) {
            cachedUser = user
            userCacheLoaded = true
            if (user == null) {
                prefs.edit().remove(Keys.GOOGLE_USER).apply()
            } else {
                val obj = JSONObject().apply {
                    put("name", user.name)
                    put("email", user.email)
                    put("avatar", user.avatar)
                    put("lastSync", user.lastSync)
                }
                prefs.edit().putString(Keys.GOOGLE_USER, obj.toString()).apply()
            }
        }
    }

    // =====================================================
    // Custom Movies
    // =====================================================
    fun getCustomMovies(): List<DonghuaMovie> = emptyList()

    fun getAllMovies(): List<DonghuaMovie> = InitialData.INITIAL_DONGHUA_CATALOG

    // =====================================================
    // Backup / Restore & Cloud Snapshot
    // =====================================================
    private fun buildBackupPayload(compact: Boolean): JSONObject {
        flushPendingWrites()
        val historyObj = JSONObject()
        getHistory().forEach { (k, v) -> historyObj.put(k, watchProgressToJson(v)) }

        val favArr = JSONArray(getFavorites())
        val favMoviesObj = JSONObject().apply {
            getFavoriteMoviesMap().forEach { (k, v) ->
                put(
                    k,
                    if (compact) {
                        movieToJson(
                            v.copy(
                                description = null,
                                customWebUrl = null,
                                wpSources = null,
                                thumb = null
                            )
                        )
                    } else {
                        movieToJson(v)
                    }
                )
            }
        }
        val srcArr = JSONArray().apply {
            getSources().filterNot { it.isCustom }.forEach { s ->
                if (compact) {
                    put(JSONObject().apply {
                        put("id", s.id)
                        put("enabled", s.enabled)
                    })
                } else {
                    put(sourceToJson(s))
                }
            }
        }
        val watchedRaw = prefs.getString(Keys.WATCHED_EPISODES, null)
        val skipIntroRaw = prefs.getString(Keys.SKIP_INTRO_MAP, null)
        val skipOutroRaw = prefs.getString(Keys.SKIP_OUTRO_MAP, null)

        return JSONObject().apply {
            put("version", "3.5.0-universal")
            put("timestamp", System.currentTimeMillis())
            put("history", historyObj)
            put("favorites", favArr)
            put("favoriteMovies", favMoviesObj)
            put(if (compact) "sourceStates" else "sources", srcArr)
            put("settings", settingsToJson(getSettings(), includeSecrets = !compact))
            if (!watchedRaw.isNullOrBlank()) {
                runCatching { JSONObject(watchedRaw) }.getOrNull()?.let { put("watchedEpisodes", it) }
            }
            if (!skipIntroRaw.isNullOrBlank()) {
                runCatching { JSONObject(skipIntroRaw) }.getOrNull()?.let { put("skipIntroSec", it) }
            }
            if (!skipOutroRaw.isNullOrBlank()) {
                runCatching { JSONObject(skipOutroRaw) }.getOrNull()?.let { put("skipOutroSec", it) }
            }
            getUser()?.let { u ->
                put("user", JSONObject().apply {
                    put("name", u.name)
                    put("email", u.email)
                    put("avatar", u.avatar)
                    put("lastSync", u.lastSync)
                })
            }
        }
    }

    fun exportFullBackup(): String = buildBackupPayload(compact = false).toString(2)

    fun importFullBackup(jsonString: String): Boolean {
        return try {
            val payload = JSONObject(jsonString)
            synchronized(writeLock) {
                val ed = prefs.edit()
                payload.optJSONObject("history")?.let { ed.putString(Keys.HISTORY, it.toString()) }
                payload.optJSONArray("favorites")?.let { ed.putString(Keys.FAVORITES, it.toString()) }
                payload.optJSONObject("favoriteMovies")?.let { ed.putString(Keys.FAVORITE_MOVIES, it.toString()) }
                val srcs = payload.optJSONArray("sources") ?: payload.optJSONArray("sourcesList")
                val srcStates = payload.optJSONArray("sourceStates")
                if (srcs != null) {
                    val filtered = JSONArray()
                    for (i in 0 until srcs.length()) {
                        val obj = srcs.optJSONObject(i) ?: continue
                        if (!obj.optBoolean("isCustom", false)) {
                            filtered.put(obj)
                        }
                    }
                    ed.putString(Keys.SOURCES, filtered.toString())
                    ed.putString(Keys.SOURCES_V5_YAN_NOW_NO_NGUONC, "1")
                    ed.remove(Keys.SOURCES_V86_NO_CUSTOM_WEB)
                } else if (srcStates != null) {
                    val stateMap = HashMap<String, Boolean>()
                    for (i in 0 until srcStates.length()) {
                        val obj = srcStates.optJSONObject(i) ?: continue
                        val id = obj.optString("id")
                        if (id.isNotBlank()) stateMap[id] = obj.optBoolean("enabled", true)
                    }
                    val restoredArr = JSONArray()
                    InitialData.DEFAULT_BUILT_IN_SOURCES.forEach { base ->
                        val enabledVal = stateMap[base.id] ?: base.enabled
                        restoredArr.put(sourceToJson(base.copy(enabled = enabledVal)))
                    }
                    ed.putString(Keys.SOURCES, restoredArr.toString())
                    ed.putString(Keys.SOURCES_V5_YAN_NOW_NO_NGUONC, "1")
                    ed.remove(Keys.SOURCES_V86_NO_CUSTOM_WEB)
                }
                ed.remove(Keys.CUSTOM_MOVIES)
                payload.optJSONObject("settings")?.let {
                    ed.putString(Keys.SETTINGS, it.toString())
                    ed.putString(Keys.APPEARANCE_DEFAULTS_V45, "1")
                    ed.putString(Keys.APPEARANCE_TWO_MODES_V51, "1")
                    ed.putString(Keys.QUALITY_AUTO_DEFAULT_V55, "1")
                    ed.putString(Keys.QUALITY_AUTO_TM_DEFAULT_V58, "1")
                    ed.putString(Keys.QUALITY_BEST_SOURCE_DEFAULT_V59, "1")
                }
                payload.optJSONObject("user")?.let { ed.putString(Keys.GOOGLE_USER, it.toString()) }
                payload.optJSONObject("watchedEpisodes")?.let { ed.putString(Keys.WATCHED_EPISODES, it.toString()) }
                payload.optJSONObject("skipIntroSec")?.let { ed.putString(Keys.SKIP_INTRO_MAP, it.toString()) }
                payload.optJSONObject("skipOutroSec")?.let { ed.putString(Keys.SKIP_OUTRO_MAP, it.toString()) }
                ed.apply()
                invalidateInMemoryCaches()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun exportCompactSyncCode(): String {
        val rawBytes = buildBackupPayload(compact = true).toString().toByteArray(Charsets.UTF_8)
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(baos).use { it.write(rawBytes) }
        val compressed = baos.toByteArray()
        return "HH3D1:" + encodeUrlBase64(compressed)
    }

    private fun tryDecodeCompactToken(b64Payload: String): Boolean {
        val token = b64Payload.replace(Regex("""[\s\u200B-\u200D\uFEFF]"""), "")
        if (token.isEmpty()) return false
        val compressed = decodeUrlBase64(token) ?: return false
        val json = java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(compressed))
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        return importFullBackup(json)
    }

    fun importCompactSyncCode(code: String): Boolean {
        val clean = code
            .replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace("\uFEFF", "")
            .trim()
        if (clean.isEmpty()) return false
        if (clean.startsWith("{")) return importFullBackup(clean)

        val tokenRegex = Regex("""HH3D1:\s*([A-Za-z0-9\-_+/=]+(?:\r?\n[A-Za-z0-9\-_+/=]+)*)""", RegexOption.IGNORE_CASE)
        val match = tokenRegex.find(clean)
        if (match != null) {
            val candidate = match.groupValues[1]
            if (runCatching { tryDecodeCompactToken(candidate) }.getOrDefault(false)) {
                return true
            }
            val firstLine = candidate.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
            if (firstLine.isNotEmpty() && runCatching { tryDecodeCompactToken(firstLine) }.getOrDefault(false)) {
                return true
            }
        }

        val jsonStart = clean.indexOf('{')
        val jsonEnd = clean.lastIndexOf('}')
        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            return importFullBackup(clean.substring(jsonStart, jsonEnd + 1))
        }
        return false
    }

    private fun encodeUrlBase64(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(alphabet[(triple ushr 18) and 0x3F])
            sb.append(alphabet[(triple ushr 12) and 0x3F])
            if (hasB1) sb.append(alphabet[(triple ushr 6) and 0x3F])
            if (hasB2) sb.append(alphabet[triple and 0x3F])
            i += 3
        }
        return sb.toString()
    }

    private fun decodeUrlBase64(str: String): ByteArray? {
        if (str.isEmpty()) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream((str.length * 3) / 4)
        var acc = 0
        var bits = 0
        for (ch in str) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '-', '+' -> 62
                '_', '/' -> 63
                '=' -> break
                else -> if (ch.isWhitespace()) continue else return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    fun saveCloudSnapshot(): Long {
        val ts = System.currentTimeMillis()
        val json = exportFullBackup()
        prefs.edit().putString(Keys.CLOUD_BACKUP, json).apply()
        getUser()?.let { saveUser(it.copy(lastSync = ts)) }
        return ts
    }

    fun getCloudSnapshotTimestamp(): Long? {
        val raw = prefs.getString(Keys.CLOUD_BACKUP, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            val ts = obj.optLong("timestamp", 0L)
            if (ts > 0L) ts else null
        } catch (_: Exception) {
            null
        }
    }

    fun restoreCloudSnapshot(): Boolean {
        val raw = prefs.getString(Keys.CLOUD_BACKUP, null) ?: return false
        return importFullBackup(raw)
    }

    data class CloudSnapshotStats(
        val timestamp: Long,
        val historyCount: Int,
        val favoritesCount: Int,
        val customSourcesCount: Int
    )

    fun getCloudSnapshotStats(): CloudSnapshotStats? {
        val raw = prefs.getString(Keys.CLOUD_BACKUP, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            val ts = obj.optLong("timestamp", 0L)
            val histCount = obj.optJSONObject("history")?.length() ?: 0
            val favCount = obj.optJSONArray("favorites")?.length() ?: 0
            val srcs = obj.optJSONArray("sources") ?: obj.optJSONArray("sourcesList")
            var customSrc = 0
            if (srcs != null) {
                for (i in 0 until srcs.length()) {
                    if (srcs.optJSONObject(i)?.optBoolean("isCustom", false) == true) {
                        customSrc++
                    }
                }
            }
            CloudSnapshotStats(ts, histCount, favCount, customSrc)
        } catch (_: Exception) {
            null
        }
    }

    // JSON helpers
    private fun watchProgressToJson(v: WatchProgress) = JSONObject().apply {
        put("donghuaId", v.donghuaId)
        put("title", v.title)
        put("poster", v.poster)
        put("episode", v.episode)
        put("currentTime", v.currentTime)
        put("duration", v.duration)
        put("progressPct", v.progressPct)
        put("server", v.server)
        put("audio", v.audio)
        put("updatedAt", v.updatedAt)
    }

    private fun sourceToJson(s: DonghuaSource) = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("url", s.url)
        put("hostname", s.hostname)
        put("type", s.type)
        put("ping", s.ping)
        put("quality", s.quality)
        put("desc", s.desc)
        put("enabled", s.enabled)
        put("isCustom", s.isCustom)
        put("addedAt", s.addedAt)
    }

    private fun sourceFromJson(o: JSONObject) = DonghuaSource(
        id = o.optString("id"),
        name = o.optString("name"),
        url = o.optString("url"),
        hostname = if (o.isNull("hostname")) null else o.optString("hostname"),
        type = o.optString("type", "Smart Scraper"),
        ping = o.optString("ping", "15ms"),
        quality = o.optString("quality", "1080p"),
        desc = o.optString("desc", ""),
        enabled = o.optBoolean("enabled", true),
        isCustom = o.optBoolean("isCustom", false),
        addedAt = if (o.isNull("addedAt")) null else o.optLong("addedAt")
    )

    private fun settingsToJson(s: AppSettings, includeSecrets: Boolean = true) = JSONObject().apply {
        put("deviceMode", s.deviceMode)
        put("theme", s.theme)
        put("darkMode", s.darkMode)
        put("glassBlur", s.glassBlur)
        put("glassOpacity", s.glassOpacity)
        put("ambientOrbs", s.ambientOrbs)
        put("preferredSource", s.preferredSource)
        put("cloudAutoSync", s.cloudAutoSync)
        put("autoNext", s.autoNext)
        put("autoSkipIntro", s.autoSkipIntro)
        put("autoSkipOutro", s.autoSkipOutro)
        put("defaultOutroSec", s.defaultOutroSec)
        put("seekStep", s.seekStep)
        put("bilingualSub", s.bilingualSub)
        put("defaultAudio", s.defaultAudio)
        put("defaultQuality", s.defaultQuality)
        put("aspectRatio", s.aspectRatio)
        put("volume", s.volume.toDouble())
        put("playbackSpeed", s.playbackSpeed.toDouble())
        put("subtitleScale", s.subtitleScale.toDouble())
        put("subtitleBottomPct", s.subtitleBottomPct.toDouble())
        put("subtitleBgAlpha", s.subtitleBgAlpha)
        put("subtitleTextColor", s.subtitleTextColor)
        put("reducedMotion", s.reducedMotion)
        put("nightModeDrc", s.nightModeDrc)
        put("autoClearCacheOnExit", s.autoClearCacheOnExit)
        put("autoUpdateApp", s.autoUpdateApp)
        put("updateManifestUrl", s.updateManifestUrl)
        put("showHomeHero", s.showHomeHero)
        put("showHomeContinue", s.showHomeContinue)
        put("showHomeTrending", s.showHomeTrending)
        put("extensions", JSONObject().apply {
            put("adblock", s.extensions.adblock)
            put("aiUpscale", s.extensions.aiUpscale)
            put("bilingualSub", s.extensions.bilingualSub)
            put("aiDubEnabled", s.extensions.aiDubEnabled)
            put("aiDubVoice", s.extensions.aiDubVoice)
            put("aiDubBgVolume", s.extensions.aiDubBgVolume)
            put("aiDubWorkerUrl", s.extensions.aiDubWorkerUrl)
            if (includeSecrets) {
                put("aiDubWhisperApiKey", s.extensions.aiDubWhisperApiKey)
                put("aiDubLlmApiKey", s.extensions.aiDubLlmApiKey)
            }
            put("aiDubLlmModel", s.extensions.aiDubLlmModel)
        })
    }

    private fun movieToJson(m: DonghuaMovie) = JSONObject().apply {
        put("id", m.id)
        put("title", m.title)
        put("originalTitle", m.originalTitle)
        put("slug", m.slug)
        put("studio", m.studio)
        put("latestEp", m.latestEp)
        put("totalEp", m.totalEp)
        put("rating", m.rating)
        put("views", m.views)
        put("viewsNum", m.viewsNum)
        put("quality", m.quality)
        put("audioModes", JSONArray(m.audioModes))
        put("sources", JSONArray(m.sources))
        put("genres", JSONArray(m.genres))
        put("scheduleDay", m.scheduleDay)
        put("scheduleTime", m.scheduleTime)
        put("poster", m.poster)
        put("thumb", m.thumb)
        put("streamIndex", m.streamIndex)
        put("description", m.description)
        put("customWebUrl", m.customWebUrl)
        put("statusLabel", m.statusLabel)
        put("yanPostId", m.yanPostId)
        put("yanUrl", m.yanUrl)
        if (!m.wpSources.isNullOrEmpty()) {
            val wpArr = JSONArray()
            m.wpSources.forEach { wp ->
                wpArr.put(
                    JSONObject().apply {
                        put("sourceName", wp.sourceName)
                        put("baseUrl", wp.baseUrl)
                        put("postId", wp.postId)
                        put("url", wp.url)
                    }
                )
            }
            put("wpSources", wpArr)
        }
    }

    private fun movieFromJson(o: JSONObject): DonghuaMovie {
        fun jsonStrings(key: String): List<String> {
            val arr = o.optJSONArray(key) ?: return emptyList()
            return List(arr.length()) { i -> arr.optString(i) }
        }
        val wpArr = o.optJSONArray("wpSources")
        val wpSources = if (wpArr != null && wpArr.length() > 0) {
            (0 until wpArr.length()).mapNotNull { i ->
                val obj = wpArr.optJSONObject(i) ?: return@mapNotNull null
                val url = obj.optString("url")
                val baseUrl = obj.optString("baseUrl")
                if (url.isBlank() && baseUrl.isBlank()) null
                else WpSourceRef(
                    sourceName = obj.optString("sourceName", ""),
                    baseUrl = baseUrl,
                    postId = obj.optInt("postId", 0),
                    url = url
                )
            }.takeIf { it.isNotEmpty() }
        } else null
        return DonghuaMovie(
            id = o.optString("id"),
            title = o.optString("title"),
            originalTitle = o.optString("originalTitle"),
            slug = if (o.isNull("slug")) null else o.optString("slug"),
            studio = o.optString("studio", "Custom Web"),
            latestEp = o.optInt("latestEp", 1),
            totalEp = o.optInt("totalEp", 24),
            rating = o.optDouble("rating", 9.6),
            views = o.optString("views", "1.0M"),
            viewsNum = o.optDouble("viewsNum", 1.0),
            quality = o.optString("quality", "1080p"),
            audioModes = jsonStrings("audioModes").ifEmpty { listOf("Vietsub", "Thuyết Minh") },
            sources = jsonStrings("sources"),
            genres = jsonStrings("genres").ifEmpty { listOf("Tu Tiên") },
            scheduleDay = o.optString("scheduleDay", "Chủ Nhật"),
            scheduleTime = o.optString("scheduleTime", "10:00"),
            poster = o.optString("poster", ""),
            thumb = if (o.isNull("thumb")) null else o.optString("thumb"),
            streamIndex = o.optInt("streamIndex", 0),
            description = if (o.isNull("description")) null else o.optString("description"),
            customWebUrl = if (o.isNull("customWebUrl")) null else o.optString("customWebUrl"),
            statusLabel = if (o.isNull("statusLabel")) null else o.optString("statusLabel"),
            yanPostId = if (o.isNull("yanPostId")) null else o.optInt("yanPostId"),
            yanUrl = if (o.isNull("yanUrl")) null else o.optString("yanUrl"),
            wpSources = wpSources
        )
    }
}
