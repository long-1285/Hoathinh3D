package com.hoathinh3d.donghua

import android.content.SharedPreferences
import com.hoathinh3d.donghua.core.AppUpdateChecker
import com.hoathinh3d.donghua.core.LanSyncManager
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.core.RemoteSourceConfig
import com.hoathinh3d.donghua.data.model.AppSettings
import com.hoathinh3d.donghua.data.model.WatchProgress
import com.hoathinh3d.donghua.data.source.YanHh3dEeSourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dNowSourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PrefsStoreTest {

    private class InMemorySharedPrefs : SharedPreferences {
        private val map = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }
    }

    @Before
    fun setUp() {
        PrefsStore.initForTest(InMemorySharedPrefs())
    }

    @Test
    fun defaultSourcesAndSettings_matchWebDefaults() {
        val sources = PrefsStore.getSources()
        assertEquals(5, sources.size)
        assertEquals("YanHH3DNow", sources[0].id)
        assertEquals("YanHH3D", sources[1].id)
        assertEquals("Phim500", sources[2].id)
        assertEquals("NguonC", sources[3].id)
        assertEquals("KKPhim", sources[4].id)
        assertFalse(sources.any { it.id == "VSMov" })

        val settings = PrefsStore.getSettings()
        assertEquals("YanHH3DNow", settings.preferredSource)
        assertEquals("Thuyết Minh", settings.defaultAudio)
        assertEquals("Nguồn tốt nhất", settings.defaultQuality)
        assertEquals("pearl", settings.theme)
        assertEquals("light", settings.darkMode)
        assertEquals(52, settings.glassOpacity)
        assertEquals(32, settings.glassBlur)
        assertTrue(settings.ambientOrbs)
        assertEquals(10, settings.seekStep)
        assertEquals(listOf("pearl", "dark"), com.hoathinh3d.donghua.data.model.ThemePreset.entries.map { it.wireValue })
        assertEquals("pearl", com.hoathinh3d.donghua.data.model.ThemePreset.fromWire("sakura").wireValue)
        assertEquals("pearl", com.hoathinh3d.donghua.data.model.ThemePreset.fromWire("aqua").wireValue)
        assertEquals(listOf("light", "dark"), com.hoathinh3d.donghua.data.model.DarkModePreference.entries.map { it.wireValue })
        assertEquals("light", com.hoathinh3d.donghua.data.model.DarkModePreference.fromWire("system").wireValue)

        val pearlLight = com.hoathinh3d.donghua.core.ThemeManager.palette("pearl", 32, 52, "light")
        assertFalse(pearlLight.isDark)
        assertEquals(android.graphics.Color.parseColor("#F6F8FC"), pearlLight.bgPrimary)

        val sunsetDark = com.hoathinh3d.donghua.core.ThemeManager.palette("dark", 32, 52, "dark")
        assertTrue(sunsetDark.isDark)
        assertEquals(android.graphics.Color.parseColor("#040507"), sunsetDark.bgPrimary)
        assertEquals(android.graphics.Color.parseColor("#E2AE58"), sunsetDark.accentFrom)
    }

    @Test
    fun exportAndImportBackup_roundTripsHistoryFavoritesAndSettings() {
        PrefsStore.saveProgress(
            WatchProgress(
                donghuaId = "dptk",
                title = "Đấu Phá Thương Khung",
                poster = "https://img.test/dptk.jpg",
                episode = 12,
                currentTime = 320.5,
                duration = 1200.0,
                progressPct = 27,
                server = "NguonC • Lồng Tiếng",
                audio = "Thuyết Minh",
                updatedAt = 1700000000000L
            )
        )
        assertTrue(PrefsStore.toggleFavorite("dptk"))
        PrefsStore.saveSettings(
            AppSettings(
                theme = "dark",
                darkMode = "dark",
                glassOpacity = 75,
                seekStep = 15,
                subtitleBottomPct = 0.14f,
                subtitleBgAlpha = 0,
                subtitleTextColor = android.graphics.Color.YELLOW
            )
        )

        val exported = PrefsStore.exportFullBackup()
        assertTrue(exported.contains("3.5.0-universal"))

        // Reset store and re-import
        PrefsStore.initForTest(InMemorySharedPrefs())
        assertTrue(PrefsStore.getHistory().isEmpty())
        assertFalse(PrefsStore.getFavorites().contains("dptk"))

        assertTrue(PrefsStore.importFullBackup(exported))
        assertEquals(12, PrefsStore.getHistory()["dptk"]?.episode)
        assertTrue(PrefsStore.getFavorites().contains("dptk"))
        assertEquals("dark", PrefsStore.getSettings().theme)
        assertEquals("dark", PrefsStore.getSettings().darkMode)
        assertEquals(75, PrefsStore.getSettings().glassOpacity)
        assertEquals(15, PrefsStore.getSettings().seekStep)
        assertEquals(0.14f, PrefsStore.getSettings().subtitleBottomPct, 0.001f)
        assertEquals(0, PrefsStore.getSettings().subtitleBgAlpha)
        assertEquals(android.graphics.Color.YELLOW, PrefsStore.getSettings().subtitleTextColor)
    }

    @Test
    fun cloudSnapshotStats_and_resetSettingsToDefaults_workCorrectly() {
        PrefsStore.toggleFavorite("dptk")
        PrefsStore.saveSettings(AppSettings(theme = "dark", darkMode = "system", glassOpacity = 80, seekStep = 30, glassBlur = 36))
        PrefsStore.saveCloudSnapshot()

        val stats = PrefsStore.getCloudSnapshotStats()
        assertTrue(stats != null)
        assertEquals(1, stats?.favoritesCount)
        assertEquals(0, stats?.historyCount)
        assertEquals(0, stats?.customSourcesCount)

        val reset = PrefsStore.resetSettingsToDefaults()
        assertEquals("pearl", reset.theme)
        assertEquals("light", reset.darkMode)
        assertEquals(52, reset.glassOpacity)
        assertEquals(32, reset.glassBlur)
        assertTrue(reset.ambientOrbs)
        assertEquals(10, reset.seekStep)
        // Favorites preserved after settings reset
        assertTrue(PrefsStore.getFavorites().contains("dptk"))
    }

    @Test
    fun watchedEpisodes_skipIntroSec_and_compactSyncCode_roundTripProperly() {
        PrefsStore.markEpisodeWatched("tiennghich", 1)
        PrefsStore.markEpisodeWatched("tiennghich", 2)
        PrefsStore.markEpisodeWatched("tiennghich", 1) // duplicate ignored
        PrefsStore.setMovieSkipIntroSec("tiennghich", 105)
        PrefsStore.toggleFavorite(
            "tiennghich",
            com.hoathinh3d.donghua.data.model.DonghuaMovie(
                id = "tiennghich",
                title = "Tiên Nghịch",
                originalTitle = "Renegade Immortal",
                slug = "tien-nghich",
                studio = "YanHH3D Now",
                latestEp = 80,
                totalEp = 120,
                rating = 9.8,
                views = "5M",
                viewsNum = 5.0,
                quality = "4K",
                audioModes = listOf("Thuyết Minh"),
                sources = listOf("YanHH3DNow"),
                genres = listOf("Tu Tiên"),
                scheduleDay = "Chủ Nhật",
                scheduleTime = "10:00",
                poster = "https://img.test/tn.jpg",
                description = "A".repeat(2500),
                customWebUrl = "https://legacy-web.test/tien-nghich"
            )
        )

        assertEquals(setOf(1, 2), PrefsStore.getWatchedEpisodes("tiennghich"))
        assertEquals(105, PrefsStore.getMovieSkipIntroSec("tiennghich"))
        assertEquals(85, PrefsStore.getMovieSkipIntroSec("other_movie"))

        val syncCode = PrefsStore.exportCompactSyncCode()
        assertTrue(syncCode.startsWith("HH3D1:"))
        assertTrue(syncCode.length < 1500)

        PrefsStore.initForTest(InMemorySharedPrefs())
        assertTrue(PrefsStore.getWatchedEpisodes("tiennghich").isEmpty())

        assertTrue(PrefsStore.importCompactSyncCode(syncCode))
        assertEquals(setOf(1, 2), PrefsStore.getWatchedEpisodes("tiennghich"))
        assertEquals(105, PrefsStore.getMovieSkipIntroSec("tiennghich"))
        assertTrue(PrefsStore.getFavorites().contains("tiennghich"))
        assertEquals("Tiên Nghịch", PrefsStore.getFavoriteMoviesMap()["tiennghich"]?.title)

        // Nhập mã được dán kèm nội dung Email/tin nhắn, xuống dòng và ký tự zero-width
        val emailWrapped = "Tài khoản: test@gmail.com\n" +
            "Dán mã sau vào HoatHinh3D -> Cài đặt -> 5. Cập nhật & Sao lưu -> Nhập Mã Đồng Bộ:\n\n" +
            "\u200B" + syncCode.chunked(36).joinToString("\n") +
            "\n\nGhi chú: Tự động tạo bởi HoatHinh3D."
        PrefsStore.initForTest(InMemorySharedPrefs())
        assertTrue(PrefsStore.importCompactSyncCode(emailWrapped))
        assertEquals(setOf(1, 2), PrefsStore.getWatchedEpisodes("tiennghich"))
        assertEquals(105, PrefsStore.getMovieSkipIntroSec("tiennghich"))
        assertTrue(PrefsStore.getFavorites().contains("tiennghich"))

        assertEquals(
            "http://192.168.1.25:8765/sync?pin=4821",
            LanSyncManager.normalizeLanSyncUrl("192.168.1.25", "4821")
        )
        assertEquals(
            "http://192.168.1.25:8766/sync?pin=9999",
            LanSyncManager.normalizeLanSyncUrl("http://192.168.1.25:8766/sync?pin=9999", "")
        )
    }

    @Test
    fun reducedMotionAndNightDrc_persistAndReset_and_lanDiscoveryPacketParses() {
        val updated = PrefsStore.saveSettings(AppSettings(reducedMotion = true, nightModeDrc = true))
        assertTrue(updated.reducedMotion)
        assertTrue(updated.nightModeDrc)

        val reloaded = PrefsStore.getSettings()
        assertTrue(reloaded.reducedMotion)
        assertTrue(reloaded.nightModeDrc)

        val reset = PrefsStore.resetSettingsToDefaults()
        assertFalse(reset.reducedMotion)
        assertFalse(reset.nightModeDrc)

        val validPeer = LanSyncManager.parseDiscoveryPacket(
            """{"app":"HH3D","device":"Pixel 8","ip":"192.168.1.50","port":8765}"""
        )
        assertEquals("Pixel 8", validPeer?.deviceName)
        assertEquals("192.168.1.50", validPeer?.ip)
        assertEquals(8765, validPeer?.port)

        assertEquals(null, LanSyncManager.parseDiscoveryPacket("""{"app":"OTHER","ip":"1.2.3.4","port":8765}"""))
        assertEquals(null, LanSyncManager.parseDiscoveryPacket("""{"app":"HH3D","ip":"","port":8765}"""))
        assertEquals(null, LanSyncManager.parseDiscoveryPacket("not-json"))
    }

    @Test
    fun removeHistoryItem_deletesSingleEntryOnly_and_quarterSpeedPersists() {
        PrefsStore.saveProgress(
            WatchProgress("a", "Phim A", "", 1, 10.0, 100.0, 10, "Srv", "Thuyết Minh", 100L)
        )
        PrefsStore.saveProgress(
            WatchProgress("b", "Phim B", "", 2, 20.0, 100.0, 20, "Srv", "Vietsub", 200L)
        )
        PrefsStore.removeHistoryItem("a")
        val hist = PrefsStore.getHistory()
        assertFalse(hist.containsKey("a"))
        assertTrue(hist.containsKey("b"))

        PrefsStore.saveProgress(
            WatchProgress("c1", "Tiên Nghịch", "", 10, 40.0, 200.0, 20, "Srv1", "Thuyết Minh", 300L)
        )
        PrefsStore.saveProgress(
            WatchProgress("c2", "Tiên Nghịch", "", 5, 10.0, 200.0, 5, "Srv2", "Vietsub", 250L)
        )
        PrefsStore.removeHistoryItems(listOf("c1", "c2"))
        val afterBatch = PrefsStore.getHistory()
        assertFalse(afterBatch.containsKey("c1"))
        assertFalse(afterBatch.containsKey("c2"))
        assertTrue(afterBatch.containsKey("b"))

        val saved = PrefsStore.saveSettings(AppSettings(playbackSpeed = 0.25f))
        assertEquals(0.25f, saved.playbackSpeed, 0.001f)
        assertEquals(0.25f, PrefsStore.getSettings().playbackSpeed, 0.001f)
    }

    @Test
    fun autoClearCacheAndAutoUpdate_persistAndReset_andSubtabsRenumbered() {
        assertTrue(PrefsStore.getSettings().autoClearCacheOnExit)
        val saved = PrefsStore.saveSettings(
            AppSettings(
                autoClearCacheOnExit = false,
                autoUpdateApp = false,
                updateManifestUrl = "https://example.com/hh3d/version.json",
                showHomeHero = false,
                showHomeContinue = false,
                showHomeTrending = true
            )
        )
        assertFalse(saved.autoClearCacheOnExit)
        assertFalse(saved.autoUpdateApp)
        assertEquals("https://example.com/hh3d/version.json", saved.updateManifestUrl)
        assertFalse(saved.showHomeHero)
        assertFalse(saved.showHomeContinue)
        assertTrue(saved.showHomeTrending)

        val reloaded = PrefsStore.getSettings()
        assertFalse(reloaded.autoClearCacheOnExit)
        assertFalse(reloaded.autoUpdateApp)
        assertEquals("https://example.com/hh3d/version.json", reloaded.updateManifestUrl)
        assertFalse(reloaded.showHomeHero)
        assertFalse(reloaded.showHomeContinue)
        assertTrue(reloaded.showHomeTrending)

        val reset = PrefsStore.resetSettingsToDefaults()
        assertTrue(reset.autoClearCacheOnExit)
        assertTrue(reset.autoUpdateApp)
        assertEquals(com.hoathinh3d.donghua.core.AppUpdateChecker.DEFAULT_MANIFEST_URL, reset.updateManifestUrl)
        assertTrue(reset.showHomeHero)

        val blankMigrated = PrefsStore.saveSettings(AppSettings(updateManifestUrl = ""))
        assertEquals("", blankMigrated.updateManifestUrl)
        assertEquals(
            com.hoathinh3d.donghua.core.AppUpdateChecker.DEFAULT_MANIFEST_URL,
            PrefsStore.getSettings().updateManifestUrl
        )
        assertTrue(reset.showHomeContinue)
        assertTrue(reset.showHomeTrending)

        val tabs = com.hoathinh3d.donghua.data.model.SettingsSubtab.values()
        assertEquals(5, tabs.size)
        assertEquals("1. Trình phát tích hợp", tabs[0].label)
        assertEquals("2. Nguồn phim", tabs[1].label)
        assertEquals("3. Giao diện", tabs[2].label)
        assertEquals("4. Tiện ích mở rộng", tabs[3].label)
        assertEquals("5. Cập nhật & Sao lưu", tabs[4].label)
    }

    @Test
    fun searchHistory_addRemoveClear_andCapsAt10() {
        assertTrue(PrefsStore.getSearchHistory().isEmpty())

        // Add 1st item
        val list1 = PrefsStore.addSearchHistory("Đấu Phá Thương Khung")
        assertEquals(1, list1.size)
        assertEquals("Đấu Phá Thương Khung", list1[0])

        // Add 2nd item
        val list2 = PrefsStore.addSearchHistory("Tiên Nghịch")
        assertEquals(2, list2.size)
        assertEquals("Tiên Nghịch", list2[0])
        assertEquals("Đấu Phá Thương Khung", list2[1])

        // Add duplicate (case-insensitive) -> moves to top
        val list3 = PrefsStore.addSearchHistory("đấu phá thương khung")
        assertEquals(2, list3.size)
        assertEquals("đấu phá thương khung", list3[0])
        assertEquals("Tiên Nghịch", list3[1])

        // Fill past 10 items
        for (i in 1..12) {
            PrefsStore.addSearchHistory("Từ khóa $i")
        }
        val capped = PrefsStore.getSearchHistory()
        assertEquals(10, capped.size)
        assertEquals("Từ khóa 12", capped.first())

        // Remove single item
        val removed = PrefsStore.removeSearchHistoryItem("Từ khóa 12")
        assertEquals(9, removed.size)
        assertFalse(removed.contains("Từ khóa 12"))

        // Clear all
        PrefsStore.clearSearchHistory()
        assertTrue(PrefsStore.getSearchHistory().isEmpty())
    }

    @Test
    fun favoritesSnapshot_preservesAll10MoviesAcrossPagesAndBackup() {
        for (i in 1..10) {
            val movie = com.hoathinh3d.donghua.data.model.DonghuaMovie(
                id = "fav_movie_$i",
                title = "Phim Yêu Thích $i",
                originalTitle = "Orig $i",
                slug = "fav-movie-$i",
                studio = "YanHH3D Now",
                latestEp = 10 + i,
                totalEp = 50,
                rating = 9.7,
                views = "1M",
                viewsNum = 1.0,
                quality = "1080p",
                audioModes = listOf("Thuyết Minh"),
                sources = listOf("YanHH3DNow"),
                genres = listOf("Tu Tiên"),
                scheduleDay = "Thứ 2",
                scheduleTime = "10:00",
                poster = "https://img.test/m$i.jpg"
            )
            assertTrue(PrefsStore.toggleFavorite(movie.id, movie))
        }

        val favIds = PrefsStore.getFavorites()
        val favMap = PrefsStore.getFavoriteMoviesMap()
        assertEquals(10, favIds.size)
        assertEquals(10, favMap.size)
        assertEquals("Phim Yêu Thích 10", favMap["fav_movie_10"]?.title)

        val backupJson = PrefsStore.exportFullBackup()
        PrefsStore.initForTest(InMemorySharedPrefs())
        assertTrue(PrefsStore.getFavorites().isEmpty())
        assertTrue(PrefsStore.getFavoriteMoviesMap().isEmpty())

        assertTrue(PrefsStore.importFullBackup(backupJson))
        assertEquals(10, PrefsStore.getFavorites().size)
        assertEquals(10, PrefsStore.getFavoriteMoviesMap().size)
        assertEquals("https://img.test/m1.jpg", PrefsStore.getFavoriteMoviesMap()["fav_movie_1"]?.poster)

        // Removing 1 favorite removes both ID and snapshot cleanly
        assertFalse(PrefsStore.toggleFavorite("fav_movie_5"))
        assertEquals(9, PrefsStore.getFavorites().size)
        assertEquals(9, PrefsStore.getFavoriteMoviesMap().size)

        // Batch mark watched & clear
        PrefsStore.markEpisodesWatched("tiennghich", listOf(1, 2, 3, 4))
        assertEquals(setOf(1, 2, 3, 4), PrefsStore.getWatchedEpisodes("tiennghich"))
        PrefsStore.clearWatchedEpisodes("tiennghich")
        assertTrue(PrefsStore.getWatchedEpisodes("tiennghich").isEmpty())

        // Verify v59 migration enforces Nguồn tốt nhất + Thuyết Minh once on legacy prefs, then preserves user changes
        val legacyPrefs = InMemorySharedPrefs()
        legacyPrefs.edit().putString(
            PrefsStore.Keys.SETTINGS,
            """{"defaultQuality":"4K 60FPS","defaultAudio":"Vietsub"}"""
        ).apply()
        PrefsStore.initForTest(legacyPrefs)
        val migrated = PrefsStore.getSettings()
        assertEquals("Nguồn tốt nhất", migrated.defaultQuality)
        assertEquals("Thuyết Minh", migrated.defaultAudio)

        val userChanged = PrefsStore.saveSettings(migrated.copy(defaultAudio = "Vietsub", defaultQuality = "Auto"))
        assertEquals("Vietsub", userChanged.defaultAudio)
        assertEquals("Auto", PrefsStore.getSettings().defaultQuality)

        // Verify v86 migration strips legacy custom web sources and cleans missing built-ins without VSMov
        val v58Prefs = InMemorySharedPrefs()
        v58Prefs.edit()
            .putString(PrefsStore.Keys.SOURCES_V5_YAN_NOW_NO_NGUONC, "1")
            .putString(PrefsStore.Keys.SOURCES_V57_WITH_VSMOV, "1")
            .putString(
                PrefsStore.Keys.SOURCES,
                """[{"id":"YanHH3DNow","name":"YanHH3D Now","url":"https://yanhh3d.now","type":"Laravel","ping":"11ms","quality":"4K","desc":"","enabled":true,"isCustom":false},{"id":"custom1","name":"CustomWeb","url":"https://custom.test","type":"Smart","ping":"20ms","quality":"HD","desc":"","enabled":true,"isCustom":true}]"""
            )
            .apply()
        PrefsStore.initForTest(v58Prefs)
        val upgradedSources = PrefsStore.getSources()
        assertTrue(upgradedSources.any { it.id == "YanHH3DNow" && it.url == "https://yanhh3d.you" })
        assertTrue(upgradedSources.any { it.id == "Phim500" && !it.isCustom })
        assertTrue(upgradedSources.any { it.id == "NguonC" && !it.isCustom })
        assertTrue(upgradedSources.any { it.id == "KKPhim" && !it.isCustom })
        assertFalse(upgradedSources.any { it.id == "custom1" || it.isCustom })
        assertFalse(upgradedSources.any { it.id == "VSMov" })

        // Verify v70 + v79 migration removes legacy VSMov built-in, resets preferredSource, and upgrades yanhh3d.now -> yanhh3d.you
        val v69Prefs = InMemorySharedPrefs()
        v69Prefs.edit()
            .putString(PrefsStore.Keys.SOURCES_V5_YAN_NOW_NO_NGUONC, "1")
            .putString(PrefsStore.Keys.SOURCES_V57_WITH_VSMOV, "1")
            .putString(PrefsStore.Keys.SOURCES_V59_WITH_500PHIM, "1")
            .putString(PrefsStore.Keys.SOURCES_V61_WITH_NGUONC_KKPHIM, "1")
            .putString(
                PrefsStore.Keys.SOURCES,
                """[{"id":"YanHH3DNow","name":"YanHH3D Now","url":"https://yanhh3d.now","type":"Laravel","ping":"11ms","quality":"4K","desc":"yanhh3d.now","enabled":false,"isCustom":false},{"id":"VSMov","name":"VSMov","url":"https://vsmov.com","type":"JSON","ping":"15ms","quality":"FHD","desc":"","enabled":true,"isCustom":false}]"""
            )
            .putString(PrefsStore.Keys.SETTINGS, """{"preferredSource":"VSMov"}""")
            .apply()
        PrefsStore.initForTest(v69Prefs)
        val v70Sources = PrefsStore.getSources()
        assertFalse(v70Sources.any { it.id == "VSMov" })
        val migratedYan = v70Sources.first { it.id == "YanHH3DNow" }
        assertEquals("https://yanhh3d.you", migratedYan.url)
        assertFalse(migratedYan.enabled)
        assertEquals("YanHH3DNow", PrefsStore.getSettings().preferredSource)

        // Verify v86 migration updates yanhh3d.now -> yanhh3d.you, strips custom Web sources, and resets preferredSource
        val v79Prefs = InMemorySharedPrefs()
        v79Prefs.edit()
            .putString(PrefsStore.Keys.SOURCES_V5_YAN_NOW_NO_NGUONC, "1")
            .putString(PrefsStore.Keys.SOURCES_V57_WITH_VSMOV, "1")
            .putString(PrefsStore.Keys.SOURCES_V59_WITH_500PHIM, "1")
            .putString(PrefsStore.Keys.SOURCES_V61_WITH_NGUONC_KKPHIM, "1")
            .putString(PrefsStore.Keys.SOURCES_V70_NO_VSMOV, "1")
            .putString(PrefsStore.Keys.SOURCES_V79_YAN_YOU, "1")
            .putString(
                PrefsStore.Keys.SOURCES,
                """[{"id":"YanHH3DNow","name":"YanHH3D Now","url":"https://yanhh3d.now","type":"Laravel","ping":"11ms","quality":"4K","desc":"","enabled":true,"isCustom":false},{"id":"Web_custom_999","name":"OldWeb","url":"https://oldweb.test","type":"Smart Scraper","ping":"30ms","quality":"4K","desc":"","enabled":true,"isCustom":true}]"""
            )
            .putString(PrefsStore.Keys.CUSTOM_MOVIES, """[{"id":"cm1","title":"Old Custom"}]""")
            .putString(PrefsStore.Keys.SETTINGS, """{"preferredSource":"Web_custom_999"}""")
            .apply()
        PrefsStore.initForTest(v79Prefs)
        val v86Sources = PrefsStore.getSources()
        assertEquals("https://yanhh3d.you", v86Sources.first { it.id == "YanHH3DNow" }.url)
        assertFalse(v86Sources.any { it.id == "Web_custom_999" || it.isCustom })
        assertEquals("YanHH3DNow", PrefsStore.getSettings().preferredSource)
        assertTrue(PrefsStore.getCustomMovies().isEmpty())
    }

    @Test
    fun inMemoryCache_servesConsistentReadsWithoutReparseAndResetsCleanly() {
        var readCount = 0
        val backing = InMemorySharedPrefs()
        val countingPrefs = object : SharedPreferences by backing {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == PrefsStore.Keys.HISTORY) readCount++
                return backing.getString(key, defValue)
            }
        }
        PrefsStore.initForTest(countingPrefs)
        PrefsStore.saveProgress(
            WatchProgress("m1", "Phim Cache", "", 3, 45.0, 900.0, 5, "Srv", "Thuyết Minh", 500L)
        )
        val afterWrite = readCount
        repeat(20) {
            assertEquals(3, PrefsStore.getHistory()["m1"]?.episode)
        }
        // 20 lần đọc liên tiếp sau khi ghi phải lấy từ RAM cache, không đọc lại SharedPreferences
        assertEquals(afterWrite, readCount)

        // Reset sang store mới phải xóa sạch cache cũ
        PrefsStore.initForTest(InMemorySharedPrefs())
        assertTrue(PrefsStore.getHistory().isEmpty())
    }

    @Test
    fun debouncedRamCache_persistsToSharedPreferencesOnFlush() {
        val backing = InMemorySharedPrefs()
        PrefsStore.initForTest(backing)

        PrefsStore.saveProgress(
            WatchProgress("ram1", "RAM Movie", "", 5, 120.0, 600.0, 20, "Srv", "Thuyết Minh", 123L)
        )
        PrefsStore.markEpisodeWatched("ram1", 5)
        PrefsStore.toggleFavorite("ram1")

        // Flush forces immediate write of debounced RAM maps to SharedPreferences
        PrefsStore.flushPendingWrites()

        assertTrue(backing.getString(PrefsStore.Keys.HISTORY, null)?.contains("ram1") == true)
        assertTrue(backing.getString(PrefsStore.Keys.WATCHED_EPISODES, null)?.contains("ram1") == true)
        assertTrue(backing.getString(PrefsStore.Keys.FAVORITES, null)?.contains("ram1") == true)
    }

    @Test
    fun skipOutroSec_persistsPerMovie_respectsGlobalAutoOutro_andRoundTripsBackup() {
        // Mặc định tắt khi chưa cấu hình riêng và autoSkipOutro = false
        assertEquals(0, PrefsStore.getMovieSkipOutroSec("tiennghich"))

        // Bật autoSkipOutro toàn cục với mốc 25s -> phim chưa chỉnh riêng tự dùng 25s
        PrefsStore.saveSettings(AppSettings(autoSkipOutro = true, defaultOutroSec = 25))
        assertEquals(25, PrefsStore.getMovieSkipOutroSec("tiennghich"))

        // Lưu mốc riêng 15s cho Tiên Nghịch và 0s (hết tập) cho Đấu Phá
        PrefsStore.setMovieSkipOutroSec("tiennghich", 15)
        PrefsStore.setMovieSkipOutroSec("dptk", 0)
        assertEquals(15, PrefsStore.getMovieSkipOutroSec("tiennghich"))
        assertEquals(0, PrefsStore.getMovieSkipOutroSec("dptk"))

        // Export & Import khôi phục đầy đủ mốc Skip Outro + global settings
        val backup = PrefsStore.exportFullBackup()
        PrefsStore.initForTest(InMemorySharedPrefs())
        assertTrue(PrefsStore.importFullBackup(backup))
        assertTrue(PrefsStore.getSettings().autoSkipOutro)
        assertEquals(25, PrefsStore.getSettings().defaultOutroSec)
        assertEquals(15, PrefsStore.getMovieSkipOutroSec("tiennghich"))
        assertEquals(0, PrefsStore.getMovieSkipOutroSec("dptk"))
    }

    @Test
    fun remoteSourceConfig_parsesManifest_updatesProvidersAndRewritesLegacyUrls() {
        try {
            val manifestJson = """
                {
                  "versionCode": 99,
                  "versionName": "4.0.0-v99",
                  "apkUrl": "https://github.com/long-1285/Hoathinh3D/releases/download/v99/HoatHinh3d.apk",
                  "sourceDomains": {
                    "YanHH3DNow": "https://yanhh3d.vip/",
                    "YanHH3D": "https://yanhh3d.cc",
                    "BadSource": "javascript:alert(1)"
                  },
                  "domainAliases": {
                    "yanhh3d.now": "https://yanhh3d.you",
                    "yanhh3d.org": "https://yanhh3d.vip"
                  }
                }
            """.trimIndent()

            val parsed = AppUpdateChecker.parseManifestJson(manifestJson)!!
            assertEquals("https://yanhh3d.vip", parsed.sourceDomains["YanHH3DNow"])
            assertEquals("https://yanhh3d.cc", parsed.sourceDomains["YanHH3D"])
            assertFalse(parsed.sourceDomains.containsKey("BadSource"))

            val changed = RemoteSourceConfig.applyRemoteConfig(
                domains = parsed.sourceDomains,
                aliases = parsed.domainAliases,
                persist = true
            )
            assertTrue(changed)
            assertEquals("https://yanhh3d.vip", YanHh3dNowScraper.YAN_NOW_BASE)
            assertEquals("https://yanhh3d.vip", YanHh3dNowSourceProvider.baseUrl)
            assertEquals("https://yanhh3d.cc", YanHh3dScraper.YAN_BASE)
            assertEquals("https://yanhh3d.cc", YanHh3dEeSourceProvider.baseUrl)

            // Nguồn đã lưu trong PrefsStore tự cập nhật sang domain mới
            val storedNow = PrefsStore.getSources().first { it.id == "YanHH3DNow" }
            assertEquals("https://yanhh3d.vip", storedNow.url)

            // Tự chuyển tiếp URL cũ (.now -> .you -> .vip) cho lịch sử / poster
            assertEquals(
                "https://yanhh3d.vip/storage/movies/tien-nghich.png",
                RemoteSourceConfig.rewriteUrl("https://yanhh3d.now/storage/movies/tien-nghich.png")
            )
            assertTrue(RemoteSourceConfig.isYanNowUrl("https://yanhh3d.org/phim-a"))
            assertTrue(RemoteSourceConfig.isYanEeUrl("https://yanhh3d.cc/post-1"))

            // Khởi động lại (tạo PrefsStore mới trên cùng backing prefs) phải nạp lại từ PrefsStore
            RemoteSourceConfig.applySavedConfig()
            assertEquals("https://yanhh3d.vip", YanHh3dNowScraper.YAN_NOW_BASE)
        } finally {
            RemoteSourceConfig.resetForTest()
        }
    }

    @Test
    fun extensionSettings_aiDubFields_roundTripAndRedactKeysInCompactSyncCode() {
        val backing = InMemorySharedPrefs()
        PrefsStore.initForTest(backing)
        PrefsStore.saveSettings(
            AppSettings(
                extensions = com.hoathinh3d.donghua.data.model.ExtensionSettings(
                    adblock = true,
                    aiUpscale = false,
                    bilingualSub = true,
                    aiDubEnabled = true,
                    aiDubVoice = "male",
                    aiDubBgVolume = 15,
                    aiDubWorkerUrl = "http://192.168.1.88:8088",
                    aiDubWhisperApiKey = "gsk_secret_whisper_123456",
                    aiDubLlmApiKey = "AIzaSecretGemini7890",
                    aiDubLlmModel = "gemini-2.0-flash"
                )
            )
        )

        val loaded = PrefsStore.getSettings()
        assertTrue(loaded.extensions.aiDubEnabled)
        assertEquals("male", loaded.extensions.aiDubVoice)
        assertEquals(15, loaded.extensions.aiDubBgVolume)
        assertEquals("http://192.168.1.88:8088", loaded.extensions.aiDubWorkerUrl)
        assertEquals("gsk_secret_whisper_123456", loaded.extensions.aiDubWhisperApiKey)
        assertEquals("AIzaSecretGemini7890", loaded.extensions.aiDubLlmApiKey)

        val syncCode = PrefsStore.exportCompactSyncCode()
        PrefsStore.initForTest(InMemorySharedPrefs())
        assertTrue(PrefsStore.importCompactSyncCode(syncCode))
        val restored = PrefsStore.getSettings()
        assertTrue(restored.extensions.aiDubEnabled)
        assertEquals("male", restored.extensions.aiDubVoice)
        assertEquals(15, restored.extensions.aiDubBgVolume)
        assertEquals("http://192.168.1.88:8088", restored.extensions.aiDubWorkerUrl)
        assertEquals("", restored.extensions.aiDubWhisperApiKey)
        assertEquals("", restored.extensions.aiDubLlmApiKey)
    }
}
