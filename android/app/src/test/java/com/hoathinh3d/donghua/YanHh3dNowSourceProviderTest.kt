package com.hoathinh3d.donghua

import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.source.HtmlStreamExtractor
import com.hoathinh3d.donghua.data.source.VideoStream
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dNowSourceProvider
import com.hoathinh3d.donghua.player.ExoPlayerStreamHelper
import com.hoathinh3d.donghua.player.HeadlessWebViewSniffer
import com.hoathinh3d.donghua.player.HlsCacheProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YanHh3dNowSourceProviderTest {

    @Test
    fun parseSpotlightAndAjaxSuggest_extractsValidItems() {
        val homeHtml = """
            <div id="trending-home">
                <div class="swiper-wrapper custom-slide">
                    <div class="flw-item swiper-slide">
                        <div class="film-poster">
                            <div class="tick tick-rate">169/180 [4K]</div>
                            <div class="tick ltr"><h4>Tiên Nghịch</h4></div>
                            <img data-src="https://yanhh3d.now/storage/movies/tien-nghich.png" alt="Tiên Nghịch" />
                            <a href="https://yanhh3d.now/tien-nghich" class="film-poster-ahref" title="Tiên Nghịch"></a>
                        </div>
                    </div>
                </div>
            </div>
        """.trimIndent()
        val spotlight = YanHh3dNowScraper.parseSpotlightHtml(homeHtml)
        assertEquals(1, spotlight.size)
        val item = YanHh3dNowSourceProvider.toMovieItem(spotlight[0], yearHint = 2023)
        assertEquals("tien-nghich", item.slug)
        assertEquals(169, item.latestEpisode)
        assertEquals(180, item.totalEpisodes)
        assertEquals(2023, item.year)
        assertEquals(YanHh3dNowSourceProvider.SOURCE_ID, item.sourceId)

        val ajaxJson = """
            {
              "code": 1,
              "message": "",
              "data": "<ul class=\"limit-search\"><li><a title=\"Luyện Khí Mười Vạn Năm\" href=\"https://yanhh3d.now/luyen-khi-10-van-nam-thuyet-minh\"><img src=\"https://yanhh3d.now/storage/movies/lk.jpg\" alt=\"Luyện Khí Mười Vạn Năm\" /></a></li></ul>"
            }
        """.trimIndent()
        val suggested = YanHh3dNowScraper.parseAjaxSearchSuggestJson(ajaxJson)
        assertEquals(1, suggested.size)
        assertEquals("luyen-khi-10-van-nam-thuyet-minh", suggested[0].slug)
        assertEquals("Luyện Khí Mười Vạn Năm", suggested[0].title)
    }

    @Test
    fun parseDetailMetadata_extractsFullMetadataFromAniscInfo() {
        val detailHtml = """
            <html>
            <head>
              <meta property="og:image" content="https://yanhh3d.now/storage/movies/lk.jpg" />
            </head>
            <body>
              <div class="anisc-detail">
                <h1 class="film-name" data-jname="Lian Qi Shi Wan Nian">Luyện Khí Mười Vạn Năm</h1>
                <div class="film-description"><div class="text">Từ Dương bế quan mười vạn năm.</div></div>
                <div class="anisc-info">
                  <div class="item"><span class="item-head">Thời lượng:</span> <span class="name">398/420</span></div>
                  <div class="item"><span class="item-head">Trạng thái:</span> <span class="name">Đang Chiếu</span></div>
                  <div class="item"><span class="item-head">Thể loại:</span> <a href="/the-loai/cn-animation">CN Animation</a> <a href="/the-loai/tien-hiep">Tiên Hiệp</a></div>
                  <div class="item"><span class="item-head">Năm:</span> <span class="name">2023</span></div>
                </div>
              </div>
            </body>
            </html>
        """.trimIndent()

        val meta = YanHh3dNowScraper.parseDetailMetadata(detailHtml)
        assertEquals("Luyện Khí Mười Vạn Năm", meta.title)
        assertEquals("Lian Qi Shi Wan Nian", meta.originTitle)
        assertEquals("Từ Dương bế quan mười vạn năm.", meta.description)
        assertEquals("Đang Chiếu", meta.status)
        assertEquals(398, meta.latestEp)
        assertEquals(420, meta.totalEp)
        assertEquals(2023, meta.year)
        assertTrue(meta.genres.contains("Tiên Hiệp"))
        assertTrue(meta.countries.contains("Trung Quốc"))
        assertEquals("https://yanhh3d.now/storage/movies/lk.jpg", meta.posterUrl)
    }

    @Test
    fun searchEncodingHeadersExtractorAndExoPlayerFactory_workCleanly() {
        assertEquals("ti%C3%AAn+ngh%E1%BB%8Bch", YanHh3dNowSourceProvider.encodeUrlParam("tiên nghịch"))

        val headers = YanHh3dNowSourceProvider.buildStreamHeaders(
            streamUrl = "https://scontent-sin2-9-xx.streamrpt1.site/o2/v/test.m3u8/stream-plain?t=1",
            refererUrl = "https://yanhh3d.now/tien-nghich/tap-1"
        )
        assertEquals("https://scontent-sin2-9-xx.streamrpt1.site/", headers["Referer"])
        assertEquals("https://scontent-sin2-9-xx.streamrpt1.site", headers["Origin"])
        assertEquals(YanHh3dNowSourceProvider.MOBILE_UA, headers["User-Agent"])

        val embedHtml = """
            <script>
              const playerOptions = {
                subtitles: [{ file: "https://cdn.example.com/sub/vi.vtt", label: "Tiếng Việt" }],
                thumb: "https://cdn.example.com/thumb/sprite.vtt",
                signedMasterUrl: "https://cdn.example.com/stream/abc/master.m3u8?expires=123"
              };
            </script>
        """.trimIndent()
        val extracted = HtmlStreamExtractor.extractStreamFromEmbedHtml(embedHtml, "https://cdn.example.com/embed/abc")
        assertNotNull(extracted)
        assertEquals("https://cdn.example.com/stream/abc/master.m3u8?expires=123", extracted!!.streamUrl)
        assertEquals("https://cdn.example.com/sub/vi.vtt", extracted.subtitleUrl)
        assertEquals("https://cdn.example.com/thumb/sprite.vtt", extracted.storyboardUrl)

        val sniffHeaders = HeadlessWebViewSniffer.buildStreamHeaders(
            targetUrl = "https://m.defifa.com/file/abc/seg-1.png",
            refererUrl = "https://scontent-sin2-9-xx.streamrpt1.site/"
        )
        HlsCacheProvider.registerStreamHeaders("https://m.defifa.com/file/abc/master.m3u8", sniffHeaders)
        val resolvedCdn = HlsCacheProvider.resolveHeadersForUrl("https://m.defifa.com/file/abc/seg-1.png")
        assertEquals("https://scontent-sin2-9-xx.streamrpt1.site/", resolvedCdn["Referer"])

        val vs = VideoStream(
            streamUrl = "https://scontent-sin2-9-xx.streamrpt1.site/o2/v/test.m3u8/stream-plain?t=1",
            headers = headers
        )
        assertNotNull(ExoPlayerStreamHelper.createHttpDataSourceFactory(vs))

        assertTrue(InitialData.DEFAULT_BUILT_IN_SOURCES.any { it.id == "YanHH3DNow" && it.url == "https://yanhh3d.you" })
        assertFalse(InitialData.DEFAULT_BUILT_IN_SOURCES.any { it.id == "VSMov" || it.url.contains("vsmov.com", true) })
        assertTrue(YanHh3dNowScraper.isYanNowUrl("https://yanhh3d.you/tien-nghich"))
        assertTrue(YanHh3dNowScraper.isYanNowUrl("https://yanhh3d.now/tien-nghich"))
        assertEquals(
            "https://yanhh3d.you/tien-nghich/tap-1",
            YanHh3dNowScraper.migrateLegacyDomainUrl("https://yanhh3d.now/tien-nghich/tap-1")
        )
    }
}
