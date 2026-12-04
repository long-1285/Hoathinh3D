package com.hoathinh3d.donghua.data.offline

import android.content.Context
import com.hoathinh3d.donghua.core.PrefsStore
import java.io.File
import java.net.URI

object HlsOfflineManager {

    fun buildEpisodeKey(donghuaId: String, episodeNum: Int): String = "${donghuaId}__ep_$episodeNum"

    data class MasterVariant(
        val url: String,
        val bandwidth: Int,
        val height: Int
    )

    data class ParsedM3u8(
        val isMaster: Boolean,
        val variants: List<String>,
        val masterVariants: List<MasterVariant>,
        val segments: List<String>,
        val rawLines: List<String>
    )

    fun parseM3u8Lines(text: String): ParsedM3u8 {
        val lines = text.split(Regex("\\r?\\n")).map { it.trim() }.filter { it.isNotEmpty() }
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
        val variants = mutableListOf<String>()
        val masterVariants = mutableListOf<MasterVariant>()
        val segments = mutableListOf<String>()
        var pendingBw = 0
        var pendingHeight = 0
        for (line in lines) {
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    pendingBw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                        .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    pendingHeight = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
                        .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                }
                continue
            }
            if (isMaster) {
                variants.add(line)
                masterVariants.add(MasterVariant(line, pendingBw, pendingHeight))
                pendingBw = 0
                pendingHeight = 0
            } else {
                segments.add(line)
            }
        }
        return ParsedM3u8(isMaster, variants, masterVariants, segments, lines)
    }

    fun pickBestVariant(parsed: ParsedM3u8, maxHeightCap: Int? = null): String? {
        if (parsed.masterVariants.isEmpty()) return parsed.variants.lastOrNull()
        val capped = if (maxHeightCap != null && maxHeightCap > 0) {
            parsed.masterVariants.filter { it.height <= 0 || it.height <= maxHeightCap }
                .ifEmpty { parsed.masterVariants }
        } else {
            parsed.masterVariants
        }
        return capped.maxWithOrNull(
            compareBy<MasterVariant> { it.height }.thenBy { it.bandwidth }
        )?.url ?: parsed.variants.lastOrNull()
    }

    fun resolvePlaylistUrl(baseUrl: String, entry: String): String {
        return try {
            URI(baseUrl).resolve(entry).toString()
        } catch (_: Exception) {
            entry
        }
    }

    fun removeOfflineEpisode(context: Context, key: String) {
        val records = PrefsStore.getOfflineEpisodes()
        val target = records[key]
        if (target != null && target.localM3u8Path.isNotBlank()) {
            File(target.localM3u8Path).parentFile?.deleteRecursively()
        } else {
            File(context.filesDir, "offline_hls/$key").deleteRecursively()
        }
        PrefsStore.deleteOfflineEpisode(key)
    }
}
