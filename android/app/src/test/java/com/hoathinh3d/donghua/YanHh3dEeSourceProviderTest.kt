package com.hoathinh3d.donghua

import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.source.VideoStream
import com.hoathinh3d.donghua.data.source.YanHh3dEeSourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
import com.hoathinh3d.donghua.player.ExoPlayerStreamHelper
import com.hoathinh3d.donghua.player.HeadlessWebViewSniffer
import com.hoathinh3d.donghua.player.HlsCacheProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YanHh3dEeSourceProviderTest {

    @Test
    fun parseSpotlightHtml_extractsTrendingCarouselItems() {
        val homeHtml = """
            <div id="anime-trending">
                <div class="swiper-wrapper custom-slide">
                    <div class="col-lg-12-5 col-md-3 col-4 flw-item swiper-slide">
                        <div class="film-poster">
                            <div class="tick tick-rate">169/180 [4K]</div>
                            <div class="tick tick-sub">TM-VS</div>
                            <img data-src="https://yanhh3d.ee/wp-content/uploads/2025/04/Tien-Nghich.webp" alt="Tiên Nghịch" />
                            <a href="https://yanhh3d.ee/tu-tien/tien-nghich" class="film-poster-ahref" title="Tiên Nghịch"></a>
                        </div>
                        <h3 class="film-name"><a href="https://yanhh3d.ee/tu-tien/tien-nghich">Tiên Nghịch</a></h3>
                    </div>
                </div>
            </div>
        """.trimIndent()

        val spotlight = YanHh3dScraper.parseSpotlightHtml(homeHtml)
        assertEquals(1, spotlight.size)
        val item = YanHh3dEeSourceProvider.toMovieItem(spotlight[0], yearHint = 2024)
        assertEquals("tien-nghich", item.slug)
        assertEquals("Tiên Nghịch", item.title)
        assertEquals(169, item.latestEpisode)
        assertEquals(180, item.totalEpisodes)
        assertEquals(2024, item.year)
        assertEquals(YanHh3dEeSourceProvider.SOURCE_ID, item.sourceId)
    }

    @Test
    fun searchEncoding_headers_and_exoPlayerFactory_workCleanly() {
        assertEquals("ti%C3%AAn+ngh%E1%BB%8Bch", YanHh3dEeSourceProvider.encodeUrlParam("tiên nghịch"))

        val headers = YanHh3dEeSourceProvider.buildStreamHeaders(
            streamUrl = "https://cdn.example.com/hls/master.m3u8",
            refererUrl = "https://yanhh3d.ee/tu-tien/hoa-vuong/tap-1.html"
        )
        assertEquals("https://yanhh3d.ee/tu-tien/hoa-vuong/tap-1.html", headers["Referer"])
        assertEquals("https://yanhh3d.ee", headers["Origin"])
        assertEquals(YanHh3dEeSourceProvider.MOBILE_UA, headers["User-Agent"])

        val sniffHeaders = HeadlessWebViewSniffer.buildStreamHeaders(
            targetUrl = "https://cdn.example.com/seg-1.ts",
            refererUrl = "https://yanhh3d.ee/"
        )
        HlsCacheProvider.registerStreamHeaders("https://cdn.example.com/hls/master.m3u8", sniffHeaders)
        val resolved = HlsCacheProvider.resolveHeadersForUrl("https://cdn.example.com/seg-1.ts")
        assertEquals("https://yanhh3d.ee/", resolved["Referer"])

        val vs = VideoStream(
            streamUrl = "https://cdn.example.com/hls/master.m3u8",
            headers = headers
        )
        assertNotNull(ExoPlayerStreamHelper.createHttpDataSourceFactory(vs))
        assertTrue(InitialData.DEFAULT_BUILT_IN_SOURCES.any { it.id == "YanHH3D" && it.url == "https://yanhh3d.ee" })
    }
}
