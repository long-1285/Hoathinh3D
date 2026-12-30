package com.hoathinh3d.donghua

import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.player.AspectMode
import com.hoathinh3d.donghua.player.PlayerUtils
import com.hoathinh3d.donghua.player.SubtitleOffsetHelper
import com.hoathinh3d.donghua.player.ZeroDelaySeekCoalescer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerHelpersTest {

    @Test
    fun aspectMode_cyclesAndParsesSafely() {
        assertEquals(AspectMode.FIT, AspectMode.fromWire("unknown"))
        assertEquals(AspectMode.COVER, AspectMode.FIT.next())
        assertEquals(AspectMode.STRETCH, AspectMode.COVER.next())
        assertEquals(AspectMode.RATIO_4_3, AspectMode.STRETCH.next())
        assertEquals(AspectMode.FIT, AspectMode.RATIO_4_3.next())
        assertEquals(2160, PlayerUtils.maxHeightForQualityPreset("4K"))
        assertEquals(1440, PlayerUtils.maxHeightForQualityPreset("2K"))
        assertEquals(1080, PlayerUtils.maxHeightForQualityPreset("1080"))
        assertEquals(2160, PlayerUtils.maxHeightForQualityPreset("4K 60FPS"))
        assertEquals(1440, PlayerUtils.maxHeightForQualityPreset("2K HDR"))
        assertEquals(1080, PlayerUtils.maxHeightForQualityPreset("1080p Pro"))
        assertEquals(null, PlayerUtils.maxHeightForQualityPreset("Auto"))
        assertEquals(null, PlayerUtils.maxHeightForQualityPreset("Nguồn tốt nhất"))
        assertTrue(PlayerUtils.isBestQualityPreset("Nguồn tốt nhất"))
        assertEquals("Tốt nhất", PlayerUtils.quickQualityBadgeLabel("Nguồn tốt nhất"))
        assertEquals("Auto", PlayerUtils.quickQualityBadgeLabel("Auto"))
        assertEquals("4K", PlayerUtils.quickQualityBadgeLabel("4K"))
        assertEquals("2K", PlayerUtils.quickQualityBadgeLabel("2K"))
        assertEquals("1080p", PlayerUtils.quickQualityBadgeLabel("1080"))
        assertEquals("1080", PlayerUtils.normalizeQualityPreset("1080p Pro"))
        assertEquals("2K", PlayerUtils.normalizeQualityPreset("2K HDR"))
        assertEquals("4K", PlayerUtils.normalizeQualityPreset("4K 60FPS"))
        assertEquals("Auto", PlayerUtils.normalizeQualityPreset("Nguồn tốt nhất"))
        assertEquals("1080", PlayerUtils.normalizeQualityPreset("unknown"))
    }

    @Test
    fun episodeNumberAndIndexMapping_matchesCorrectly() {
        val eps = listOf(
            EpisodeItem("Tập 01", "tap-01"),
            EpisodeItem("Tập 02", "tap-02"),
            EpisodeItem("Tập 10", "tap-10"),
            EpisodeItem("Tập 21-25", "tap-21-25")
        )
        assertEquals(10, PlayerUtils.extractEpisodeNumber(eps[2], 2))
        assertEquals(2, PlayerUtils.findEpisodeIdxByNumber(eps, 10))
        assertEquals(3, PlayerUtils.findEpisodeIdxByNumber(eps, 23))
        assertEquals("01:25", PlayerUtils.formatPlayerTime(85))
        assertEquals("1:01:05", PlayerUtils.formatPlayerTime(3665))
        assertEquals("https://embed.test/v?id=1&autoplay=1", PlayerUtils.appendAutoplayParam("https://embed.test/v?id=1"))
    }

    @Test
    fun zeroDelaySeekCoalescer_firesFirstPressImmediately() {
        var clock = 1000L
        val committed = mutableListOf<Long>()
        val previews = mutableListOf<Pair<Long, Long>>()
        val coalescer = ZeroDelaySeekCoalescer(
            rapidWindowMs = 150L,
            coalesceDelayMs = 100L,
            clockMs = { clock },
            onPreview = { target, delta -> previews.add(target to delta) },
            onCommitSeek = { target -> committed.add(target) }
        )

        // First press at t=1000ms must commit immediately (0ms delay)
        coalescer.seekBy(10_000L, 20_000L, 120_000L)
        assertEquals(listOf(30_000L), committed)
        assertEquals(listOf(30_000L to 10_000L), previews)

        // Rapid second press at t=1080ms (<= 150ms) should preview immediately and defer commit
        clock = 1080L
        coalescer.seekBy(10_000L, 30_000L, 120_000L)
        assertEquals(1, committed.size) // Still 1 until coalesce timer fires
        assertEquals(40_000L to 20_000L, previews.last())
        coalescer.release()
    }

    @Test
    fun zeroDelaySeekCoalescer_rapidSecondPressAccumulatesEvenIfCurrentPosNotAdvancedYet() {
        var clock = 1000L
        val committed = mutableListOf<Long>()
        val previews = mutableListOf<Pair<Long, Long>>()
        val coalescer = ZeroDelaySeekCoalescer(
            rapidWindowMs = 150L,
            coalesceDelayMs = 100L,
            clockMs = { clock },
            onPreview = { target, delta -> previews.add(target to delta) },
            onCommitSeek = { target -> committed.add(target) }
        )

        coalescer.seekBy(10_000L, 20_000L, 120_000L)
        clock = 1080L
        // Even if ExoPlayer still reports currentPosMs = 20_000L before frame settles, rapid second tap must advance to 40_000L
        coalescer.seekBy(10_000L, 20_000L, 120_000L)
        assertEquals(1, committed.size)
        assertEquals(40_000L to 20_000L, previews.last())
        coalescer.release()
    }

    @Test
    fun subtitleOffsetHelper_shiftsSrtAndVttAndClampsAtZero() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,250
            Xin chào tu tiên giới
        """.trimIndent()

        val plus500 = SubtitleOffsetHelper.shiftSrtOrVtt(srt, 500L)
        assertTrue(plus500.contains("00:00:01,500 --> 00:00:03,750"))

        val minus1500 = SubtitleOffsetHelper.shiftSrtOrVtt(srt, -1500L)
        assertTrue(minus1500.contains("00:00:00,000 --> 00:00:01,750"))

        val vtt = """
            WEBVTT

            00:02:10.100 --> 00:02:14.900
            Kiếm Khí Tung Hoành
        """.trimIndent()
        val vttShifted = SubtitleOffsetHelper.shiftSrtOrVtt(vtt, 1200L)
        assertTrue(vttShifted.contains("00:02:11.300 --> 00:02:16.100"))
    }

    @Test
    fun bufferedAheadAndSpeedFormatting_workAccurately() {
        assertTrue(PlayerUtils.SPEED_OPTIONS.contains(0.25f))
        assertEquals("0.25x", PlayerUtils.formatSpeedChip(0.25f))
        assertEquals("1x", PlayerUtils.formatSpeedChip(1.0f))
        assertEquals("1.5x", PlayerUtils.formatSpeedChip(1.5f))

        assertEquals(0L, PlayerUtils.computeBufferedAheadSec(10_000L, 10_000L))
        assertEquals(0L, PlayerUtils.computeBufferedAheadSec(15_000L, 5_000L))
        assertEquals(25L, PlayerUtils.computeBufferedAheadSec(10_000L, 35_400L))
    }

    @Test
    fun deviceProfileResolver_capsMaxVideoHeightForMiTv4LowRam1080p() {
        // MiTV4: 1.6 GB RAM (~1600 MB), 1080p display -> capped at 1080p even when preset is 4K (2160)
        assertEquals(
            1080,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.capMaxVideoHeightForDevice(2160, 1600L, 1080)
        )
        assertEquals(
            720,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.capMaxVideoHeightForDevice(720, 1600L, 1080)
        )
        // High-RAM 4K TV -> keeps 2160p
        assertEquals(
            2160,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.capMaxVideoHeightForDevice(2160, 4096L, 2160)
        )
        // Projector/TV with 1080p hardware decoder limit even with high RAM -> capped at 1080p
        assertEquals(
            1080,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.capMaxVideoHeightForDevice(2160, 4096L, 2160, 1080)
        )
        assertTrue(com.hoathinh3d.donghua.core.DeviceProfileResolver.isUltraLowRamMb(1600L))
        assertTrue(!com.hoathinh3d.donghua.core.DeviceProfileResolver.isUltraLowRamMb(3072L))
    }

    @Test
    fun hlsPlaylistAdFilter_stripsDiscontinuityAdBlocksAndKeepsMovie() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:6.0,
            https://ads.adcenter.cx/ads/preroll_01.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:10.0,
            https://cdn.movie.test/ep1/seg_001.ts
            #EXTINF:10.0,
            https://cdn.movie.test/ep1/seg_002.ts
            #EXTINF:80.0,
            https://cdn.movie.test/ep1/seg_003.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:12.0,
            https://track.casino-promo.test/midroll_01.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:20.0,
            https://cdn.movie.test/ep1/seg_004.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val (cleaned, removedCount) = com.hoathinh3d.donghua.player.HlsPlaylistAdFilter.stripAdSegments(
            m3u8,
            "https://cdn.movie.test/ep1/index.m3u8"
        )
        assertEquals(2, removedCount)
        assertTrue(!cleaned.contains("adcenter.cx"))
        assertTrue(!cleaned.contains("casino-promo.test"))
        assertTrue(cleaned.contains("seg_001.ts"))
        assertTrue(cleaned.contains("seg_004.ts"))
    }

    @Test
    fun formatContinueMeta_formatsExactMinuteSecondAndPercent() {
        assertEquals("Tập 49 • 02:22 (14%)", PlayerUtils.formatContinueMeta(49, 142.8, 14))
        assertEquals("Tập 180 • 00:08 (1%)", PlayerUtils.formatContinueMeta(180, 8.0, 1))
        assertEquals("Tập 1 • 0%", PlayerUtils.formatContinueMeta(1, 0.0, 0))
    }

    @Test
    fun storyboardParser_parsesVttAndXywh_andFindsCueAndFormatsDelta() {
        val sampleVtt = """
            WEBVTT

            00:00.000 --> 00:05.000
            sprite_0.jpg#xywh=0,0,160,90

            00:05.000 --> 00:12.500
            https://cdn.example.com/sprite_1.jpg#xywh=160,90,160,90
        """.trimIndent()
        val cues = com.hoathinh3d.donghua.player.StoryboardParser.parseVtt(sampleVtt, "https://cdn.example.com/thumbs/list.vtt")
        assertEquals(2, cues.size)
        assertEquals("https://cdn.example.com/thumbs/sprite_0.jpg", cues[0].imageUrl)
        assertEquals(0, cues[0].x)
        assertEquals(160, cues[0].w)
        assertEquals(90, cues[0].h)
        assertEquals(160, cues[1].x)
        assertEquals(90, cues[1].y)

        assertEquals(cues[0], com.hoathinh3d.donghua.player.StoryboardParser.findCueAt(cues, 2_500L))
        assertEquals(cues[1], com.hoathinh3d.donghua.player.StoryboardParser.findCueAt(cues, 5_000L))
        assertEquals(null, com.hoathinh3d.donghua.player.StoryboardParser.findCueAt(cues, 15_000L))

        assertEquals("+15s", PlayerUtils.formatSeekDelta(15_000L))
        assertEquals("-10s", PlayerUtils.formatSeekDelta(-10_000L))
        assertEquals("+01:25", PlayerUtils.formatSeekDelta(85_000L))
        assertEquals("0s", PlayerUtils.formatSeekDelta(0L))
    }

    @Test
    fun descendingEpisodeSortAndDeviceSpans_matchNewestFirstAnd3ColMobile() {
        val eps = (1..120).map { EpisodeItem("Tập $it", "tap-$it") }
        val descIndices = PlayerUtils.descendingEpisodeDisplayIndices(eps, eps.size)
        assertEquals(119, descIndices.first())
        assertEquals(0, descIndices.last())

        val ranges = PlayerUtils.buildDescendingEpisodeRanges(descIndices, eps, 50)
        assertEquals(3, ranges.size)
        assertEquals("Tập 120 - 71", ranges[0].label)
        assertEquals("Tập 70 - 21", ranges[1].label)
        assertEquals("Tập 20 - 1", ranges[2].label)

        val fallbackDesc = PlayerUtils.descendingEpisodeDisplayIndices(emptyList(), 5)
        assertEquals(listOf(4, 3, 2, 1, 0), fallbackDesc)

        assertEquals(
            3,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.gridSpanCount(
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.MOBILE
            )
        )
        assertEquals(
            4,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.gridSpanCount(
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.TABLET
            )
        )
        assertEquals(
            5,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.gridSpanCount(
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.TV
            )
        )
    }

    @Test
    fun formatShareText_handlesMovieAndEpisodeCleanly() {
        assertEquals(
            "Xem hoạt hình 3D \"Tiên Nghịch\" trên HoatHinh3D Universal!",
            PlayerUtils.formatShareText("  Tiên Nghịch  ")
        )
        assertEquals(
            "Đang xem \"Đấu Phá Thương Khung\" - Tập 120 trên HoatHinh3D Universal!",
            PlayerUtils.formatShareText("Đấu Phá Thương Khung", "Tập 120")
        )
        assertEquals(
            "Xem hoạt hình 3D \"Hoạt Hình 3D\" trên HoatHinh3D Universal!",
            PlayerUtils.formatShareText("   ", "")
        )
    }

    @Test
    fun relativeDayLabel_nextUnwatched_and_pickRandomMovie_workCorrectly() {
        val now = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.NOVEMBER, 28, 12, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val today = now - 3_600_000L
        val yesterday = now - 24L * 3_600_000L
        val older = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.NOVEMBER, 15, 20, 0, 0)
        }.timeInMillis
        assertEquals("Hôm nay", PlayerUtils.formatRelativeDayLabel(today, now))
        assertEquals("Hôm qua", PlayerUtils.formatRelativeDayLabel(yesterday, now))
        assertEquals("15/11", PlayerUtils.formatRelativeDayLabel(older, now))

        val eps = (1..5).map { EpisodeItem("Tập $it", "tap-$it") }
        assertEquals(3, PlayerUtils.nextUnwatchedEpisodeNumber(eps, setOf(1, 2, 5)))
        assertEquals(null, PlayerUtils.nextUnwatchedEpisodeNumber(eps, setOf(1, 2, 3, 4, 5)))

        val movies = (1..3).map {
            com.hoathinh3d.donghua.data.model.DonghuaMovie(
                id = "m$it", title = "Phim $it", originalTitle = "O$it",
                studio = "S", latestEp = 10, totalEp = 10, rating = 9.5,
                views = "1M", viewsNum = 1.0, quality = "1080p",
                audioModes = listOf("Thuyết Minh"), sources = listOf("YanHH3DNow"),
                genres = listOf("Tu Tiên"), scheduleDay = "Thứ 2", scheduleTime = "10:00", poster = ""
            )
        }
        val picked = PlayerUtils.pickRandomMovie(movies, excludeId = "m1", seedMs = 12345L)
        assertTrue(picked != null && picked.id != "m1")
    }

    @Test
    fun isLightColor_distinguishesDarkGoldAndPearlIndigoAccents() {
        // Dark theme Sunset Gold (#E2AE58) is bright -> dark text needed
        assertTrue(PlayerUtils.isLightColor(0xFFE2AE58.toInt()))
        // Pearl Light theme Indigo (#5C6BC0) is dark -> white text needed
        assertFalse(PlayerUtils.isLightColor(0xFF5C6BC0.toInt()))
        assertTrue(PlayerUtils.isLightColor(0xFFFFFFFF.toInt()))
        assertFalse(PlayerUtils.isLightColor(0xFF000000.toInt()))
    }

    @Test
    fun shouldTriggerOutroCountdown_and_ultraLowRam4kCap_workSafely() {
        // Ultra-Low RAM (1600 MB) vẫn khóa trần 1080p ngay cả khi màn hình báo 2160p & preset để null (Best/Auto)
        assertEquals(
            1080,
            com.hoathinh3d.donghua.core.DeviceProfileResolver.capMaxVideoHeightForDevice(null, 1600L, 2160)
        )

        val epDurMs = 1_200_000L // 20 phút
        // Chưa tới 20s cuối -> chưa bật countdown
        assertFalse(
            PlayerUtils.shouldTriggerOutroCountdown(
                posMs = 1_150_000L,
                durMs = epDurMs,
                outroSec = 20,
                autoNextEnabled = true,
                hasNextEpisode = true,
                alreadyTriggered = false
            )
        )
        // Bước vào 20s cuối (còn 18s) -> bật countdown
        assertTrue(
            PlayerUtils.shouldTriggerOutroCountdown(
                posMs = 1_182_000L,
                durMs = epDurMs,
                outroSec = 20,
                autoNextEnabled = true,
                hasNextEpisode = true,
                alreadyTriggered = false
            )
        )
        // Tập ngắn < 90s (trailer/preview) -> không bật nhầm
        assertFalse(
            PlayerUtils.shouldTriggerOutroCountdown(
                posMs = 50_000L,
                durMs = 60_000L,
                outroSec = 20,
                autoNextEnabled = true,
                hasNextEpisode = true,
                alreadyTriggered = false
            )
        )
        // Khi outroSec == 0 hoặc đã kích hoạt trước đó -> không bật
        assertFalse(
            PlayerUtils.shouldTriggerOutroCountdown(1_185_000L, epDurMs, 0, true, true, false)
        )
        assertFalse(
            PlayerUtils.shouldTriggerOutroCountdown(1_185_000L, epDurMs, 20, true, true, true)
        )
    }

    @Test
    fun smartLoadErrorHandlingPolicy_failsFastOnPermanentHttpErrors() {
        val policy = com.hoathinh3d.donghua.player.SmartLoadErrorHandlingPolicy(2, maxRetryDelayMs = 1_200L)
        assertEquals(2, policy.getMinimumLoadableRetryCount(androidx.media3.common.C.DATA_TYPE_MEDIA))

        listOf(400, 401, 403, 404, 405, 410, 451).forEach { code ->
            assertTrue(
                "HTTP $code should fail fast",
                com.hoathinh3d.donghua.player.SmartLoadErrorHandlingPolicy.shouldFailFastForHttpCode(code)
            )
        }
        assertFalse(com.hoathinh3d.donghua.player.SmartLoadErrorHandlingPolicy.shouldFailFastForHttpCode(502))
        assertFalse(com.hoathinh3d.donghua.player.SmartLoadErrorHandlingPolicy.shouldFailFastForHttpCode(503))

        assertEquals(1_200L, policy.clampRetryDelay(4_000L))
        assertEquals(800L, policy.clampRetryDelay(800L))
        assertEquals(androidx.media3.common.C.TIME_UNSET, policy.clampRetryDelay(androidx.media3.common.C.TIME_UNSET))

        assertFalse(com.hoathinh3d.donghua.player.SmartLoadErrorHandlingPolicy.isPermanentFailure(java.io.IOException("Timeout")))
        assertFalse(com.hoathinh3d.donghua.player.SmartLoadErrorHandlingPolicy.isPermanentFailure(null))
    }

    @Test
    fun computeRemoteSeekStepSec_scalesSmoothlyOnHoldAndCapsForShortClips() {
        val twentyMinMs = 20L * 60_000L
        // Nhấn đơn & giữ ngắn giữ nguyên bước 10s
        assertEquals(10, PlayerUtils.computeRemoteSeekStepSec(10, repeatCount = 0, durationMs = twentyMinMs))
        assertEquals(10, PlayerUtils.computeRemoteSeekStepSec(10, repeatCount = 3, durationMs = twentyMinMs))
        // Giữ phím tăng tốc dần 2x -> 3x -> 4x để kéo thanh thời lượng nhanh trên MiTV4
        assertEquals(20, PlayerUtils.computeRemoteSeekStepSec(10, repeatCount = 4, durationMs = twentyMinMs))
        assertEquals(30, PlayerUtils.computeRemoteSeekStepSec(10, repeatCount = 8, durationMs = twentyMinMs))
        assertEquals(40, PlayerUtils.computeRemoteSeekStepSec(10, repeatCount = 14, durationMs = twentyMinMs))
        // Clip ngắn 2 phút (120s -> trần 10s) không bị trượt lố
        assertEquals(10, PlayerUtils.computeRemoteSeekStepSec(10, repeatCount = 20, durationMs = 120_000L))
        // Thời lượng chưa biết (0ms) vẫn giữ tăng tốc chuẩn và ép tối thiểu base >= 5s
        assertEquals(10, PlayerUtils.computeRemoteSeekStepSec(2, repeatCount = 5, durationMs = 0L))
    }
}
