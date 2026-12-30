package com.hoathinh3d.donghua

import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.player.HlsCacheProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class YanHh3dNowScraperTest {

    @Test
    fun parseMoviesListHtml_extractsCardsAndPagination() {
        val html = """
            <div class="flw-item">
                <div class="film-poster">
                    <div class="tick tick-rate">168/180 [4K]</div>
                    <div class="tick ltr"><div class="tick-item tick-dub">4K TM-VS</div><h4>Tiên Nghịch</h4></div>
                    <img data-src="https://yanhh3d.now/storage/movies/tien-nghich.png" alt="Tiên Nghịch" />
                    <a href="https://yanhh3d.now/tien-nghich" class="film-poster-ahref" title="Tiên Nghịch"></a>
                </div>
            </div>
            <ul class="pagination"><li><a href="https://yanhh3d.now/moi-cap-nhat?page=20">20</a></li></ul>
        """.trimIndent()
        val page = YanHh3dNowScraper.parseMoviesListHtml(html)
        assertEquals(1, page.movies.size)
        assertEquals("tien-nghich", page.movies[0].slug)
        assertEquals(168, page.movies[0].latestEp)
        assertEquals(180, page.movies[0].totalEp)
        assertEquals("Đang chiếu", page.movies[0].statusLabel)
        assertTrue(page.movies[0].audioModes.contains("Thuyết Minh"))
        assertEquals(20, page.totalPages)

        val mixedStatusHtml = """
            <div class="flw-item">
                <div class="film-poster">
                    <div class="tick tick-rate">202/... [4K]</div>
                    <div class="tick ltr"><h4>Luyện Khí Mười Vạn Năm</h4></div>
                    <a href="https://yanhh3d.now/luyen-khi-muoi-van-nam"></a>
                </div>
            </div>
            <div class="flw-item">
                <div class="film-poster">
                    <div class="tick tick-rate">Full Movie [4K]</div>
                    <div class="tick ltr"><h4>Tiên Nghịch Movie</h4></div>
                    <a href="https://yanhh3d.now/tien-nghich-movie"></a>
                </div>
            </div>
            <div class="flw-item">
                <div class="film-poster">
                    <div class="tick tick-rate">Trailer - 29/11 Lên Sóng</div>
                    <div class="tick ltr"><h4>Bí Ẩn</h4></div>
                    <a href="https://yanhh3d.now/bi-an"></a>
                </div>
            </div>
        """.trimIndent()
        val mixed = YanHh3dNowScraper.parseMoviesListHtml(mixedStatusHtml)
        assertEquals(3, mixed.movies.size)
        assertEquals("Đang chiếu", mixed.movies[0].statusLabel)
        assertEquals(0, mixed.movies[0].totalEp)
        assertEquals("Hoàn thành", mixed.movies[1].statusLabel)
        assertEquals("Đang chiếu", mixed.movies[2].statusLabel)
    }

    @Test
    fun parseWatchPageEpisodesAndButtons_extractsBothAudioTabsAndServers() {
        val watchHtml = """
            <div id="list_sv">
                <a class="btn btn3dsv" id="sv_LINK1" name="LINK1" data-src="https://scontent.streamrpt1.site/o2/v/test1.m3u8">1080</a>
                <a class="btn btn3dsv" id="sv_LINK5" name="LINK5" data-src="https://scontent.streamrpt1.site/o2/v/test5.m3u8">4K</a>
                <a class="btn btn3dsv" id="sv_LINK2" name="LINK2" data-src="https://scontent.streamrpt1.site/play-fb-v8/play/123">HD</a>
            </div>
            <div id="detail-ss-list">
                <ul class="nav nav-tabs pre-tabs sever-ep">
                    <li class="nav-item"><a href="#top-comment" class="nav-link">Thuyết Minh</a></li>
                    <li class="nav-item"><a href="#new-comment" class="nav-link">Vietsub</a></li>
                </ul>
                <div id="comment-widget">
                    <div id="top-comment" class="tab-pane active">
                        <a class="ssl-item ep-item" href="https://yanhh3d.now/tien-nghich/tap-168" title="168">168</a>
                        <a class="ssl-item ep-item" href="https://yanhh3d.now/tien-nghich/tap-44" title="44">44</a>
                    </div>
                    <div id="new-comment" class="tab-pane">
                        <a class="ssl-item ep-item" href="https://yanhh3d.now/sever2/tien-nghich/tap-2" title="2">2</a>
                        <a class="ssl-item ep-item" href="https://yanhh3d.now/sever2/tien-nghich/tap-1" title="1">1</a>
                    </div>
                </div>
            </div>
        """.trimIndent()

        val btns = YanHh3dNowScraper.parseWatchButtons(watchHtml)
        assertEquals(3, btns.size)
        assertEquals("4K", btns[1].label)

        val tabs = YanHh3dNowScraper.parseWatchPageEpisodes(watchHtml)
        assertEquals(2, tabs.size)
        assertEquals("Thuyết Minh", tabs[0].audioLabel)
        assertEquals("tap-44", tabs[0].episodes[0].slug)
        assertEquals("tap-168", tabs[0].episodes[1].slug)
        assertEquals("Vietsub", tabs[1].audioLabel)
        assertEquals("tap-1", tabs[1].episodes[0].slug)
    }

    @Test
    fun decodeStreamrptObfAndCccc_extractsDirectUrls() {
        val json = """{"sU":"https://cdn.test/stream?t=1","pU":"https://cdn.test/stream-plain?t=1"}"""
        val b64 = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        val html = """<div id="player" data-obf="$b64"></div>"""
        assertEquals("https://cdn.test/stream-plain?t=1", YanHh3dNowScraper.decodeStreamrptObf(html))

        // Hỗ trợ cả URL-safe Base64 không padding trên API 23
        val urlSafeNoPad = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        assertEquals(
            "https://cdn.test/stream-plain?t=1",
            YanHh3dNowScraper.decodeStreamrptObf("""<div id="player" data-obf="$urlSafeNoPad"></div>""")
        )

        // Không fallback sang sU (luồng mã hóa #ENC-AESGCM) khi thiếu pU
        val encOnlyB64 = Base64.getEncoder().encodeToString("""{"sU":"https://cdn.test/stream?t=1"}""".toByteArray(Charsets.UTF_8))
        assertEquals(null, YanHh3dNowScraper.decodeStreamrptObf("""<div data-obf="$encOnlyB64"></div>"""))

        val fbHtml = """<script>var cccc = "https:\/\/video.fbcdn.net\/v\/play.mp4?a=1\u0026b=2";</script>"""
        assertEquals("https://video.fbcdn.net/v/play.mp4?a=1&b=2", YanHh3dNowScraper.extractFbCcccMp4(fbHtml))

        val embedTpl = """<script>const storage='drive'; const m3u8Url = `https://cdn.test/file/abc/master.m3u8?storage=${'$'}{storage}`;</script>"""
        assertEquals("https://cdn.test/file/abc/master.m3u8?storage=drive", YanHh3dNowScraper.extractEmbedMasterM3u8(embedTpl))

        val sev2Div = """<div id="player" data-stream-url="https://cdn.test/stream/m3u8/xyz.m3u8"></div>"""
        assertEquals("https://cdn.test/stream/m3u8/xyz.m3u8", YanHh3dNowScraper.extractEmbedMasterM3u8(sev2Div))

        val rpt2Div = """<div id="player" data-stream="https://scontent-sin2-9-xx.streamrpt2.site/o2/v/abc.m3u8/stream" data-hash="h1"></div>"""
        assertEquals(
            "https://scontent-sin2-9-xx.streamrpt2.site/o2/v/abc.m3u8/stream",
            YanHh3dNowScraper.extractEmbedMasterM3u8(rpt2Div)
        )
    }

    @Test
    fun serverPriorityScore_demotesMinusMirrorsBelowHdAndTracksHostFailures() {
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
        val html = """
            <div id="list_sv">
                <a class="btn btn3dsv" id="sv_LINK4" name="LINK4" data-src="https://scontent-sin2-7-xx.streamrpt2.site/o2/v/bad.m3u8">1080-</a>
                <a class="btn btn3dsv" id="sv_LINK2" name="LINK2" data-src="https://scontent-sin2-10-xx.streamrpt2.site/play-fb-v8/play/hd">HD</a>
                <a class="btn btn3dsv" id="sv_LINK6" name="LINK6" data-src="https://scontent-sin2-7-xx.streamrpt2.site/o2/v/bad4k.m3u8">4K-</a>
                <a class="btn btn3dsv" id="sv_LINK1" name="LINK1" data-src="https://scontent-sin2-9-xx.streamrpt2.site/o2/v/1080.m3u8">1080</a>
                <a class="btn btn3dsv" id="sv_LINK5" name="LINK5" data-src="https://scontent-sin2-9-xx.streamrpt2.site/o2/v/4k.m3u8">4K</a>
            </div>
        """.trimIndent()
        val sorted = YanHh3dNowScraper.parseWatchButtons(html)
            .sortedBy { YanHh3dNowScraper.serverPriorityScore(it) }
        assertEquals(listOf("4K", "1080", "HD", "4K-", "1080-"), sorted.map { it.label })

        // Nếu host 4K/1080 lỗi, các nút dùng chung host tự động lùi sau HD
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.recordHostFailure("https://scontent-sin2-9-xx.streamrpt2.site/o2/v/4k.m3u8")
        val afterFailure = YanHh3dNowScraper.parseWatchButtons(html)
            .sortedBy { YanHh3dNowScraper.serverPriorityScore(it) }
        assertEquals("HD", afterFailure.first().label)
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
    }

    @Test
    fun trailerButtonAndGenericLinkKey_areRejectedProperly() {
        val trailerHtml = """
            <div id="list_sv">
                <a class="btn btn3dsv" id="sv_LINK10" name="LINK10" data-src="https://scontent-sin2-9-xx.streamrpt2.site/o2/v/trailer.m3u8">Trailer</a>
                <a class="btn btn3dsv" id="sv_LINK9" name="LINK9" data-src="https://abysscdn.com/abc">Link10</a>
                <a class="btn btn3dsv" id="sv_LINK2" name="LINK2" data-src="https://scontent-sin2-10-xx.streamrpt2.site/play-fb-v8/play/hd">HD</a>
            </div>
        """.trimIndent()
        val btns = YanHh3dNowScraper.parseWatchButtons(trailerHtml)
        val trailerBtn = btns.first { it.label == "Trailer" }
        assertTrue(YanHh3dNowScraper.isTrailerButton(trailerBtn))
        assertFalse(YanHh3dNowScraper.isDirectNativeServer(trailerBtn))
        assertEquals(500, YanHh3dNowScraper.serverPriorityScore(trailerBtn))

        // Không được khớp nhầm req="LINK10" sang name="LINK9" label="Link10"
        val nonTrailer = btns.filterNot { YanHh3dNowScraper.isTrailerButton(it) }
        assertEquals(null, YanHh3dNowScraper.matchRequestedButton(nonTrailer, "LINK10"))
        assertEquals("LINK2", YanHh3dNowScraper.matchRequestedButton(nonTrailer, "LINK2")?.name)
    }

    @Test
    fun isLowResFbMp4Url_distinguishes360pSveSdFrom720pHd() {
        val efgSd = Base64.getEncoder().encodeToString(
            """{"vencode_tag":"xpv_progressive.FACEBOOK..C3.640.sve_sd"}""".toByteArray(Charsets.UTF_8)
        )
        val fb360 = "https://scontent-sin2-3.xx.fbcdn.net/o1/v/t2/f2/m412/test.mp4?efg=$efgSd&bitrate=449818&tag=sve_sd"
        val fb720 = "https://scontent-sin2-3.xx.fbcdn.net/o1/v/t2/f2/m412/test.mp4?bitrate=1822737&tag=dash_h264-basic-gen2_720p"
        val hls1080 = "https://scontent-sin2-4-xx.streamrpt2.site/file/abc/master.m3u8?storage=drive"
        assertTrue(YanHh3dNowScraper.isLowResFbMp4Url(fb360))
        assertFalse(YanHh3dNowScraper.isLowResFbMp4Url(fb720))
        assertFalse(YanHh3dNowScraper.isLowResFbMp4Url(hls1080))
    }

    @Test
    fun serverPriorityScore_prefers1080PlusOverLegacyO1Mirrors() {
        com.hoathinh3d.donghua.data.source.SourceHealthTracker.clear()
        val oldEpHtml = """
            <div id="list_sv">
                <a class="btn btn3dsv" id="sv_LINK4" name="LINK4" data-src="https://scontent-sin2-3-xx.streamrpt2.site/o1/v/t2/f2/m366/a.m3u8">1080-</a>
                <a class="btn btn3dsv" id="sv_LINK2" name="LINK2" data-src="https://scontent-sin2-10-xx.streamrpt2.site/play-fb-v4/play/1">HD</a>
                <a class="btn btn3dsv" id="sv_LINK3" name="LINK3" data-src="https://scontent-sin2-4-xx.streamrpt2.site/embed/abc">1080+</a>
                <a class="btn btn3dsv" id="sv_LINK5" name="LINK5" data-src="https://scontent-sin2-3-xx.streamrpt2.site/o1/v/t2/f2/m366/b.m3u8">4K</a>
            </div>
        """.trimIndent()
        val sorted = YanHh3dNowScraper.parseWatchButtons(oldEpHtml)
            .sortedBy { YanHh3dNowScraper.serverPriorityScore(it) }
        assertEquals(listOf("1080+", "HD", "4K", "1080-"), sorted.map { it.label })
    }

    @Test
    fun findPngCamouflageTsOffset_detectsOffsetBeforeMpegTsSync() {
        val fakePngLen = 941
        val buf = ByteArray(2048) { 0xFF.toByte() }
        // PNG magic
        buf[0] = 0x89.toByte()
        buf[1] = 0x50.toByte()
        buf[2] = 0x4E.toByte()
        buf[3] = 0x47.toByte()
        // Repeating MPEG-TS sync byte 0x47 every 188 bytes starting at 941 (drive/lh3 PNG camouflage)
        buf[fakePngLen] = 0x47.toByte()
        buf[fakePngLen + 188] = 0x47.toByte()
        buf[fakePngLen + 376] = 0x47.toByte()

        assertTrue(HlsCacheProvider.isCamouflagedImageHeader(buf, buf.size))
        assertEquals(941, HlsCacheProvider.findPngCamouflageTsOffset(buf, buf.size))
    }

    @Test
    fun parseRealtimeRankingHtml_extractsTop10RealtimeFromPrimarySource() {
        val sb = StringBuilder()
        sb.append("""<section class="block_area block_area_sidebar block_area-realtime"><div id="top-viewed-day"><ul class="ulclear">""")
        for (i in 1..12) {
            sb.append(
                """
                <li class="item-top">
                    <div class="film-number"><span>$i</span></div>
                    <div class="film-poster"><a href="https://yanhh3d.now/phim-$i"><img data-src="https://yanhh3d.now/storage/movies/p$i.jpg" alt="Phim $i"></a></div>
                    <div class="film-detail">
                        <h3 class="film-name"><a href="https://yanhh3d.now/phim-$i" title="Phim Hot $i">Phim Hot $i</a></h3>
                        <div class="fd-infor"><span class="fdi-item">${100 + i}/180 [4K]</span></div>
                    </div>
                </li>
                """.trimIndent()
            )
        }
        sb.append("</ul></div></section>")

        val top10 = YanHh3dNowScraper.parseRealtimeRankingHtml(sb.toString())
        assertEquals(10, top10.size)
        assertEquals("phim-1", top10[0].slug)
        assertEquals("Phim Hot 1", top10[0].title)
        assertEquals(101, top10[0].latestEp)
        assertEquals("BXH #1", top10[0].views)
        assertEquals("phim-10", top10[9].slug)
        assertEquals("BXH #10", top10[9].views)
        assertTrue(top10[0].viewsNum > top10[9].viewsNum)
    }

    @Test
    fun parseCategoriesFromHtml_exposesCoreTopicsAndSyncsWebLinks() {
        val nfdMoiCapNhat = java.text.Normalizer.normalize("Mới Cập Nhật", java.text.Normalizer.Form.NFD)
        val navHtml = """
            <nav>
              <a href="https://yanhh3d.now/moi-cap-nhat">$nfdMoiCapNhat</a>
              <a href="https://yanhh3d.now/moi-cap-nhat?page=2">Xem thêm</a>
              <a href="https://yanhh3d.now/hoat-hinh-3d">Hoạt Hình 3D</a>
              <a href="https://yanhh3d.now/phim-le">Phim Lẻ | OVA</a>
              <a href="https://yanhh3d.now/the-loai/tien-hiep">Tiên Hiệp</a>
              <a href="https://yanhh3d.now/the-loai/kiem-hiep">Kiếm Hiệp</a>
            </nav>
        """.trimIndent()
        val cats = YanHh3dNowScraper.parseCategoriesFromHtml(navHtml)
        assertEquals("Thể loại phim", cats.first().label)
        val ids = cats.map { it.id }
        assertTrue(ids.contains("Phim Hot"))
        assertTrue(ids.contains("Phim Chiếu Rạp"))
        assertTrue(ids.contains("Phim Lẻ"))
        assertTrue(ids.contains("Phim Bộ"))
        assertTrue(ids.contains("Phim Hoạt Hình"))
        assertTrue(ids.contains("Phim Hành Động"))
        assertTrue(ids.contains("Tình Cảm"))
        assertTrue(ids.contains("Tiên Hiệp"))
        assertFalse(cats.any { it.label.equals("Xem thêm", ignoreCase = true) })
        assertFalse(cats.drop(1).any { it.sourceSlug == "moi-cap-nhat" })
    }

    @Test
    fun resolveButtonsForTab_skipsTrailerEpisodeAndKeepsDirectThuyetMinhServers() = runBlocking {
        val watchHtmlWithTrailerAtEnd = """
            <div id="list_sv">
                <a class="btn btn3dsv" id="sv_LINK1" name="LINK1" data-src="https://scontent.streamrpt1.site/o2/v/vs1.m3u8">1080</a>
                <a class="btn btn3dsv" id="sv_LINK5" name="LINK5" data-src="https://scontent.streamrpt1.site/o2/v/vs4k.m3u8">4K</a>
            </div>
            <div id="detail-ss-list">
                <ul class="nav nav-tabs pre-tabs sever-ep">
                    <li class="nav-item"><a href="#top-comment" class="nav-link">Thuyết Minh</a></li>
                    <li class="nav-item"><a href="#new-comment" class="nav-link">Vietsub</a></li>
                </ul>
                <div id="comment-widget">
                    <div id="top-comment" class="tab-pane active">
                        <a class="ssl-item ep-item" href="https://yanhh3d.now/tien-nghich/tap-168" title="168">168</a>
                        <a class="ssl-item ep-item" href="https://yanhh3d.now/tien-nghich/tap-169" title="169 TL">169 TL</a>
                    </div>
                    <div id="new-comment" class="tab-pane">
                        <a class="ssl-item ep-item" href="https://yanhh3d.now/sever2/tien-nghich/tap-168" title="168">168</a>
                    </div>
                </div>
            </div>
        """.trimIndent()

        val tabs = YanHh3dNowScraper.parseWatchPageEpisodes(watchHtmlWithTrailerAtEnd)
        val tmTab = tabs[0]
        assertEquals("Thuyết Minh", tmTab.audioLabel)
        assertFalse(YanHh3dNowScraper.isTrailerEpisode(tmTab.episodes[0]))
        assertTrue(YanHh3dNowScraper.isTrailerEpisode(tmTab.episodes[1]))

        val tmButtons = YanHh3dNowScraper.resolveButtonsForTab(
            tab = tmTab,
            primarySampleUrl = "https://yanhh3d.now/sever2/tien-nghich/tap-168",
            primaryBtns = YanHh3dNowScraper.parseWatchButtons(watchHtmlWithTrailerAtEnd)
        ) { epUrl ->
            when (epUrl) {
                "https://yanhh3d.now/tien-nghich/tap-169" -> """
                    <div id="list_sv">
                        <a class="btn btn3dsv" id="sv_Trailer" name="Trailer" data-src="https://www.facebook.com/plugins/video.php?href=123">Trailer</a>
                    </div>
                """.trimIndent()
                "https://yanhh3d.now/tien-nghich/tap-168" -> """
                    <div id="list_sv">
                        <a class="btn btn3dsv" id="sv_LINK1" name="LINK1" data-src="https://scontent.streamrpt1.site/o2/v/tm1080.m3u8">1080</a>
                        <a class="btn btn3dsv" id="sv_LINK5" name="LINK5" data-src="https://scontent.streamrpt1.site/o2/v/tm4k.m3u8">4K</a>
                    </div>
                """.trimIndent()
                else -> ""
            }
        }

        assertEquals(2, tmButtons.size)
        assertEquals("4K", tmButtons[0].label)
        assertTrue(tmButtons[0].dataSrc.contains("tm4k.m3u8"))
        assertEquals("1080", tmButtons[1].label)
    }

    @Test
    fun isStreamRptHost_supportsStreamrpt1AndStreamrpt2MirrorsAndHeaders() {
        assertTrue(YanHh3dNowScraper.isStreamRptHost("https://scontent-sin2-9-xx.streamrpt2.site/o2/v/t2/f2/m366/abc.m3u8"))
        assertTrue(YanHh3dNowScraper.isStreamRptHost("https://scontent.streamrpt1.site/play-fb-v8/play/123"))
        assertFalse(YanHh3dNowScraper.isStreamRptHost("https://embed.streamc.xyz/v/123"))

        val headers = com.hoathinh3d.donghua.data.source.YanHh3dNowSourceProvider.buildStreamHeaders(
            streamUrl = "https://scontent-sin2-9-xx.streamrpt2.site/o2/v/abc.m3u8/stream-plain?t=1",
            refererUrl = "https://yanhh3d.you/nhat-tram-thuong-khung/tap-20"
        )
        assertEquals("https://scontent-sin2-9-xx.streamrpt2.site/", headers["Referer"])
        assertEquals("https://scontent-sin2-9-xx.streamrpt2.site", headers["Origin"])
    }
}
