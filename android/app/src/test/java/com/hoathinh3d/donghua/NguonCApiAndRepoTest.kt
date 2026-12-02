package com.hoathinh3d.donghua

import com.hoathinh3d.donghua.data.model.CatalogAudioFilter
import com.hoathinh3d.donghua.data.model.CatalogPageResult
import com.hoathinh3d.donghua.data.model.CatalogSortMode
import com.hoathinh3d.donghua.data.model.CatalogStatusFilter
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.offline.HlsOfflineManager
import com.hoathinh3d.donghua.data.source.CatalogQueryEngine
import com.hoathinh3d.donghua.data.source.KKPhimSourceProvider
import com.hoathinh3d.donghua.data.source.MovieRepository
import com.hoathinh3d.donghua.data.source.NguonCApiClient
import com.hoathinh3d.donghua.data.source.HtmlStreamExtractor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NguonCApiAndRepoTest {

    @Test
    fun parseFirstInt_handlesSlashesWithoutConcatenatingDigits() {
        assertEquals(12, NguonCApiClient.parseFirstInt("12/12", 1))
        assertEquals(135, NguonCApiClient.parseFirstInt("Hoàn tất (135/156)", 1))
    }

    @Test
    fun mapNguonCItems_extractsFieldsProperly() {
        val arr = JSONArray().put(
            JSONObject().apply {
                put("id", "nc_1")
                put("slug", "tien-nghich")
                put("name", "Tiên Nghịch")
                put("original_name", "Xian Ni")
                put("language", "Thuyết Minh")
                put("current_episode", "Tập 50")
                put("total_episodes", "120")
                put("poster_url", "https://img.test/poster.jpg")
            }
        )
        val movies = NguonCApiClient.mapNguonCItems(arr, "NguonC")
        assertEquals(1, movies.size)
        assertEquals(50, movies[0].latestEp)
        assertEquals(120, movies[0].totalEp)
        assertTrue(movies[0].audioModes.first() == "Thuyết Minh")
    }

    @Test
    fun selectPreferredServerIdx_prioritizesThuyetMinhThenHls() {
        val groups = listOf(
            ServerGroup("YanHH3D • Thuyết minh 1080 V1", listOf(EpisodeItem("Tập 1", "tap-1", linkEmbed = "https://e.test/1"))),
            ServerGroup("Trình phát Tích hợp • Vietsub", listOf(EpisodeItem("Tập 1", "tap-1", linkM3u8 = "https://hls.test/2.m3u8"))),
            ServerGroup("NguonC • Lồng Tiếng", listOf(EpisodeItem("Tập 1", "tap-1", linkM3u8 = "https://hls.test/1.m3u8")))
        )
        // Within Thuyết Minh / Lồng Tiếng group, HLS dubbed beats Embed dubbed; Vietsub preference selects Vietsub HLS
        assertEquals(2, MovieRepository.selectPreferredServerIdx(groups, "Thuyết Minh"))
        assertEquals(1, MovieRepository.selectPreferredServerIdx(groups, "Vietsub"))

        val onlySubHls = listOf(
            ServerGroup("YanHH3D • Thuyết minh 1080 V1", listOf(EpisodeItem("Tập 1", "tap-1", linkEmbed = "https://e.test/1"))),
            ServerGroup("Trình phát Tích hợp • Vietsub", listOf(EpisodeItem("Tập 1", "tap-1", linkM3u8 = "https://hls.test/2.m3u8")))
        )
        // Requirement #3: Thuyết Minh default always chooses Thuyết Minh server when available
        assertEquals(0, MovieRepository.selectPreferredServerIdx(onlySubHls, "Thuyết Minh"))

        val groupedNowVsPhimApi = listOf(
            ServerGroup("Trình phát Tích hợp • Thuyết Minh", (1..107).map { EpisodeItem("Tập $it", "tap-$it", linkM3u8 = "https://hls.test/$it.m3u8") }),
            ServerGroup("YanHH3D Now • Thuyết Minh (4K)", (1..80).map { EpisodeItem("Tập $it", "tap-$it", wpServerSv = "hls") })
        )
        // Ưu tiên nguồn gốc YanHH3D Now (4K/nhiều gương CDN độc lập) trước bản tách lẻ PhimAPI
        assertEquals(1, MovieRepository.selectPreferredServerIdx(groupedNowVsPhimApi, "Thuyết Minh"))
    }

    @Test
    fun visibleServerIndices_onlyReturnsDirectHlsServers() {
        val mixed = listOf(
            ServerGroup("YanHH3D Now • Thuyết Minh (4K)", listOf(EpisodeItem("Tập 1", "tap-1", wpServerSv = "hls"))),
            ServerGroup("YanHH3D Now • Thuyết Minh (DLM)", listOf(EpisodeItem("Tập 1", "tap-1", wpServerSv = "embed", linkEmbed = "https://e.test/dlm"))),
            ServerGroup("YanHH3D • VIETSUB 1080 V1", listOf(EpisodeItem("Tập 1", "tap-1", linkM3u8 = "https://cdn.test/1.m3u8"))),
            ServerGroup("YanHH3D • Thuyết minh 1080 V1", listOf(EpisodeItem("Tập 1", "tap-1", linkEmbed = "https://streamfree.vip/embed/1")))
        )
        assertEquals(listOf(0, 2), MovieRepository.visibleServerIndices(mixed))
        assertEquals(listOf(0, 2), MovieRepository.visibleServerIndices(mixed, includeIdx = 3))

        val embedOnly = listOf(
            ServerGroup("YanHH3D • VIETSUB 1080 V1", listOf(EpisodeItem("Tập 1", "tap-1", linkEmbed = "https://streamfree.vip/embed/1"))),
            ServerGroup("YanHH3D • Thuyết minh 1080 V1", listOf(EpisodeItem("Tập 1", "tap-1", linkEmbed = "https://streamfree.vip/embed/2")))
        )
        assertEquals(emptyList<Int>(), MovieRepository.visibleServerIndices(embedOnly))
    }

    @Test
    fun resolveServerIdxForEpisode_fallsBackWithinSameAudioGroupWhenEpisodeMissing() {
        val servers = listOf(
            ServerGroup(
                "YanHH3D Now • Thuyết Minh (4K)",
                (44..168).map { EpisodeItem("Tập $it", "tap-$it", wpServerSv = "hls") }
            ),
            ServerGroup(
                "500Phim • 500 (Thuyết Minh)",
                (1..107).map { EpisodeItem("Tập $it", "tap-$it", wpServerSv = "hls") }
            ),
            ServerGroup(
                "YanHH3D Now • Vietsub (4K)",
                (1..168).map { EpisodeItem("Tập $it", "tap-$it", wpServerSv = "hls") }
            )
        )
        // Tập 163 có ở YanHH3D Now • Thuyết Minh (index 0) -> giữ nguyên
        assertEquals(0, MovieRepository.resolveServerIdxForEpisode(servers, 0, 163))
        // Tập 1 không có ở YanHH3D Now • Thuyết Minh (44..168) -> tự động chọn 500Phim • 500 (Thuyết Minh) (index 1)
        assertEquals(1, MovieRepository.resolveServerIdxForEpisode(servers, 0, 1))
    }

    @Test
    fun htmlStreamExtractor_wrapsIframeAndExtractsDirectM3u8() {
        val html = HtmlStreamExtractor.buildIframeWrapperHtml("https://streamfree.vip/embed/abc?autoplay=1")
        assertTrue(html.contains("<iframe"))
        assertTrue(html.contains("referrerpolicy=\"unsafe-url\""))
        assertTrue(html.contains("https://streamfree.vip/embed/abc?autoplay=1"))

        val extracted = HtmlStreamExtractor.extractM3u8FromHtml(
            """<script>player.setup({file:"https:\/\/cdn.stream.test\/hls\/1080\/index.m3u8?t=99"});</script>"""
        )
        assertEquals("https://cdn.stream.test/hls/1080/index.m3u8?t=99", extracted)

        // streamfree.vip /hls/*.m3u8 trả về payload mã hóa #ENC-AESGCM, phải bỏ qua không gửi ExoPlayer
        assertTrue(HtmlStreamExtractor.isEncryptedEmbedHost("https://streamfree.vip/embed/vt/OQvjBYhF"))
        assertFalse(HtmlStreamExtractor.isM3u8StreamUrl("https://streamfree.vip/hls/0000-1111.m3u8?vid=abc"))
        assertTrue(HtmlStreamExtractor.isM3u8StreamUrl("https://cdn.stream.test/hls/1080/index.m3u8"))
    }

    @Test
    fun hlsOfflineManager_parsesMasterAndMediaPlaylists() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000
            1080p/index.m3u8
        """.trimIndent()
        val parsedMaster = HlsOfflineManager.parseM3u8Lines(master)
        assertTrue(parsedMaster.isMaster)
        assertEquals(listOf("720p/index.m3u8", "1080p/index.m3u8"), parsedMaster.variants)
        assertEquals(
            "https://cdn.example.com/hls/1080p/index.m3u8",
            HlsOfflineManager.resolvePlaylistUrl("https://cdn.example.com/hls/master.m3u8", "1080p/index.m3u8")
        )

        val media = """
            #EXTM3U
            #EXTINF:4.0,
            seg0.ts
            #EXTINF:4.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val parsedMedia = HlsOfflineManager.parseM3u8Lines(media)
        assertFalse(parsedMedia.isMaster)
        assertEquals(listOf("seg0.ts", "seg1.ts"), parsedMedia.segments)
    }

    private fun sampleMovie(
        id: String,
        title: String,
        latestEp: Int,
        totalEp: Int = latestEp,
        rating: Double = 9.5,
        viewsNum: Double = 10.0,
        audioModes: List<String> = listOf("Vietsub", "Thuyết Minh"),
        genres: List<String> = listOf("Tu Tiên")
    ) = DonghuaMovie(
        id = id,
        slug = id,
        title = title,
        originalTitle = title,
        studio = "Test",
        latestEp = latestEp,
        totalEp = totalEp,
        rating = rating,
        views = "${viewsNum}M",
        viewsNum = viewsNum,
        quality = "4K",
        audioModes = audioModes,
        sources = listOf("YanHH3D Now"),
        genres = genres,
        scheduleDay = "Chủ Nhật",
        scheduleTime = "09:00",
        poster = ""
    )

    @Test
    fun catalogQueryEngine_filtersAudioAndSortsAccurately() {
        val m1 = sampleMovie(
            id = "tien-nghich",
            title = "Tiên Nghịch",
            latestEp = 168,
            rating = 9.9,
            viewsNum = 90.0,
            audioModes = listOf("Thuyết Minh", "Vietsub")
        )
        val m2 = sampleMovie(
            id = "dau-pha",
            title = "Đấu Phá Thương Khung",
            latestEp = 135,
            rating = 9.8,
            viewsNum = 120.0,
            audioModes = listOf("Vietsub", "Thuyết Minh")
        )
        val m3 = sampleMovie(
            id = "an-the",
            title = "Ám Hà Truyện",
            latestEp = 200,
            rating = 9.4,
            viewsNum = 50.0,
            audioModes = listOf("Thuyết Minh")
        )

        val list = listOf(m1, m2, m3)

        // Filter Thuyết Minh chỉ chọn phim ưu tiên Thuyết Minh thật sự (không lấy phim Vietsub mặc định)
        val dubbed = CatalogQueryEngine.filterAndSort(
            allMovies = list,
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = "",
            audioFilter = CatalogAudioFilter.DUBBED,
            sortMode = CatalogSortMode.DEFAULT
        )
        assertEquals(listOf("tien-nghich", "an-the"), dubbed.map { it.id })

        // Sort nhiều tập nhất
        val byEp = CatalogQueryEngine.filterAndSort(
            allMovies = list,
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = "",
            audioFilter = CatalogAudioFilter.ALL,
            sortMode = CatalogSortMode.MOST_EPISODES
        )
        assertEquals(listOf("an-the", "tien-nghich", "dau-pha"), byEp.map { it.id })

        // Sort đánh giá cao
        val byRating = CatalogQueryEngine.filterAndSort(
            allMovies = list,
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = "",
            audioFilter = CatalogAudioFilter.ALL,
            sortMode = CatalogSortMode.TOP_RATED
        )
        assertEquals(listOf("tien-nghich", "dau-pha", "an-the"), byRating.map { it.id })

        // Sort Tên A -> Z chuẩn tiếng Việt không dấu
        val byTitle = CatalogQueryEngine.filterAndSort(
            allMovies = list,
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = "",
            audioFilter = CatalogAudioFilter.ALL,
            sortMode = CatalogSortMode.TITLE_AZ
        )
        assertEquals(listOf("an-the", "dau-pha", "tien-nghich"), byTitle.map { it.id })
    }

    @Test
    fun mergeCatalogPages_deduplicatesAndPreservesOrder() {
        val page1 = listOf(
            sampleMovie("a", "Phim A", latestEp = 10, genres = listOf("Tu Tiên")),
            sampleMovie("b", "Phim B", latestEp = 20)
        )
        val page2 = listOf(
            sampleMovie("b", "Phim B", latestEp = 24, genres = listOf("Huyền Huyễn")),
            sampleMovie("c", "Phim C", latestEp = 5)
        )
        val merged = MovieRepository.mergeCatalogPages(page1, page2)
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
        assertEquals(24, merged[1].latestEp)
        assertTrue(merged[1].genres.contains("Huyền Huyễn"))

        val pageResult = CatalogPageResult(page1, page = 1, totalPages = 5)
        assertTrue(pageResult.hasMore)
        assertFalse(CatalogPageResult(page1, page = 5, totalPages = 5).hasMore)
    }

    @Test
    fun catalogQueryEngine_filtersStatusAndSkipsProxyForFastCdns() {
        val ongoing = sampleMovie("on", "Đang Chiếu", latestEp = 40, totalEp = 100)
            .copy(statusLabel = "Đang chiếu")
        val done = sampleMovie("done", "Hoàn Thành", latestEp = 52, totalEp = 52)
            .copy(statusLabel = "Hoàn thành")
        val list = listOf(ongoing, done)

        val resOngoing = CatalogQueryEngine.filterAndSort(
            allMovies = list,
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = "",
            statusFilter = CatalogStatusFilter.ONGOING
        )
        assertEquals(listOf("on"), resOngoing.map { it.id })

        val resDone = CatalogQueryEngine.filterAndSort(
            allMovies = list,
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = "",
            statusFilter = CatalogStatusFilter.COMPLETED
        )
        assertEquals(listOf("done"), resDone.map { it.id })

        val unknownTotalOngoing = sampleMovie("unk", "Luyện Khí 202/...", latestEp = 202, totalEp = 0)
            .copy(statusLabel = null)
        assertTrue(CatalogQueryEngine.matchesStatusFilter(unknownTotalOngoing, CatalogStatusFilter.ONGOING))
        assertFalse(CatalogQueryEngine.matchesStatusFilter(unknownTotalOngoing, CatalogStatusFilter.COMPLETED))
        assertTrue(
            CatalogQueryEngine.matchesStatusFilter(
                sampleMovie("tr", "Trailer", latestEp = 29, totalEp = 29).copy(statusLabel = "Trailer - 29/11 Lên Sóng"),
                CatalogStatusFilter.ONGOING
            )
        )

        val defaultState = com.hoathinh3d.donghua.ui.MainState()
        assertEquals(CatalogStatusFilter.ALL, defaultState.catalogStatusFilter)
        assertEquals(CatalogSortMode.DEFAULT, defaultState.catalogSortMode)

        val singleByGenre = sampleMovie("sg1", "Tiên Nghịch: Chiến Thần", latestEp = 1, totalEp = 1)
            .copy(genres = listOf("Phim Lẻ", "Tiên Hiệp"))
        val singleByTitle = sampleMovie("sg2", "Đấu La Movie", latestEp = 2, totalEp = 2)
            .copy(genres = listOf("Hoạt Hình 3D"))
        assertTrue(CatalogQueryEngine.matchesStatusFilter(singleByGenre, CatalogStatusFilter.SINGLE))
        assertTrue(CatalogQueryEngine.matchesStatusFilter(singleByTitle, CatalogStatusFilter.SINGLE))
        assertFalse(CatalogQueryEngine.matchesStatusFilter(ongoing, CatalogStatusFilter.SINGLE))

        assertEquals(
            "https://phimimg.com/upload/poster.jpg",
            MovieRepository.getOptimizedPosterUrl("https://phimimg.com/upload/poster.jpg")
        )
        assertEquals(
            "https://yanhh3d.you/storage/poster.png",
            MovieRepository.getOptimizedPosterUrl("https://yanhh3d.you/storage/poster.png")
        )
        assertEquals(
            "https://yanhh3d.you/storage/poster.png",
            MovieRepository.getOptimizedPosterUrl("https://yanhh3d.now/storage/poster.png")
        )
        assertTrue(
            MovieRepository.getOptimizedPosterUrl("https://other-slow.example.com/a.jpg")
                .contains("wsrv.nl")
        )
    }

    @Test
    fun dohParser_and_appDiagnostics_handleValidAndMalformedInputs() {
        val sampleDoh = """
            {
              "Status": 0,
              "Answer": [
                {"name": "yanhh3d.now.", "type": 5, "data": "alias.example.com."},
                {"name": "yanhh3d.now.", "type": 1, "data": "104.21.12.34"},
                {"name": "yanhh3d.now.", "type": 1, "data": "999.1.1.1"},
                {"name": "yanhh3d.now.", "type": 1, "data": "172.67.150.22"}
              ]
            }
        """.trimIndent()
        val addrs = com.hoathinh3d.donghua.core.HttpClientProvider.parseDohAnswersJson("yanhh3d.now", sampleDoh)
        assertEquals(listOf("104.21.12.34", "172.67.150.22"), addrs.map { it.hostAddress })
        assertTrue(com.hoathinh3d.donghua.core.HttpClientProvider.parseDohAnswersJson("yanhh3d.now", "{invalid").isEmpty())

        com.hoathinh3d.donghua.core.AppDiagnostics.clear()
        for (i in 1..60) {
            com.hoathinh3d.donghua.core.AppDiagnostics.log("Test", "msg-$i")
        }
        assertEquals(50, com.hoathinh3d.donghua.core.AppDiagnostics.count())
        val dump = com.hoathinh3d.donghua.core.AppDiagnostics.dump()
        assertFalse(dump.contains("msg-10\n"))
        assertTrue(dump.contains("msg-60"))
        com.hoathinh3d.donghua.core.AppDiagnostics.clear()
        assertEquals(0, com.hoathinh3d.donghua.core.AppDiagnostics.count())
    }

    @Test
    fun catalogQueryEngine_countsAndFiltersMultiSourceSearch() {
        val mNow = sampleMovie("tien-nghich", "Tiên Nghịch", latestEp = 168).copy(sources = listOf("YanHH3D Now"))
        val mBoth = sampleMovie("dau-pha", "Đấu Phá Thương Khung", latestEp = 135).copy(sources = listOf("YanHH3D Now", "YanHH3D"))
        val mYan = sampleMovie("the-gioi", "Thế Giới Hoàn Mỹ", latestEp = 200).copy(sources = listOf("YanHH3D"))

        val hits = CatalogQueryEngine.countSearchHitsBySource(
            allMovies = listOf(mNow, mBoth, mYan),
            remoteSearchResults = emptyList(),
            searchQuery = "a"
        ).toMap()
        assertEquals(2, hits["YanHH3D"])
        assertEquals(1, hits["YanHH3D Now"])

        val onlyYan = CatalogQueryEngine.filterAndSort(
            allMovies = listOf(mNow, mBoth, mYan),
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = "the",
            searchSourceFilter = "YanHH3D"
        )
        assertEquals(listOf("the-gioi"), onlyYan.map { it.id })
    }

    @Test
    fun compatTls_parsesModernRootsPemAndBuildsCompositeTrustManager() {
        val pemFile = java.io.File("src/main/res/raw/modern_roots.pem")
        assertTrue("modern_roots.pem must exist", pemFile.exists())
        val bytes = pemFile.readBytes()
        val certs = com.hoathinh3d.donghua.core.CompatTls.parseCertificatesFromPem(bytes)
        assertTrue("Expected >= 10 modern Root CAs, got ${certs.size}", certs.size >= 10)
        assertTrue(certs.any { it.subjectX500Principal.name.contains("ISRG Root X2") })
        assertTrue(certs.any { it.subjectX500Principal.name.contains("ISRG Root X1") })

        val tm = com.hoathinh3d.donghua.core.CompatTls.buildTrustManager(bytes)
        assertTrue(tm.acceptedIssuers.size >= certs.size)
    }

    @Test
    fun appUpdateChecker_parsesCustomAndGithubManifests_andVerifiesSha256() {
        val sampleSha = "a".repeat(64)
        val customJson = """
            {
              "versionCode": 42,
              "versionName": "3.6.0-universal",
              "apkUrl": "https://cdn.example.com/HoatHinh3D-v3.6.0.apk",
              "changelog": "Tăng tốc độ phát trên TV Box",
              "sha256": "SHA256:$sampleSha"
            }
        """.trimIndent()
        val custom = com.hoathinh3d.donghua.core.AppUpdateChecker.parseManifestJson(customJson)
        assertEquals(42, custom?.versionCode)
        assertEquals("3.6.0-universal", custom?.versionName)
        assertEquals("https://cdn.example.com/HoatHinh3D-v3.6.0.apk", custom?.apkUrl)
        assertEquals("Tăng tốc độ phát trên TV Box", custom?.changelog)
        assertEquals(sampleSha, custom?.sha256)

        val ghSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val ghJson = """
            {
              "tag_name": "v3.7.1",
              "body": "Sửa lỗi đồng bộ\nSHA-256: $ghSha",
              "assets": [
                {"browser_download_url": "https://github.com/user/repo/releases/download/v3.7.1/notes.txt"},
                {"browser_download_url": "https://github.com/user/repo/releases/download/v3.7.1/app-debug.apk"}
              ]
            }
        """.trimIndent()
        val gh = com.hoathinh3d.donghua.core.AppUpdateChecker.parseManifestJson(ghJson)
        assertEquals(0, gh?.versionCode)
        assertEquals("3.7.1", gh?.versionName)
        assertEquals("https://github.com/user/repo/releases/download/v3.7.1/app-debug.apk", gh?.apkUrl)
        assertEquals(ghSha, gh?.sha256)

        val tmpFile = java.io.File.createTempFile("hh3d_sha_test", ".bin").apply {
            writeBytes("hoathinh3d-update-payload".toByteArray())
            deleteOnExit()
        }
        val computed = com.hoathinh3d.donghua.core.AppUpdateChecker.computeSha256(tmpFile)
        assertTrue(com.hoathinh3d.donghua.core.AppUpdateChecker.verifySha256(tmpFile, computed.uppercase()))
        assertFalse(com.hoathinh3d.donghua.core.AppUpdateChecker.verifySha256(tmpFile, "f".repeat(64)))
        assertTrue(com.hoathinh3d.donghua.core.AppUpdateChecker.verifySha256(tmpFile, ""))

        assertEquals(null, com.hoathinh3d.donghua.core.AppUpdateChecker.parseManifestJson("""{"invalid":true}"""))

        assertTrue(com.hoathinh3d.donghua.core.AppUpdateChecker.isNewerVersion(36, "3.5.0", currentCode = 35, currentName = "3.5.0-universal"))
        assertFalse(com.hoathinh3d.donghua.core.AppUpdateChecker.isNewerVersion(34, "4.0.0", currentCode = 35, currentName = "3.5.0-universal"))
        assertTrue(com.hoathinh3d.donghua.core.AppUpdateChecker.isNewerVersion(0, "3.6.0", currentCode = 35, currentName = "3.5.0-universal"))
        assertFalse(com.hoathinh3d.donghua.core.AppUpdateChecker.isNewerVersion(0, "3.5.0", currentCode = 35, currentName = "3.5.0-universal"))

        val ghWithCodeJson = """
            {
              "tag_name": "v42",
              "body": "versionCode: 42\nSHA-256: $ghSha",
              "assets": [
                {"browser_download_url": "https://github.com/long-1285/Hoathinh3D/releases/download/v42/HoatHinh3d.apk"}
              ]
            }
        """.trimIndent()
        val ghWithCode = com.hoathinh3d.donghua.core.AppUpdateChecker.parseManifestJson(ghWithCodeJson)
        assertEquals(42, ghWithCode?.versionCode)
        assertEquals("42", ghWithCode?.versionName)

        assertEquals(
            com.hoathinh3d.donghua.core.AppUpdateChecker.DEFAULT_MANIFEST_URL,
            com.hoathinh3d.donghua.core.AppUpdateChecker.resolveEffectiveManifestUrl("   ")
        )
        assertEquals(
            "https://raw.githubusercontent.com/long-1285/Hoathinh3D/main/version.json?t=12345",
            com.hoathinh3d.donghua.core.AppUpdateChecker.withCacheBuster(
                com.hoathinh3d.donghua.core.AppUpdateChecker.DEFAULT_MANIFEST_URL,
                12345L
            )
        )

        val badApk = java.io.File.createTempFile("hh3d_bad_apk", ".apk").apply {
            writeBytes(ByteArray(120_000) { 0x41 })
            deleteOnExit()
        }
        val goodApk = java.io.File.createTempFile("hh3d_good_apk", ".apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(120_000))
            deleteOnExit()
        }
        assertFalse(com.hoathinh3d.donghua.core.AppUpdateChecker.isValidApkArchive(badApk))
        assertTrue(com.hoathinh3d.donghua.core.AppUpdateChecker.isValidApkArchive(goodApk))

        val v72Json = """
            {
              "versionCode": 72,
              "versionName": "3.8.2-v72",
              "apkUrl": "https://github.com/long-1285/Hoathinh3D/releases/download/v72/HoatHinh3d.apk",
              "fallbackApkUrl": "https://github.com/long-1285/Hoathinh3D/releases/latest/download/HoatHinh3d.apk",
              "apkSizeBytes": 12497887,
              "sha256": "$sampleSha"
            }
        """.trimIndent()
        val parsedV72 = com.hoathinh3d.donghua.core.AppUpdateChecker.parseManifestJson(v72Json)
        assertEquals(
            "https://github.com/long-1285/Hoathinh3D/releases/latest/download/HoatHinh3d.apk",
            parsedV72?.fallbackApkUrl
        )
        assertEquals(12497887L, parsedV72?.apkSizeBytes)
        val candidates = com.hoathinh3d.donghua.core.AppUpdateChecker.buildCandidateDownloadUrls(parsedV72!!)
        assertEquals(2, candidates.size)
        assertEquals("https://github.com/long-1285/Hoathinh3D/releases/download/v72/HoatHinh3d.apk", candidates[0])
        assertEquals("https://github.com/long-1285/Hoathinh3D/releases/latest/download/HoatHinh3d.apk", candidates[1])
    }

    @Test
    fun webSourceCategories_renameFirstChipToTheLoaiPhim_andSyncLiveWebCategories() {
        assertEquals("Thể loại phim", com.hoathinh3d.donghua.data.model.InitialData.GENRES_DATA.first().label)
        assertEquals("Thể loại phim", com.hoathinh3d.donghua.data.source.YanHh3dNowScraper.STATIC_CATEGORIES.first().label)

        val portalHtml = """
            <html><body>
              <nav>
                <a href="/">Trang chủ</a>
                <a href="/danh-sach/phim-hot">Phim Hot</a>
                <a href="/danh-sach/phim-chieu-rap">Phim Chiếu Rạp</a>
                <a href="/danh-sach/phim-le">Phim Lẻ</a>
                <a href="/danh-sach/phim-bo">Phim Bộ</a>
                <a href="/danh-sach/hoat-hinh">Phim Hoạt Hình</a>
                <a href="/the-loai/hanh-dong">Phim Hành Động</a>
                <a href="/the-loai/tinh-cam">Tình Cảm</a>
                <a href="/lien-he">Liên hệ</a>
              </nav>
            </body></html>
        """.trimIndent()
        val htmlCats = com.hoathinh3d.donghua.data.source.CustomSourceParser.parseCategoriesFromHtml(portalHtml, "https://phimweb.example")
        assertEquals("Thể loại phim", htmlCats.first().label)
        val labels = htmlCats.map { it.label }
        assertTrue(labels.contains("Phim Hot"))
        assertTrue(labels.contains("Phim Chiếu Rạp"))
        assertTrue(labels.contains("Phim Lẻ"))
        assertTrue(labels.contains("Phim Bộ"))
        assertTrue(labels.contains("Phim Hoạt Hình"))
        assertTrue(labels.contains("Phim Hành Động"))
        assertTrue(labels.contains("Tình Cảm"))
        assertFalse(labels.contains("Liên hệ"))

        val apiCats = com.hoathinh3d.donghua.data.source.CustomSourceParser.parseCategoriesFromApiJson(
            """[{"name":"Hành Động","slug":"hanh-dong"},{"name":"Tình Cảm","slug":"tinh-cam"}]""",
            "https://phimapi.com",
            isPhimApi = true
        )
        assertEquals("Thể loại phim", apiCats.first().label)
        assertTrue(apiCats.any { it.label == "Phim Hot" })
        assertTrue(apiCats.any { it.label == "Phim Chiếu Rạp" })
        assertTrue(apiCats.any { it.label == "Tình Cảm" })
    }

    @Test
    fun mergeCatalogPages_replacesDeadPosterAndDeduplicatesSameTitleOrSlug() {
        val deadStub = com.hoathinh3d.donghua.data.model.DonghuaMovie(
            id = "tghm",
            slug = "the-gioi-hoan-my",
            title = "Thế Giới Hoàn Mỹ",
            originalTitle = "Perfect World",
            studio = "Foch Film",
            latestEp = 288,
            totalEp = 300,
            rating = 9.8,
            views = "22.1M",
            viewsNum = 22.1,
            quality = "4K 60FPS",
            audioModes = listOf("Thuyết Minh"),
            sources = listOf("YanHH3D Now"),
            genres = listOf("Huyền Huyễn"),
            scheduleDay = "Thứ 6",
            scheduleTime = "09:00",
            poster = "https://phimimg.com/upload/vod/20231128-1/dead.jpg"
        )
        val liveCard = deadStub.copy(
            id = "yannow_the-gioi-hoan-my-thuyet-minh-tieng-viet",
            slug = "the-gioi-hoan-my-thuyet-minh-tieng-viet",
            poster = "https://yanhh3d.now/storage/movies/the-gioi-hoan-my-1782129775.png",
            thumb = "https://yanhh3d.now/storage/movies/the-gioi-hoan-my-1782129775.png"
        )

        val merged = MovieRepository.mergeCatalogPages(listOf(deadStub), listOf(liveCard))
        assertEquals(1, merged.size)
        assertEquals("https://yanhh3d.now/storage/movies/the-gioi-hoan-my-1782129775.png", merged.first().poster)
        assertEquals("yannow_the-gioi-hoan-my-thuyet-minh-tieng-viet", merged.first().id)

        // Mọi phim mặc định trong InitialData đều phải dùng link poster sống hợp lệ (không dùng link phimimg đã chết)
        assertTrue(
            com.hoathinh3d.donghua.data.model.InitialData.INITIAL_DONGHUA_CATALOG.none {
                MovieRepository.isDeadOrBlankPoster(it.poster)
            }
        )
    }

    @Test
    fun extractPosterUrl_ignoresDataUriAndResolvesRelativeLazyAttrs() {
        val html = """
            <div>
              <img src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"
                   data-lazy-src="/storage/movies/demo-poster.jpg" />
            </div>
        """.trimIndent()
        val img = org.jsoup.Jsoup.parse(html, "https://yanhh3d.now").selectFirst("img")
        assertEquals(
            "https://yanhh3d.now/storage/movies/demo-poster.jpg",
            MovieRepository.extractPosterUrl(img, "https://yanhh3d.now")
        )
    }

    @Test
    fun sourceHealthTracker_avoidsRecentlyFailedServerWithinSameAudioGroup() {
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
        val yanEp = EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = "https://cdn1.test/ep1.m3u8")
        val backupEp = EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = "https://cdn2.test/ep1.m3u8")
        val servers = listOf(
            ServerGroup(serverName = "YanHH3D Now • Thuyết Minh (4K)", episodes = listOf(yanEp)),
            ServerGroup(serverName = "Trình phát Tích hợp • Thuyết Minh", episodes = listOf(backupEp))
        )

        // Khi cả 2 server đều khỏe, ưu tiên YanHH3D Now (index 0)
        assertEquals(0, MovieRepository.selectPreferredServerIdx(servers, "Thuyết Minh"))

        // Khi YanHH3D Now vừa lỗi phát, tự động chuyển ưu tiên sang Trình phát Tích hợp (index 1)
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.recordFailure("YanHH3D Now • Thuyết Minh (4K)")
        assertEquals(1, MovieRepository.selectPreferredServerIdx(servers, "Thuyết Minh"))

        // Khi YanHH3D Now phục hồi thành công, khôi phục lại thứ tự ưu tiên ban đầu
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.recordSuccess("YanHH3D Now • Thuyết Minh (4K)", 120L)
        assertEquals(0, MovieRepository.selectPreferredServerIdx(servers, "Thuyết Minh"))
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
    }

    @Test
    fun kkphimValidVodPostersAllowed_and_audioSuffixDuplicatesMerged() {
        // KKPhim valid /upload/vod/2026... poster URLs must NOT be marked as dead
        assertFalse(MovieRepository.isDeadOrBlankPoster("https://phimimg.com/upload/vod/20260607-1/abc123.jpg"))
        assertTrue(MovieRepository.isDeadOrBlankPoster("https://phimimg.com/upload/vod/20231128-1/dead.jpg"))

        // KKPhim parser deduplicates identical slugs inside one API list
        val dupJson = """
            {
              "items": [
                {"name": "Đấu Phá", "slug": "dau-pha", "poster_url": "upload/vod/20260607-1/p1.jpg", "episode_current": "Tập 10"},
                {"name": "Đấu Phá", "slug": "dau-pha", "poster_url": "upload/vod/20260607-1/p1.jpg", "episode_current": "Tập 11"}
              ]
            }
        """.trimIndent()
        val parsed = KKPhimSourceProvider.parseMoviesListJson(dupJson)
        assertEquals(1, parsed.items.size)
        assertEquals("https://phimimg.com/upload/vod/20260607-1/p1.jpg", parsed.items.first().posterUrl)

        // mergeMovieLists collapses same-title movies whose slug only differs by audio suffix
        val subMovie = sampleMovie("sub", "Tiên Nghịch", latestEp = 50).copy(
            slug = "tien-nghich-vietsub",
            poster = "https://phimimg.com/upload/vod/20260607-1/tn.jpg"
        )
        val dubMovie = sampleMovie("dub", "Tiên Nghịch!", latestEp = 52).copy(
            slug = "tien-nghich-thuyet-minh",
            poster = ""
        )
        val merged = MovieRepository.mergeMovieLists(listOf(listOf(subMovie, dubMovie)))
        assertEquals(1, merged.size)
        assertEquals(52, merged.first().latestEp)
        assertEquals("https://phimimg.com/upload/vod/20260607-1/tn.jpg", merged.first().poster)

        // Parenthetical audio tags deduplicate within KKPhim JSON & mergeMovieLists while distinct seasons remain separate
        val kkMixedJson = """
            {
              "items": [
                {"_id": "id1", "name": "Mục Thần Ký", "slug": "muc-than-ky", "poster_url": "uploads/movies/2026/mtk.webp"},
                {"_id": "id2", "name": "Mục Thần Ký (Thuyết Minh)", "slug": "muc-than-ky-tm", "poster_url": "uploads/movies/2026/mtk-tm.webp"},
                {"_id": "id3", "name": "Cảnh Sát Trưởng Labrador (Phần 1)", "slug": "canh-sat-labrador-phan-1", "poster_url": "uploads/movies/2026/p1.webp"},
                {"_id": "id4", "name": "Cảnh Sát Trưởng Labrador (Phần 2)", "slug": "canh-sat-labrador-phan-2", "poster_url": "uploads/movies/2026/p2.webp"}
              ]
            }
        """.trimIndent()
        val parsedMixed = KKPhimSourceProvider.parseMoviesListJson(kkMixedJson)
        assertEquals(3, parsedMixed.items.size)

        val cross1 = sampleMovie("m1", "Vùng Đất Xa Xăm", latestEp = 10).copy(
            slug = "vung-dat-xa-xam",
            poster = "https://phimimg.com/uploads/movies/a.webp",
            originalTitle = "Distant Land",
            sources = listOf("KKPhim")
        )
        val cross2 = sampleMovie("m2", "Vùng Đất Xa Xăm (Vietsub)", latestEp = 12).copy(
            slug = "vung-dat-xa-xam-2026",
            poster = "https://yanhh3d.now/storage/b.png",
            originalTitle = "Yuan Fang",
            sources = listOf("YanHH3DNow")
        )
        val nonSearchFiltered = CatalogQueryEngine.filterAndSort(
            allMovies = listOf(cross1, cross2),
            activeGenreMovies = null,
            remoteSearchResults = emptyList(),
            selectedGenre = "Tất cả",
            searchQuery = ""
        )
        assertEquals(1, nonSearchFiltered.size)
        assertEquals(12, nonSearchFiltered.first().latestEp)
    }

    @Test
    fun kkphimMultiSeasonSeries_collapsedInCatalogAndCrossPageMerge_butSearchSeasonHintPreserved() {
        // Mô phỏng đúng trang 2 thực tế của KKPhim với 6 phần Phòng Thí Nghiệm Crunch liên tiếp
        val crunchSeasons = (6 downTo 1).map { season ->
            sampleMovie(
                id = "phong-thi-nghiem-crunch-phan-$season",
                title = "Phòng Thí Nghiệm Crunch (Phần $season)",
                latestEp = if (season == 6) 11 else 7
            ).copy(
                slug = "phong-thi-nghiem-crunch-phan-$season",
                originalTitle = "Mark Rober's CrunchLabs (Season $season)",
                studio = "${if (season == 1) 2025 else 2026} • KKPhim",
                sources = listOf("KKPhim"),
                poster = "https://phimimg.com/upload/vod/20260327-1/bd8873c5088c4a133a24dc99539d5a97.jpg"
            )
        }
        val extraMovie = sampleMovie("nguoi-tinh-cua-tu-than", "Người Tình Của Tử Thần", latestEp = 1).copy(
            slug = "nguoi-tinh-cua-tu-than",
            sources = listOf("KKPhim"),
            poster = "https://phimimg.com/uploads/movies/2026/grim.webp"
        )
        val page2End = sampleMovie("mac-ket-voi-me-thong-gia-phan-4", "Mắc Kẹt Với Mẹ Thông Gia (Phần 4)", latestEp = 8).copy(
            slug = "mac-ket-voi-me-thong-gia-phan-4",
            studio = "2026 • KKPhim",
            sources = listOf("KKPhim"),
            poster = "https://phimimg.com/uploads/movies/2026/mil4.webp"
        )
        val page3Start = (3 downTo 1).map { s ->
            sampleMovie("mac-ket-voi-me-thong-gia-phan-$s", "Mắc Kẹt Với Mẹ Thông Gia (Phần $s)", latestEp = 8).copy(
                slug = "mac-ket-voi-me-thong-gia-phan-$s",
                studio = "2025 • KKPhim",
                sources = listOf("KKPhim"),
                poster = "https://phimimg.com/uploads/movies/2026/mil$s.webp"
            )
        }

        // Xuyên trang Page 2 + Page 3: 6 phần Crunch -> 1 thẻ (Phần 6), 4 phần Mắc Kẹt -> 1 thẻ (Phần 4)
        val mergedAcrossPages = MovieRepository.mergeCatalogPages(
            existing = crunchSeasons + listOf(extraMovie, page2End),
            incoming = page3Start
        )
        assertEquals(3, mergedAcrossPages.size)
        assertEquals("phong-thi-nghiem-crunch-phan-6", mergedAcrossPages[0].slug)
        assertEquals("nguoi-tinh-cua-tu-than", mergedAcrossPages[1].slug)
        assertEquals("mac-ket-voi-me-thong-gia-phan-4", mergedAcrossPages[2].slug)

        // Khi Phần 1 đứng trước Phần 6, collapseSeriesDuplicates vẫn chọn phần mới nhất (Phần 6)
        val ascSeasons = crunchSeasons.reversed()
        val collapsedAsc = MovieRepository.collapseSeriesDuplicates(ascSeasons, onlyForSourceId = "KKPhim")
        assertEquals(1, collapsedAsc.size)
        assertEquals("phong-thi-nghiem-crunch-phan-6", collapsedAsc.first().slug)

        // Guard phim remake cách xa năm phát hành (1981 vs 2026): không gộp nhầm Bốn Mùa (1981) với Bốn Mùa (Phần 2)
        val classic1981 = sampleMovie("bon-mua-1981", "Bốn Mùa", latestEp = 1).copy(
            slug = "bon-mua-1981",
            originalTitle = "The Four Seasons",
            studio = "1981 • KKPhim",
            sources = listOf("KKPhim"),
            poster = "https://phimimg.com/uploads/movies/1981/bm.webp"
        )
        val seriesP1 = sampleMovie("bon-mua-phan-1", "Bốn Mùa (Phần 1)", latestEp = 8).copy(
            slug = "bon-mua-phan-1",
            originalTitle = "The Four Seasons (Season 1)",
            studio = "2025 • KKPhim",
            sources = listOf("KKPhim"),
            poster = "https://phimimg.com/uploads/movies/2025/bm1.webp"
        )
        val seriesP2 = sampleMovie("bon-mua-phan-2", "Bốn Mùa (Phần 2)", latestEp = 8).copy(
            slug = "bon-mua-phan-2",
            originalTitle = "The Four Seasons (Season 2)",
            studio = "2026 • KKPhim",
            sources = listOf("KKPhim"),
            poster = "https://phimimg.com/uploads/movies/2026/bm2.webp"
        )
        val guarded = MovieRepository.collapseSeriesDuplicates(listOf(classic1981, seriesP1, seriesP2), "KKPhim")
        assertEquals(2, guarded.size)
        assertTrue(guarded.any { it.slug == "bon-mua-1981" })
        assertTrue(guarded.any { it.slug == "bon-mua-phan-2" })

        // Tìm kiếm không ghi số phần -> gom 1 thẻ đại diện; tìm kiếm ghi rõ "phan 2" -> giữ đúng Phần 2
        val searchGeneral = CatalogQueryEngine.filterAndSort(
            allMovies = emptyList(),
            activeGenreMovies = null,
            remoteSearchResults = crunchSeasons,
            selectedGenre = "Tất cả",
            searchQuery = "Mark Rober"
        )
        assertEquals(1, searchGeneral.size)
        assertEquals("phong-thi-nghiem-crunch-phan-6", searchGeneral.first().slug)

        val searchSpecific = CatalogQueryEngine.filterAndSort(
            allMovies = emptyList(),
            activeGenreMovies = null,
            remoteSearchResults = crunchSeasons,
            selectedGenre = "Tất cả",
            searchQuery = "Phong thi nghiem phan 2"
        )
        assertTrue(searchSpecific.isNotEmpty())
        assertEquals("phong-thi-nghiem-crunch-phan-2", searchSpecific.first().slug)

        // Tag âm thanh ghép trong ngoặc như "(Thuyết Minh - Full)" vẫn chuẩn hóa trùng tên gốc
        assertEquals(
            MovieRepository.canonicalTitleKey("Mục Thần Ký"),
            MovieRepository.canonicalTitleKey("Mục Thần Ký (Thuyết Minh - Full)")
        )
    }

    @Test
    fun rankServerGroups_prioritizesHealthyDirectDubbedServersAndDedupes() {
        val unhealthyDub = com.hoathinh3d.donghua.data.model.ServerGroup(
            serverName = "KKPhim (Thuyết Minh)",
            episodes = (1..20).map { com.hoathinh3d.donghua.data.model.EpisodeItem("Tập $it", "tap-$it", linkM3u8 = "https://cdn.a/ep$it.m3u8") }
        )
        val healthySub = com.hoathinh3d.donghua.data.model.ServerGroup(
            serverName = "YanHH3D (Vietsub)",
            episodes = (1..30).map { com.hoathinh3d.donghua.data.model.EpisodeItem("Tập $it", "tap-$it", linkM3u8 = "https://cdn.b/ep$it.m3u8") }
        )
        val healthyDub = com.hoathinh3d.donghua.data.model.ServerGroup(
            serverName = "YanHH3D Now (Thuyết Minh)",
            episodes = (1..25).map { com.hoathinh3d.donghua.data.model.EpisodeItem("Tập $it", "tap-$it", linkM3u8 = "https://cdn.c/ep$it.m3u8") }
        )
        val duplicateDub = unhealthyDub.copy(serverName = "  kkphim (thuyết minh)  ")

        com.hoathinh3d.donghua.data.source.SourceHealthTracker.recordFailure("KKPhim (Thuyết Minh)")
        val ranked = MovieRepository.rankServerGroups(listOf(unhealthyDub, healthySub, healthyDub, duplicateDub))
        assertEquals(3, ranked.size)
        assertEquals("YanHH3D Now (Thuyết Minh)", ranked[0].serverName)
        assertEquals("YanHH3D (Vietsub)", ranked[1].serverName)
        assertEquals("KKPhim (Thuyết Minh)", ranked[2].serverName)
    }

    @Test
    fun ultraLowRam_locks1080pBefore4kOnYanHh3dNow_andFallsBackWhen1080Fails() {
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
        val eps = (1..20).map {
            com.hoathinh3d.donghua.data.model.EpisodeItem("Tập $it", "tap-$it", wpServerSv = "hls")
        }
        val srv4k = com.hoathinh3d.donghua.data.model.ServerGroup("YanHH3D Now • Thuyết Minh (4K)", eps)
        val srv1080 = com.hoathinh3d.donghua.data.model.ServerGroup("YanHH3D Now • Thuyết Minh (1080)", eps)
        val srv1080Minus = com.hoathinh3d.donghua.data.model.ServerGroup("YanHH3D Now • Thuyết Minh (1080-)", eps)
        val groups = listOf(srv4k, srv1080, srv1080Minus)

        // Thiết bị thường: giữ nguyên 4K đứng đầu
        assertEquals(0, MovieRepository.selectPreferredServerIdx(groups, "Thuyết Minh", prefer1080p = false))

        // Thiết bị Ultra-Low RAM (MiTV4 <= 1.8GB): tự ưu tiên 1080 trước 4K
        assertEquals(1, MovieRepository.selectPreferredServerIdx(groups, "Thuyết Minh", prefer1080p = true))
        val rankedLow = MovieRepository.rankServerGroups(groups, "Thuyết Minh", prefer1080p = true)
        assertEquals("YanHH3D Now • Thuyết Minh (1080)", rankedLow[0].serverName)
        assertEquals("YanHH3D Now • Thuyết Minh (1080-)", rankedLow[1].serverName)
        assertEquals("YanHH3D Now • Thuyết Minh (4K)", rankedLow[2].serverName)

        // Nếu server 1080 vừa lỗi, tự động lùi sang 1080-
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.recordFailure("YanHH3D Now • Thuyết Minh (1080)")
        assertEquals(2, MovieRepository.selectPreferredServerIdx(groups, "Thuyết Minh", prefer1080p = true))
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
    }

    @Test
    fun customSourceParser_extractsModernTailwindCards_andNextRsc_withMatchingSourceIds() {
        val customSrc = com.hoathinh3d.donghua.data.model.DonghuaSource(
            id = "Web_vieflix_101",
            name = "vieflix",
            url = "https://vieflix.org",
            hostname = "vieflix.org",
            type = "Smart Scraper",
            ping = "80ms",
            quality = "4K 60FPS",
            desc = "Custom Web",
            enabled = true,
            isCustom = true
        )

        // 1. HTML hiện đại (Tailwind card: <a href> nằm ngang hàng <img>, không lồng nhau)
        val modernHtml = """
            <html><body>
              <div class="grid grid-cols-3 gap-4">
                <div class="group relative">
                  <img data-src="https://img.vieflix.org/p1.webp" alt="Phàm Nhân Tu Tiên" />
                  <a href="/phim/pham-nhan-tu-tien" title="Phàm Nhân Tu Tiên"></a>
                  <h3>Phàm Nhân Tu Tiên</h3>
                  <span class="episode">Tập 128</span>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val htmlMovies = com.hoathinh3d.donghua.data.source.CustomSourceParser.extractMoviesFromHtmlOrScripts(
            modernHtml,
            "https://vieflix.org/",
            customSrc
        )
        assertEquals(1, htmlMovies.size)
        assertEquals("Phàm Nhân Tu Tiên", htmlMovies[0].title)
        assertEquals("https://img.vieflix.org/p1.webp", htmlMovies[0].poster)
        assertEquals("https://vieflix.org/phim/pham-nhan-tu-tien", htmlMovies[0].customWebUrl)
        assertTrue(htmlMovies[0].sources.contains("Web_vieflix_101"))
        assertTrue(htmlMovies[0].sources.contains("vieflix"))

        // 2. Next.js RSC Flight payload (self.__next_f.push)
        val rscHtml = """
            <html><body>
              <div id="root"></div>
              <script>self.__next_f.push([1,"{\"movies\":[{\"slug\":\"dau-pha-thuong-khung\",\"name\":\"Đấu Phá Thương Khung\",\"poster_url\":\"https://cdn.vieflix.org/dp.jpg\"}]}"])</script>
            </body></html>
        """.trimIndent()
        val rscMovies = com.hoathinh3d.donghua.data.source.CustomSourceParser.extractMoviesFromHtmlOrScripts(
            rscHtml,
            "https://vieflix.org/",
            customSrc
        )
        assertEquals(1, rscMovies.size)
        assertEquals("Đấu Phá Thương Khung", rscMovies[0].title)
        assertEquals("https://cdn.vieflix.org/dp.jpg", rscMovies[0].poster)
        assertTrue(rscMovies[0].sources.contains("Web_vieflix_101"))
    }

    @Test
    fun customSourceParser_detectsM3u8EmbedAndOphimJsonApiWithDetailServers() {
        val customJsonSrc = com.hoathinh3d.donghua.data.model.DonghuaSource(
            id = "Web_OPhim_202",
            name = "OPhim Custom",
            url = "https://ophim1.com/v1/api/danh-sach/phim-moi-cap-nhat",
            hostname = "ophim1.com",
            type = "JSON / CMS API",
            ping = "60ms",
            quality = "4K 60FPS",
            desc = "JSON API",
            enabled = true,
            isCustom = true
        )

        // 1. JSON API chuẩn OPhim (giữ đúng APP_DOMAIN_CDN_IMAGE + gắn customWebUrl trỏ tới /v1/api/phim/<slug>)
        val ophimListJson = """
            {
              "status": "success",
              "data": {
                "APP_DOMAIN_CDN_IMAGE": "https://img.ophim.live",
                "items": [
                  {
                    "name": "Tiên Nghịch",
                    "slug": "tien-nghich",
                    "origin_name": "Renegade Immortal",
                    "thumb_url": "tien-nghich-thumb.jpg",
                    "episode_current": "Tập 75",
                    "lang": "Thuyết Minh",
                    "quality": "FHD"
                  }
                ]
              }
            }
        """.trimIndent()
        val parsedList = com.hoathinh3d.donghua.data.source.CustomSourceParser.extractMoviesFromJsonText(
            jsonText = ophimListJson,
            baseOrigin = "https://ophim1.com",
            source = customJsonSrc,
            forcedGenre = null,
            pageUrl = "https://ophim1.com/v1/api/danh-sach/phim-moi-cap-nhat"
        )
        assertEquals(1, parsedList.size)
        assertEquals("https://img.ophim.live/uploads/movies/tien-nghich-thumb.jpg", parsedList[0].poster)
        assertEquals("https://ophim1.com/v1/api/phim/tien-nghich", parsedList[0].customWebUrl)
        assertEquals(75, parsedList[0].latestEp)
        assertEquals("Thuyết Minh", parsedList[0].audioModes.first())

        // 2. JSON chi tiết phim OPhim (data.item.episodes[].server_data[])
        val ophimDetailJson = """
            {
              "status": "success",
              "data": {
                "APP_DOMAIN_CDN_IMAGE": "https://img.ophim.live",
                "item": {
                  "name": "Tiên Nghịch",
                  "slug": "tien-nghich",
                  "episodes": [
                    {
                      "server_name": "Vietsub #1",
                      "server_data": [
                        {
                          "name": "75",
                          "slug": "75",
                          "link_embed": "https://player.ophim.live/embed/tn75",
                          "link_m3u8": "https://cdn.ophim.live/tn75/index.m3u8"
                        }
                      ]
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val detailServers = com.hoathinh3d.donghua.data.source.CustomSourceParser.parseJsonDetailServers(
            ophimDetailJson,
            "https://ophim1.com",
            "OPhim Custom"
        )
        assertEquals(1, detailServers.size)
        assertEquals("Tập 75", detailServers[0].episodes[0].name)
        assertEquals("https://cdn.ophim.live/tn75/index.m3u8", detailServers[0].episodes[0].linkM3u8)

        // 3. Nhận diện M3U8 (kể cả không có đuôi .m3u8 qua Content-Type / #EXTM3U), MP4 & Embed
        assertTrue(com.hoathinh3d.donghua.data.source.CustomSourceParser.isM3u8Url("https://cdn.site/master.m3u8?token=abc"))
        assertTrue(
            com.hoathinh3d.donghua.data.source.CustomSourceParser.isM3u8Payload(
                url = "https://cdn.site/play?id=999",
                contentType = "application/vnd.apple.mpegurl",
                body = ""
            )
        )
        assertTrue(
            com.hoathinh3d.donghua.data.source.CustomSourceParser.isM3u8Payload(
                url = "https://cdn.site/stream",
                contentType = "text/plain",
                body = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200000\nchunk.m3u8"
            )
        )
        assertTrue(com.hoathinh3d.donghua.data.source.CustomSourceParser.isDirectBinaryVideoUrl("https://cdn.site/ep1.mp4?download=1"))
        assertTrue(com.hoathinh3d.donghua.data.source.CustomSourceParser.looksLikeEmbedUrl("https://player.example.com/embed/dau-pha-01"))
        assertFalse(com.hoathinh3d.donghua.data.source.CustomSourceParser.looksLikeEmbedUrl("https://cdn.site/master.m3u8"))

        // 4. Bóc tách iframe data-src từ trang Embed HTML
        val embedHtml = """
            <html><body>
              <iframe data-src="https://iframe.player.test/e/xyz123" allowfullscreen></iframe>
            </body></html>
        """.trimIndent()
        val embedGroup = com.hoathinh3d.donghua.data.source.CustomSourceParser.extractPlayableGroupFromHtml(
            "https://player.example.com/embed/1",
            embedHtml,
            "EmbedVIP"
        )
        assertEquals("https://iframe.player.test/e/xyz123", embedGroup?.episodes?.firstOrNull()?.linkEmbed)
    }

    @Test
    fun selectFailoverServerIdx_neverFallsBackToServerMissingTargetEpisode() {
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
        val eps20 = (1..20).map {
            com.hoathinh3d.donghua.data.model.EpisodeItem("Tập $it", "tap-$it", wpServerSv = "hls")
        }
        val eps19 = (1..19).map {
            com.hoathinh3d.donghua.data.model.EpisodeItem("Tập $it", "tap-$it", linkM3u8 = "https://cdn.kk/$it.m3u8")
        }
        val groups = listOf(
            com.hoathinh3d.donghua.data.model.ServerGroup("YanHH3D Now • Thuyết Minh (4K)", eps20),
            com.hoathinh3d.donghua.data.model.ServerGroup("YanHH3D Now • Thuyết Minh (1080)", eps20),
            com.hoathinh3d.donghua.data.model.ServerGroup("YanHH3D Now • Vietsub (1080)", eps20),
            com.hoathinh3d.donghua.data.model.ServerGroup("KKPhim • Vietsub", eps19)
        )

        // Tập 20: loại server 0 hiện tại -> chọn server 1 (cùng Thuyết Minh và có Tập 20)
        val firstFailover = MovieRepository.selectFailoverServerIdx(
            serverGroups = groups,
            currentServerIdx = 0,
            targetEpNum = 20,
            failedServerKeys = setOf("yanhh3d now • thuyết minh (4k)")
        )
        assertEquals(1, firstFailover)

        // Khi cả 2 server Thuyết Minh (4K & 1080) đã fail -> chuyển sang Vietsub (1080) có Tập 20
        val secondFailover = MovieRepository.selectFailoverServerIdx(
            serverGroups = groups,
            currentServerIdx = 1,
            targetEpNum = 20,
            failedServerKeys = setOf(
                "yanhh3d now • thuyết minh (4k)",
                "yanhh3d now • thuyết minh (1080)"
            )
        )
        assertEquals(2, secondFailover)

        // Khi mọi server có Tập 20 đều fail -> KHÔNG nhảy sang KKPhim (chỉ có 19 tập) để ép tụt Tập 20 -> Tập 19
        val exhausted = MovieRepository.selectFailoverServerIdx(
            serverGroups = groups,
            currentServerIdx = 2,
            targetEpNum = 20,
            failedServerKeys = setOf(
                "yanhh3d now • thuyết minh (4k)",
                "yanhh3d now • thuyết minh (1080)",
                "yanhh3d now • vietsub (1080)"
            )
        )
        assertEquals(-1, exhausted)
    }

    @Test
    fun isCompatibleCrossSourceDetail_blocksHoaVuongLiveActionAndDifferentTitles() {
        val yanDonghua = com.hoathinh3d.donghua.data.model.DonghuaMovie(
            id = "yan_15568",
            slug = "hoa-vuong",
            title = "Hoả Vượng",
            originalTitle = "YanHH3D • Hoả Vượng",
            studio = "YanHH3D 4K",
            latestEp = 1,
            totalEp = 180,
            rating = 9.8,
            views = "11.0M",
            viewsNum = 11.0,
            quality = "4K / 1080p",
            audioModes = listOf("Thuyết Minh", "Vietsub"),
            sources = listOf("YanHH3D"),
            genres = listOf("Kiếm Hiệp", "Tiên Hiệp", "Tu Tiên"),
            scheduleDay = "Thứ 7",
            scheduleTime = "09:30",
            poster = "https://yanhh3d.ee/wp-content/uploads/2026/11/Hoa-Vuong.jpg"
        )

        // 1. Chặn phim truyền hình Việt Nam "Hoa Vương" (102 tập, Tình Cảm/Tâm Lý) từ KKPhim / 500Phim
        assertFalse(
            MovieRepository.isCompatibleCrossSourceDetail(
                expectedMovie = yanDonghua,
                candidateTitle = "Hoa Vương",
                candidateOriginTitle = "The Flower Of Queen",
                candidateGenres = listOf("Tình Cảm", "Tâm Lý"),
                candidateCountries = listOf("Việt Nam"),
                candidateSourceId = "KKPhim"
            )
        )
        assertFalse(
            MovieRepository.isCompatibleCrossSourceDetail(
                expectedMovie = yanDonghua,
                candidateTitle = "Hoa Vương",
                candidateOriginTitle = "The Flower Of Queen",
                candidateGenres = listOf("Tình Cảm", "Tâm Lý"),
                candidateCountries = listOf("Việt Nam"),
                candidateSourceId = "500Phim"
            )
        )

        // 2. Chặn phim khác chỉ trùng tiền tố "Hoa Vương Hải Tặc" từ NguonC
        assertFalse(
            MovieRepository.isCompatibleCrossSourceDetail(
                expectedMovie = yanDonghua,
                candidateTitle = "Hoa Vương Hải Tặc",
                candidateOriginTitle = "The Pirates! Band Of Misfits",
                candidateGenres = listOf("Hoạt Hình", "Phiêu Lưu"),
                candidateCountries = listOf("Âu Mỹ"),
                candidateSourceId = "NguonC"
            )
        )

        // 3. Chấp nhận chính xác "Hỏa Vượng" (chuẩn hóa dấu thanh oả <-> ỏa) là Hoạt Hình
        assertTrue(
            MovieRepository.isCompatibleCrossSourceDetail(
                expectedMovie = yanDonghua,
                candidateTitle = "Hỏa Vượng",
                candidateOriginTitle = "Dao Quy Di Tien",
                candidateGenres = listOf("Hoạt Hình", "Tu Tiên"),
                candidateCountries = listOf("Trung Quốc"),
                candidateSourceId = "KKPhim"
            )
        )

        // 4. Chiều ngược lại: mở phim người đóng "Hoa Vương" trên KKPhim không được ghép nhầm Hoạt Hình "Hoả Vượng" từ YanHH3D
        val liveActionMovie = yanDonghua.copy(
            id = "hoa-vuong",
            title = "Hoa Vương",
            originalTitle = "The Flower Of Queen",
            studio = "2023 • KKPhim",
            sources = listOf("KKPhim"),
            genres = listOf("Tình Cảm", "Tâm Lý")
        )
        assertFalse(
            MovieRepository.isCompatibleCrossSourceDetail(
                expectedMovie = liveActionMovie,
                candidateTitle = "Hoả Vượng",
                candidateGenres = listOf("Tu Tiên"),
                candidateSourceId = "YanHH3D"
            )
        )
        // Nhưng chính KKPhim thì luôn được phép
        assertTrue(
            MovieRepository.isCompatibleCrossSourceDetail(
                expectedMovie = liveActionMovie,
                candidateTitle = "Hoa Vương",
                candidateGenres = listOf("Tình Cảm", "Tâm Lý"),
                candidateCountries = listOf("Việt Nam"),
                candidateSourceId = "KKPhim"
            )
        )
    }
}
