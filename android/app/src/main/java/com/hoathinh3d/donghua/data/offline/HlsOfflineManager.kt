package com.hoathinh3d.donghua.data.offline

import android.content.Context
import android.os.StatFs
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.HttpClientProvider
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.data.model.OfflineEpisodeRecord
import com.hoathinh3d.donghua.player.HlsCacheProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.util.Locale

object HlsOfflineManager {
    private const val MAX_SEGMENTS_PER_EPISODE = 1200
    private const val CONCURRENCY = 3
    private const val MIN_FREE_STORAGE_BYTES = 250L * 1024L * 1024L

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

    suspend fun cacheHlsEpisode(
        context: Context,
        donghuaId: String,
        title: String,
        poster: String,
        episodeNum: Int,
        episodeName: String,
        serverName: String,
        streamUrl: String,
        headers: Map<String, String> = emptyMap(),
        onProgress: ((Int, String) -> Unit)? = null
    ): OfflineEpisodeRecord = withContext(Dispatchers.IO) {
        require(streamUrl.isNotBlank() && (streamUrl.contains(".m3u8", ignoreCase = true) || streamUrl.contains("/stream-plain", ignoreCase = true))) {
            "Chỉ hỗ trợ lưu offline các tập dùng luồng HLS (.m3u8)."
        }

        val offlineRoot = File(context.filesDir, "offline_hls").apply { if (!exists()) mkdirs() }
        val availBytes = runCatching { StatFs(offlineRoot.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        require(availBytes >= MIN_FREE_STORAGE_BYTES) {
            "Bộ nhớ trống còn dưới 250 MB, vui lòng dọn bớt trước khi lưu offline."
        }

        val epKey = buildEpisodeKey(donghuaId, episodeNum)
        val tmpDir = File(offlineRoot, ".tmp_$epKey").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        val finalDir = File(offlineRoot, epKey)

        try {
            onProgress?.invoke(5, "Đang tải danh sách phân đoạn HLS...")
            val masterText = HttpClientProvider.getText(streamUrl, headers = headers, timeoutMs = 10_000L)
            val cachedUrls = mutableListOf(streamUrl)
            var totalBytes = masterText.toByteArray().size.toLong()

            var mediaPlaylistUrl = streamUrl
            var mediaText = masterText
            var parsed = parseM3u8Lines(masterText)

            if (parsed.isMaster && parsed.variants.isNotEmpty()) {
                val maxH = runCatching { DeviceProfileResolver.recommendedMaxVideoHeight(context, null) }.getOrNull()
                val chosenVariant = pickBestVariant(parsed, maxH) ?: parsed.variants.last()
                mediaPlaylistUrl = resolvePlaylistUrl(streamUrl, chosenVariant)
                mediaText = HttpClientProvider.getText(mediaPlaylistUrl, headers = headers, timeoutMs = 10_000L)
                cachedUrls.add(mediaPlaylistUrl)
                totalBytes += mediaText.toByteArray().size.toLong()
                parsed = parseM3u8Lines(mediaText)
            }

            val segList = parsed.segments.take(MAX_SEGMENTS_PER_EPISODE)
            require(segList.isNotEmpty()) { "Playlist HLS không chứa phân đoạn video hợp lệ." }

            val segFileNames = HashMap<String, String>(segList.size)
            segList.forEachIndexed { idx, rel ->
                val rawExt = rel.substringBefore('?').substringAfterLast('.', "ts").take(6).ifEmpty { "ts" }
                val ext = if (rawExt.lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif")) "ts" else rawExt
                segFileNames[rel] = String.format(Locale.US, "seg_%04d.%s", idx, ext)
            }

            val tagUrlMap = HashMap<String, String>()
            var extraIdx = 0
            for (line in parsed.rawLines) {
                if ((line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-MAP")) && line.contains("URI=\"")) {
                    val uriMatch = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
                    if (!uriMatch.isNullOrBlank() && !tagUrlMap.containsKey(uriMatch)) {
                        val abs = resolvePlaylistUrl(mediaPlaylistUrl, uriMatch)
                        val localName = "extra_${extraIdx++}.bin"
                        val bytes = HttpClientProvider.getBytes(abs, headers = headers, timeoutMs = 10_000L)
                        if (bytes.isNotEmpty()) {
                            File(tmpDir, localName).writeBytes(bytes)
                            totalBytes += bytes.size
                            tagUrlMap[uriMatch] = localName
                        } else if (line.startsWith("#EXT-X-KEY") && !line.contains("METHOD=NONE", ignoreCase = true)) {
                            error("Không tải được khóa giải mã HLS.")
                        }
                    }
                }
            }

            var completed = 0
            var failedSegments = 0
            for (start in segList.indices step CONCURRENCY) {
                val batch = segList.subList(start, minOf(start + CONCURRENCY, segList.size))
                val downloadedBytes = batch.map { segRel ->
                    async {
                        val segUrl = resolvePlaylistUrl(mediaPlaylistUrl, segRel)
                        val fileName = segFileNames[segRel] ?: return@async 0L
                        val targetFile = File(tmpDir, fileName)
                        var size = 0L
                        for (attempt in 0..1) {
                            val res = runCatching {
                                HttpClientProvider.streamToFile(
                                    url = segUrl,
                                    outFile = targetFile,
                                    headers = headers,
                                    timeoutMs = 12_000L,
                                    stripHeaderOffset = { head, len ->
                                        HlsCacheProvider.findPngCamouflageTsOffset(head, len)
                                    }
                                )
                            }
                            if (res.isSuccess && res.getOrDefault(0L) > 0L) {
                                size = res.getOrDefault(0L)
                                break
                            }
                            val err = res.exceptionOrNull()
                            if (err is CancellationException) throw err
                            runCatching { targetFile.delete() }
                        }
                        if (size > 0L) {
                            synchronized(cachedUrls) { cachedUrls.add(segUrl) }
                        }
                        size
                    }
                }.awaitAll()

                totalBytes += downloadedBytes.sum()
                failedSegments += downloadedBytes.count { it <= 0L }
                completed = minOf(segList.size, start + CONCURRENCY)
                val pct = (10 + (completed.toDouble() / segList.size) * 89).toInt().coerceIn(10, 99)
                onProgress?.invoke(pct, "Đã tải $completed/${segList.size} phân đoạn")
            }

            // Rewrite playlist matching each existing segment cleanly with its preceding #EXTINF
            val rewrittenLines = mutableListOf<String>()
            var pendingExtInf: String? = null
            var includedCount = 0
            for (line in parsed.rawLines) {
                if (line.startsWith("#")) {
                    when {
                        line.startsWith("#EXTINF") -> pendingExtInf = line
                        line.startsWith("#EXT-X-ENDLIST") -> Unit
                        else -> {
                            var rewrittenTag = line
                            for ((origUri, localName) in tagUrlMap) {
                                rewrittenTag = rewrittenTag.replace(origUri, localName)
                            }
                            rewrittenLines.add(rewrittenTag)
                        }
                    }
                } else {
                    val localName = segFileNames[line]
                    if (localName != null && File(tmpDir, localName).exists()) {
                        pendingExtInf?.let { rewrittenLines.add(it) }
                        rewrittenLines.add(localName)
                        includedCount++
                    }
                    pendingExtInf = null
                }
            }
            require(includedCount > 0 && includedCount >= (segList.size * 0.7).toInt().coerceAtLeast(1)) {
                "Tải phân đoạn video thất bại ($failedSegments/${segList.size} lỗi)."
            }
            rewrittenLines.add("#EXT-X-ENDLIST")

            val tmpPlaylist = File(tmpDir, "index.m3u8")
            tmpPlaylist.writeText(rewrittenLines.joinToString("\n"))

            if (finalDir.exists()) finalDir.deleteRecursively()
            if (!tmpDir.renameTo(finalDir)) {
                tmpDir.copyRecursively(finalDir, overwrite = true)
                tmpDir.deleteRecursively()
            }
            val finalPlaylistFile = File(finalDir, "index.m3u8")

            val record = OfflineEpisodeRecord(
                key = epKey,
                donghuaId = donghuaId,
                title = title,
                poster = poster,
                episodeNum = episodeNum,
                episodeName = episodeName,
                serverName = serverName,
                streamUrl = streamUrl,
                localM3u8Path = finalPlaylistFile.absolutePath,
                cachedUrls = cachedUrls,
                segmentCount = includedCount,
                approxBytes = totalBytes,
                savedAt = System.currentTimeMillis()
            )
            PrefsStore.saveOfflineEpisode(record)
            onProgress?.invoke(100, "Hoàn tất lưu xem offline!")
            record
        } catch (t: Throwable) {
            runCatching { tmpDir.deleteRecursively() }
            if (t is CancellationException) throw t
            AppDiagnostics.log("Offline", "Lỗi lưu Tập $episodeNum: ${t.message}")
            throw t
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
