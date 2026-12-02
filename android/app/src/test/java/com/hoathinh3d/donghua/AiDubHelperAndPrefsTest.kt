package com.hoathinh3d.donghua

import com.hoathinh3d.donghua.player.AiDubWorkerClient
import com.hoathinh3d.donghua.player.DubCue
import com.hoathinh3d.donghua.player.SubtitleDubHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiDubHelperAndPrefsTest {

    @Test
    fun parseSrtAndVtt_stripsTags_and_binarySearchesActiveCue() {
        val srt = """
            1
            00:00:01,500 --> 00:00:04,200
            <i>{\an8}Đạo hữu xin dừng bước!</i>

            2
            00:00:05,000 --> 00:00:08,500
            Bản tọa hôm nay phải độ kiếp!
        """.trimIndent()

        val cues = SubtitleDubHelper.parseSrtOrVttCues(srt)
        assertEquals(2, cues.size)
        assertEquals(1500L, cues[0].startMs)
        assertEquals(4200L, cues[0].endMs)
        assertEquals("Đạo hữu xin dừng bước!", cues[0].sourceText)

        assertNotNull(SubtitleDubHelper.findActiveCueAt(cues, 2000L))
        assertEquals(0, SubtitleDubHelper.findActiveCueAt(cues, 2000L)?.id)
        assertEquals(1, SubtitleDubHelper.findActiveCueAt(cues, 6500L)?.id)
        assertNull(SubtitleDubHelper.findActiveCueAt(cues, 10000L))
    }

    @Test
    fun languageDetection_chunkMath_and_workerUrlNormalization() {
        assertTrue(SubtitleDubHelper.looksVietnamese("Luyện Khí tầng chín, đột phá Trúc Cơ!"))
        assertFalse(SubtitleDubHelper.looksVietnamese("道友请留步，前面危险！"))
        assertTrue(SubtitleDubHelper.containsCjk("道友请留步"))

        assertEquals(0L, SubtitleDubHelper.computeChunkStartSec(15_000L, 40))
        assertEquals(40L, SubtitleDubHelper.computeChunkStartSec(41_500L, 40))
        assertEquals(80L, SubtitleDubHelper.computeChunkStartSec(119_900L, 40))

        val fastRate = SubtitleDubHelper.computeSpeechRate("Câu dịch tiếng Việt khá dài để đọc trong thời gian ngắn", 1400L, 1.0f)
        assertTrue(fastRate in 1.0f..1.45f)

        val clipRate = SubtitleDubHelper.computeActualClipSpeechRate(2800L, 2000L, 1.0f)
        assertEquals(1.40f, clipRate, 0.01f)
        val cappedClipRate = SubtitleDubHelper.computeActualClipSpeechRate(5000L, 2000L, 1.0f)
        assertEquals(1.45f, cappedClipRate, 0.01f)

        val cue0 = DubCue(0, 1000L, 3000L, "Câu 1")
        val cue1 = DubCue(1, 3050L, 5000L, "Câu 2")
        val cutoff = SubtitleDubHelper.computeMaxCueCutoffMs(cue0, cue1, 1000L)
        assertEquals(1990L, cutoff)
        val pair = SubtitleDubHelper.findCueWithNextAt(listOf(cue0, cue1), 1500L)
        assertEquals(0, pair?.first?.id)
        assertEquals(1, pair?.second?.id)

        assertEquals("http://192.168.1.15:8088", SubtitleDubHelper.normalizeWorkerBaseUrl("192.168.1.15:8088/"))
        assertEquals("https://dub.example.com", SubtitleDubHelper.normalizeWorkerBaseUrl("https://dub.example.com/"))
        assertEquals("", SubtitleDubHelper.normalizeWorkerBaseUrl("ftp://invalid.test"))

        assertEquals(
            "http://192.168.1.15:8088/v1/dub/audio/abc/cue_0.mp3",
            SubtitleDubHelper.resolveAudioUrl("192.168.1.15:8088", "/v1/dub/audio/abc/cue_0.mp3")
        )

        val vtt = SubtitleDubHelper.cuesToVtt(
            listOf(DubCue(0, 1000L, 3500L, "道友请留步", "Đạo hữu xin dừng bước"))
        )
        assertTrue(vtt.startsWith("WEBVTT"))
        assertTrue(vtt.contains("Đạo hữu xin dừng bước"))
    }

    @Test
    fun workerJsonParser_extractsTranslatedCuesFromFencedJson() {
        val parsed = AiDubWorkerClient.parseTranslatedJsonArray(
            """```json
            [{"id": 0, "vi": "Luyện Khí viên mãn"}, {"id": 1, "vi": "Kết Đan thành công"}]
            ```"""
        )
        assertEquals("Luyện Khí viên mãn", parsed[0])
        assertEquals("Kết Đan thành công", parsed[1])
    }
}
