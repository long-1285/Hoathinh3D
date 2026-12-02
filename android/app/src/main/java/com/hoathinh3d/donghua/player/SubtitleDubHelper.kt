package com.hoathinh3d.donghua.player

import java.util.Locale

data class DubCue(
    val id: Int,
    val startMs: Long,
    val endMs: Long,
    val sourceText: String,
    val translatedText: String? = null,
    val audioUrl: String? = null
)

object SubtitleDubHelper {
    private val TIMESTAMP_LINE_REGEX = Regex(
        """(\d{1,2}:)?\d{2}:\d{2}[.,]\d{1,3}\s*-->\s*(\d{1,2}:)?\d{2}:\d{2}[.,]\d{1,3}"""
    )
    private val TAG_STRIP_REGEX = Regex("""<[^>]+>|\{\\[^}]+\}""")
    private val VIET_DIACRITICS_REGEX = Regex(
        """[àáảãạăằắẳẵặâầấẩẫậđèéẻẽẹêềếểễệìíỉĩịòóỏõọôồốổỗộơờớởỡợùúủũụưừứửữựỳýỷỹỵÀÁẢÃẠĂẰẮẲẴẶÂẦẤẨẪẬĐÈÉẺẼẸÊỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌÔỒỐỔỖỘƠỜỚỞỠỢÙÚỦŨỤƯỪỨỬỮỰỲÝỶỸỴ]"""
    )
    private val CJK_REGEX = Regex("""[\u4E00-\u9FFF\u3400-\u4DBF]""")

    fun parseTimestampToMs(raw: String): Long? {
        val clean = raw.trim().substringBefore(' ').replace(',', '.')
        val parts = clean.split(':')
        if (parts.size !in 2..3) return null
        return runCatching {
            val secAndMs = parts.last().split('.')
            val sec = secAndMs[0].toLong()
            val msRaw = secAndMs.getOrElse(1) { "0" }.padEnd(3, '0').take(3)
            val ms = msRaw.toLong()
            val min = parts[parts.size - 2].toLong()
            val hr = if (parts.size == 3) parts[0].toLong() else 0L
            ((hr * 3600L + min * 60L + sec) * 1000L) + ms
        }.getOrNull()
    }

    fun cleanSubtitleLine(raw: String): String {
        return raw.replace(TAG_STRIP_REGEX, " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun parseSrtOrVttCues(rawText: String): List<DubCue> {
        if (rawText.isBlank()) return emptyList()
        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<DubCue>()
        var idx = 0
        var nextId = 0

        while (idx < lines.size) {
            val line = lines[idx].trim()
            val match = TIMESTAMP_LINE_REGEX.find(line)
            if (match == null) {
                idx++
                continue
            }
            val arrowParts = match.value.split("-->")
            val startMs = parseTimestampToMs(arrowParts.getOrNull(0).orEmpty())
            val endMs = parseTimestampToMs(arrowParts.getOrNull(1).orEmpty())
            idx++
            val textLines = ArrayList<String>()
            while (idx < lines.size) {
                val content = lines[idx].trim()
                if (content.isEmpty()) break
                if (TIMESTAMP_LINE_REGEX.containsMatchIn(content)) break
                val cleaned = cleanSubtitleLine(content)
                if (cleaned.isNotEmpty()) textLines.add(cleaned)
                idx++
            }
            val merged = textLines.joinToString(" ").trim()
            if (startMs != null && endMs != null && endMs > startMs && merged.isNotEmpty()) {
                val prev = out.lastOrNull()
                if (prev == null || prev.sourceText != merged || startMs - prev.endMs > 250L) {
                    out.add(DubCue(id = nextId++, startMs = startMs, endMs = endMs, sourceText = merged))
                }
            }
        }
        return out
    }

    fun findActiveCueAt(cues: List<DubCue>, positionMs: Long, toleranceMs: Long = 160L): DubCue? =
        findCueWithNextAt(cues, positionMs, toleranceMs)?.first

    fun findCueWithNextAt(
        cues: List<DubCue>,
        positionMs: Long,
        toleranceMs: Long = 160L
    ): Pair<DubCue, DubCue?>? {
        if (cues.isEmpty() || positionMs < 0L) return null
        var lo = 0
        var hi = cues.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cue = cues[mid]
            when {
                positionMs < cue.startMs - toleranceMs -> hi = mid - 1
                positionMs > cue.endMs -> lo = mid + 1
                else -> return cue to cues.getOrNull(mid + 1)
            }
        }
        return null
    }

    fun looksVietnamese(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (CJK_REGEX.containsMatchIn(clean) && !VIET_DIACRITICS_REGEX.containsMatchIn(clean)) {
            return false
        }
        if (VIET_DIACRITICS_REGEX.containsMatchIn(clean)) return true
        val lower = " ${clean.lowercase(Locale.ROOT)} "
        return listOf(" ta ", " nguoi ", " khong ", " huynh ", " muoi ", " tap ").any { lower.contains(it) }
    }

    fun containsCjk(text: String): Boolean = CJK_REGEX.containsMatchIn(text)

    fun computeChunkStartSec(positionMs: Long, chunkDurationSec: Int = 40): Long {
        val safeSec = (positionMs / 1000L).coerceAtLeast(0L)
        val dur = chunkDurationSec.coerceAtLeast(10).toLong()
        return (safeSec / dur) * dur
    }

    fun computeSpeechRate(text: String, windowMs: Long, playbackSpeed: Float): Float {
        val cleanLen = text.trim().length.coerceAtLeast(1)
        val windowSec = (windowMs / 1000f).coerceAtLeast(0.8f)
        val estimatedSec = (cleanLen / 13.5f).coerceAtLeast(0.75f)
        val adaptive = (estimatedSec / windowSec).coerceIn(1.0f, 1.45f)
        return (adaptive * playbackSpeed.coerceIn(0.75f, 1.5f)).coerceIn(1.0f, 1.75f)
    }

    fun computeActualClipSpeechRate(actualDurationMs: Long, windowMs: Long, playbackSpeed: Float): Float {
        if (actualDurationMs <= 0L || windowMs <= 0L) return playbackSpeed.coerceIn(1.0f, 1.45f)
        val adaptive = (actualDurationMs.toFloat() / windowMs.toFloat()).coerceIn(1.0f, 1.45f)
        return (adaptive * playbackSpeed.coerceIn(0.75f, 1.5f)).coerceIn(1.0f, 1.75f)
    }

    fun computeMaxCueCutoffMs(cue: DubCue, nextCue: DubCue?, currentPosMs: Long): Long {
        val softEnd = cue.endMs + 220L
        val hardCap = if (nextCue != null && nextCue.startMs > cue.startMs) {
            minOf(softEnd, (nextCue.startMs - 60L).coerceAtLeast(cue.startMs + 500L))
        } else {
            softEnd
        }
        return (hardCap - currentPosMs).coerceAtLeast(350L)
    }

    fun normalizeWorkerBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withScheme = if (!trimmed.contains("://")) "http://$trimmed" else trimmed
        val lower = withScheme.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return ""
        return withScheme
    }

    fun resolveAudioUrl(workerBaseUrl: String, audioPathOrUrl: String): String {
        val path = audioPathOrUrl.trim()
        if (path.isEmpty()) return ""
        if (path.startsWith("http://", true) || path.startsWith("https://", true)) return path
        val base = normalizeWorkerBaseUrl(workerBaseUrl)
        if (base.isEmpty()) return ""
        return if (path.startsWith("/")) "$base$path" else "$base/$path"
    }

    fun cuesToVtt(cues: List<DubCue>, showOriginalOnSecondLine: Boolean = true): String {
        val sb = StringBuilder("WEBVTT\n\n")
        for (cue in cues) {
            val vi = cue.translatedText?.takeIf { it.isNotBlank() } ?: cue.sourceText
            sb.append(formatVttTime(cue.startMs)).append(" --> ").append(formatVttTime(cue.endMs)).append('\n')
            sb.append(vi)
            if (showOriginalOnSecondLine && !cue.translatedText.isNullOrBlank() && cue.translatedText != cue.sourceText) {
                sb.append('\n').append(cue.sourceText)
            }
            sb.append("\n\n")
        }
        return sb.toString()
    }

    private fun formatVttTime(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val hrs = clamped / 3_600_000L
        val mins = (clamped % 3_600_000L) / 60_000L
        val secs = (clamped % 60_000L) / 1_000L
        val millis = clamped % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hrs, mins, secs, millis)
    }
}
