package com.hoathinh3d.donghua.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.hoathinh3d.donghua.core.HttpClientProvider
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.data.offline.HlsOfflineManager
import com.hoathinh3d.donghua.data.source.SourceHealthTracker
import com.hoathinh3d.donghua.data.source.VideoStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Bộ lọc phân đoạn quảng cáo nhúng trong playlist HLS (#EXT-X-DISCONTINUITY / CDN quảng cáo)
 * chạy trực tiếp trong bộ nhớ mà không cần mở HTTP server trung gian.
 */
object HlsPlaylistAdFilter {
    private val AD_KEYWORDS = listOf(
        "adcenter", "doubleclick", "googlesyndication", "googleads", "adservice",
        "/ads/", "/ad_", "quangcao", "casino", "bet88", "jun88", "fb88", "okvip", "hi88", "new88", "mb66"
    )

    fun isKnownAdSegmentUrl(url: String): Boolean {
        val low = url.lowercase()
        return AD_KEYWORDS.any { low.contains(it) }
    }

    private fun extractHost(rawUrl: String, baseUrl: String): String? {
        return runCatching {
            val trimmed = rawUrl.trim()
            val resolved = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                URI(trimmed)
            } else if (baseUrl.isNotBlank()) {
                URI(baseUrl).resolve(trimmed)
            } else {
                null
            }
            resolved?.host?.lowercase()
        }.getOrNull()
    }

    private data class SegmentBlock(
        val lines: MutableList<String> = mutableListOf(),
        var durationSec: Double = 0.0,
        val hosts: MutableSet<String> = mutableSetOf(),
        var hasAdUrl: Boolean = false,
        var segmentCount: Int = 0
    )

    fun stripAdSegments(playlistText: String, playlistUrl: String = ""): Pair<String, Int> {
        if (!playlistText.contains("#EXT-X-DISCONTINUITY", ignoreCase = true) ||
            playlistText.contains("#EXT-X-STREAM-INF", ignoreCase = true)
        ) {
            return playlistText to 0
        }

        val rawLines = playlistText.lines()
        val headerLines = mutableListOf<String>()
        val footerLines = mutableListOf<String>()
        val blocks = mutableListOf<SegmentBlock>()
        var currentBlock: SegmentBlock? = null
        var inSegments = false

        for (line in rawLines) {
            val trimmed = line.trim()
            if (trimmed.equals("#EXT-X-ENDLIST", ignoreCase = true)) {
                footerLines.add(line)
                continue
            }
            if (!inSegments && !trimmed.startsWith("#EXTINF:", ignoreCase = true) &&
                !trimmed.startsWith("#EXT-X-DISCONTINUITY", ignoreCase = true) &&
                !trimmed.startsWith("#EXT-X-KEY", ignoreCase = true)
            ) {
                headerLines.add(line)
                continue
            }
            if (trimmed.startsWith("#EXT-X-DISCONTINUITY", ignoreCase = true) &&
                !trimmed.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE", ignoreCase = true)
            ) {
                inSegments = true
                if (currentBlock != null && currentBlock.lines.isNotEmpty()) {
                    blocks.add(currentBlock)
                }
                currentBlock = SegmentBlock()
                continue
            }
            inSegments = true
            val blk = currentBlock ?: SegmentBlock().also { currentBlock = it }
            blk.lines.add(line)
            if (trimmed.startsWith("#EXTINF:", ignoreCase = true)) {
                val dur = trimmed.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                blk.durationSec += dur
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                blk.segmentCount++
                if (isKnownAdSegmentUrl(trimmed)) blk.hasAdUrl = true
                extractHost(trimmed, playlistUrl)?.let { blk.hosts.add(it) }
            }
        }
        if (currentBlock != null && currentBlock.lines.isNotEmpty()) {
            blocks.add(currentBlock)
        }
        if (blocks.size < 2) return playlistText to 0

        val hostDurations = HashMap<String, Double>()
        for (b in blocks) {
            if (!b.hasAdUrl) {
                for (h in b.hosts) {
                    hostDurations[h] = (hostDurations[h] ?: 0.0) + b.durationSec
                }
            }
        }
        val dominantEntry = hostDurations.maxByOrNull { it.value }
        val dominantHost = dominantEntry?.key
        val dominantDur = dominantEntry?.value ?: 0.0

        val keptBlocks = mutableListOf<SegmentBlock>()
        var removedSegments = 0
        for (b in blocks) {
            val foreignHostOnly = dominantHost != null &&
                dominantDur >= 90.0 &&
                b.hosts.isNotEmpty() &&
                !b.hosts.contains(dominantHost)
            val isSuspiciousForeignInsert = foreignHostOnly && b.durationSec in 0.1..45.0
            if (b.hasAdUrl || isSuspiciousForeignInsert) {
                removedSegments += b.segmentCount.coerceAtLeast(1)
            } else {
                keptBlocks.add(b)
            }
        }
        if (removedSegments == 0 || keptBlocks.none { it.segmentCount > 0 }) {
            return playlistText to 0
        }

        val out = StringBuilder(playlistText.length)
        for (h in headerLines) out.append(h).append('\n')
        for ((idx, b) in keptBlocks.withIndex()) {
            if (idx > 0) out.append("#EXT-X-DISCONTINUITY\n")
            for (l in b.lines) out.append(l).append('\n')
        }
        for (f in footerLines) out.append(f).append('\n')
        return out.toString() to removedSegments
    }
}

class CorruptSegmentException(message: String) : IOException(message)

@OptIn(UnstableApi::class)
class SmartLoadErrorHandlingPolicy(
    minRetryCount: Int,
    private val maxRetryDelayMs: Long = 2_500L
) : DefaultLoadErrorHandlingPolicy(minRetryCount) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        if (isPermanentFailure(loadErrorInfo.exception)) {
            return C.TIME_UNSET
        }
        return clampRetryDelay(super.getRetryDelayMsFor(loadErrorInfo))
    }

    internal fun clampRetryDelay(baseDelayMs: Long): Long {
        return if (baseDelayMs == C.TIME_UNSET) C.TIME_UNSET else minOf(baseDelayMs, maxRetryDelayMs)
    }

    companion object {
        fun shouldFailFastForHttpCode(statusCode: Int): Boolean =
            statusCode in setOf(400, 401, 403, 404, 405, 410, 451)

        fun isPermanentFailure(ex: Throwable?): Boolean {
            var cur: Throwable? = ex
            var depth = 0
            while (cur != null && depth < 6) {
                if (cur is CorruptSegmentException) return true
                if (cur is HttpDataSource.InvalidResponseCodeException &&
                    shouldFailFastForHttpCode(cur.responseCode)
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }
    }
}

@OptIn(UnstableApi::class)
object HlsCacheProvider {
    private const val MAX_CACHE_BYTES = 256L * 1024L * 1024L // 256 MB LRU HLS segment cache
    private const val LOW_RAM_MAX_CACHE_BYTES = 96L * 1024L * 1024L // 96 MB safe for 2.5GB devices
    private const val ULTRA_LOW_RAM_MAX_CACHE_BYTES = 64L * 1024L * 1024L // 64 MB safe for MiTV4 5GB storage / 1.6GB RAM
    private const val CACHE_DIR_NAME = "media3_hls_cache_v2"
    private const val LEGACY_CACHE_DIR_NAME = "media3_hls_cache"
    private const val INITIAL_PEEK_BYTES = 512
    private const val MAX_IMAGE_HEADER_PEEK_BYTES = 8192

    @Volatile
    var isLowRamProfile: Boolean = false

    @Volatile
    var isUltraLowRamProfile: Boolean = false

    @Volatile
    private var simpleCache: SimpleCache? = null

    @Volatile
    private var cachedDataSourceFactory: DataSource.Factory? = null

    private val prefetchedStreams = com.hoathinh3d.donghua.core.BoundedLruCache<String, Boolean>(64)
    private val hostHeadersMap = com.hoathinh3d.donghua.core.BoundedLruCache<String, Map<String, String>>(64)
    private val pngTsOffsets = com.hoathinh3d.donghua.core.BoundedLruCache<String, Int>(256)

    init {
        com.hoathinh3d.donghua.core.AppCacheRegistry.register { clearAll ->
            if (clearAll) {
                hostHeadersMap.clear()
                prefetchedStreams.clear()
                pngTsOffsets.clear()
            } else {
                hostHeadersMap.trimToFraction(0.5f)
                prefetchedStreams.trimToFraction(0.5f)
                pngTsOffsets.trimToFraction(0.5f)
            }
        }
    }

    fun registerStreamHeaders(streamUrl: String, headers: Map<String, String>) {
        if (streamUrl.isBlank() || headers.isEmpty()) return
        val host = runCatching { URI(streamUrl).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isBlank()) return
        val copy = LinkedHashMap(headers)
        hostHeadersMap.put(host, copy, ttlMs = 30L * 60L * 1000L)
        val parts = host.split('.').filter { it.isNotBlank() }
        if (parts.size >= 2) {
            val rootSuffix = ".${parts[parts.size - 2]}.${parts[parts.size - 1]}"
            hostHeadersMap.put(rootSuffix, copy, ttlMs = 30L * 60L * 1000L)
        }
    }

    fun resolveHeadersForUrl(url: String): Map<String, String> {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isBlank()) return emptyMap()
        hostHeadersMap.get(host)?.let { return it }
        val parts = host.split('.').filter { it.isNotBlank() }
        if (parts.size >= 2) {
            val rootSuffix = ".${parts[parts.size - 2]}.${parts[parts.size - 1]}"
            hostHeadersMap.get(rootSuffix)?.let { return it }
        }
        return emptyMap()
    }

    internal val streamingOkHttpClient: OkHttpClient by lazy {
        val connectSec = if (isUltraLowRamProfile) 10L else 12L
        val readSec = if (isUltraLowRamProfile) 25L else 35L
        HttpClientProvider.okHttpClient.newBuilder()
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                val hostLow = req.url.host.lowercase()
                val builder = req.newBuilder()
                val customHeaders = resolveHeadersForUrl(req.url.toString())
                for ((k, v) in customHeaders) {
                    if (v.isNotBlank() && req.header(k) == null) {
                        builder.header(k, v)
                    }
                }
                if (req.header("Accept") == null) {
                    builder.header("Accept", "*/*")
                }
                if (req.header("Referer") == null &&
                    !customHeaders.keys.any { it.equals("Referer", ignoreCase = true) } &&
                    com.hoathinh3d.donghua.data.source.YanHh3dNowScraper.isStreamRptHost(hostLow)
                ) {
                    val origin = "${req.url.scheme}://${req.url.host}"
                    builder.header("Referer", "$origin/")
                    builder.header("Origin", origin)
                }
                val builtReq = builder.build()
                try {
                    val resp = chain.proceed(builtReq)
                    if (SmartLoadErrorHandlingPolicy.shouldFailFastForHttpCode(resp.code)) {
                        SourceHealthTracker.recordHostFailure(builtReq.url.toString())
                    }
                    resp
                } catch (e: IOException) {
                    val isNetworkErr = e is UnknownHostException ||
                        e is ConnectException ||
                        e is SocketTimeoutException ||
                        e is SSLException
                    if (isNetworkErr && hostLow.isNotBlank() && HttpClientProvider.refreshDnsViaDoh(hostLow)) {
                        chain.proceed(builtReq)
                    } else {
                        throw e
                    }
                }
            }
            .build()
    }

    fun getCache(context: Context): SimpleCache {
        return simpleCache ?: synchronized(this) {
            simpleCache ?: run {
                val appCtx = context.applicationContext
                // Xóa cache v1 cũ từng lưu phân đoạn .png chưa cắt header (như tiktokcdn không đuôi)
                val legacyDir = File(appCtx.cacheDir, LEGACY_CACHE_DIR_NAME)
                if (legacyDir.exists()) {
                    runCatching { legacyDir.deleteRecursively() }
                }
                val cacheDir = File(appCtx.cacheDir, CACHE_DIR_NAME)
                val maxBytes = when {
                    com.hoathinh3d.donghua.core.DeviceProfileResolver.isUltraLowRamDevice(appCtx) ->
                        ULTRA_LOW_RAM_MAX_CACHE_BYTES
                    com.hoathinh3d.donghua.core.DeviceProfileResolver.isLowRamDevice(appCtx) ->
                        LOW_RAM_MAX_CACHE_BYTES
                    else -> MAX_CACHE_BYTES
                }
                val evictor = LeastRecentlyUsedCacheEvictor(maxBytes)
                val dbProvider = StandaloneDatabaseProvider(appCtx)
                SimpleCache(cacheDir, evictor, dbProvider).also { simpleCache = it }
            }
        }
    }

    fun isCamouflagedImageHeader(bytes: ByteArray, length: Int): Boolean {
        if (length < 4) return false
        if (bytes[0] == 0x47.toByte()) return false
        val isPng = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        val isGif = bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
        val isJpg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        val isRiff = bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
        val isBmp = bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()
        return isPng || isGif || isJpg || isRiff || isBmp
    }

    /**
     * Tìm vị trí MPEG-TS sync byte `0x47` lặp lại theo chu kỳ 188 byte nếu phân đoạn bị ngụy trang bằng header ảnh (PNG/GIF/JPG/WEBP/BMP),
     * kể cả URL CDN không có đuôi ảnh như tiktokcdn.com hoặc drive/googleusercontent.
     */
    fun findPngCamouflageTsOffset(bytes: ByteArray, length: Int): Int {
        if (length < 380) return 0
        if (!isCamouflagedImageHeader(bytes, length)) return 0

        val limit = length - 376
        for (i in 1 until limit) {
            if (bytes[i] == 0x47.toByte() && bytes[i + 188] == 0x47.toByte() && bytes[i + 376] == 0x47.toByte()) {
                return i
            }
        }
        return 0
    }

    private class SanitizingTsDataSource(
        private val upstream: DataSource,
        private val adBlockEnabled: () -> Boolean = { true }
    ) : DataSource {
        private var peekBuf: ByteArray? = null
        private var peekPos = 0
        private var peekLimit = 0
        private var filteredPlaylistBytes: ByteArray? = null
        private var filteredPlaylistPos = 0

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        private fun isProbablyPlaylist(uri: Uri, headers: Map<String, List<String>>): Boolean {
            val pathLow = uri.path.orEmpty().lowercase()
            if (pathLow.endsWith(".ts") ||
                pathLow.endsWith(".aac") ||
                pathLow.endsWith(".mp4") ||
                pathLow.endsWith(".m4s") ||
                pathLow.endsWith(".webm") ||
                pathLow.endsWith(".key")
            ) {
                return false
            }
            if (pathLow.endsWith(".m3u8") ||
                pathLow.endsWith(".m3u") ||
                pathLow.contains(".m3u8/") ||
                pathLow.contains("/stream-plain")
            ) return true
            val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.joinToString(" ")?.lowercase().orEmpty()
            return contentType.contains("mpegurl")
        }

        private fun shouldInspectSegment(uri: Uri): Boolean {
            val pathLow = uri.path.orEmpty().lowercase()
            if (pathLow.endsWith(".m3u8") ||
                pathLow.endsWith(".m3u") ||
                pathLow.contains(".m3u8/") ||
                pathLow.contains("/stream-plain") ||
                pathLow.endsWith(".mp4") ||
                pathLow.endsWith(".m4s") ||
                pathLow.endsWith(".aac") ||
                pathLow.endsWith(".webm") ||
                pathLow.endsWith(".vtt") ||
                pathLow.endsWith(".srt") ||
                pathLow.endsWith(".ass") ||
                pathLow.endsWith(".key")
            ) {
                return false
            }
            return true
        }

        override fun open(dataSpec: DataSpec): Long {
            peekPos = 0
            peekLimit = 0
            filteredPlaylistBytes = null
            filteredPlaylistPos = 0
            val uriKey = dataSpec.uri.toString()
            val knownOffset = if (dataSpec.position > 0L) pngTsOffsets.get(uriKey) ?: 0 else 0
            val upstreamSpec = if (dataSpec.position > 0L && knownOffset > 0) {
                dataSpec.buildUpon().setPosition(dataSpec.position + knownOffset).build()
            } else {
                dataSpec
            }
            val len = upstream.open(upstreamSpec)
            if (dataSpec.position == 0L && adBlockEnabled() && isProbablyPlaylist(dataSpec.uri, upstream.responseHeaders)) {
                val maxPlaylistBytes = 512 * 1024
                val baos = java.io.ByteArrayOutputStream()
                val tmp = ByteArray(8192)
                var total = 0
                var hitCap = false
                while (true) {
                    val n = upstream.read(tmp, 0, tmp.size)
                    if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                    baos.write(tmp, 0, n)
                    total += n
                    if (total > maxPlaylistBytes) {
                        hitCap = true
                        break
                    }
                }
                val rawBytes = baos.toByteArray()
                if (!hitCap && rawBytes.isNotEmpty()) {
                    val text = rawBytes.toString(Charsets.UTF_8)
                    val trimmedStart = text.trimStart { it.isWhitespace() || it == '\uFEFF' }
                    if (!trimmedStart.startsWith("#EXTM3U", ignoreCase = true)) {
                        SourceHealthTracker.recordHostFailure(uriKey)
                        throw IOException("Invalid HLS playlist response")
                    }
                    val (cleanText, removedCount) = HlsPlaylistAdFilter.stripAdSegments(text, uriKey)
                    val outBytes = if (removedCount > 0) cleanText.toByteArray(Charsets.UTF_8) else rawBytes
                    filteredPlaylistBytes = outBytes
                    filteredPlaylistPos = 0
                    return outBytes.size.toLong()
                }
                // Vượt 512KB thì không giữ toàn bộ trong memory, vẫn trả phần đã đọc nếu nhỏ hoặc fallback:
                if (rawBytes.isNotEmpty()) {
                    filteredPlaylistBytes = rawBytes
                    filteredPlaylistPos = 0
                    return C.LENGTH_UNSET.toLong()
                }
            }
            if (dataSpec.position == 0L && shouldInspectSegment(dataSpec.uri)) {
                val buf = peekBuf ?: ByteArray(MAX_IMAGE_HEADER_PEEK_BYTES).also { peekBuf = it }
                var filled = 0
                var hitEof = false
                while (filled < INITIAL_PEEK_BYTES) {
                    val n = upstream.read(buf, filled, INITIAL_PEEK_BYTES - filled)
                    if (n == C.RESULT_END_OF_INPUT || n < 0) {
                        hitEof = true
                        break
                    }
                    if (n == 0) break
                    filled += n
                }
                if (isCamouflagedImageHeader(buf, filled)) {
                    var tsOffset = findPngCamouflageTsOffset(buf, filled)
                    while (tsOffset == 0 && filled < buf.size && !hitEof) {
                        val n = upstream.read(buf, filled, buf.size - filled)
                        if (n == C.RESULT_END_OF_INPUT || n < 0) {
                            hitEof = true
                            break
                        }
                        if (n == 0) break
                        filled += n
                        tsOffset = findPngCamouflageTsOffset(buf, filled)
                    }
                    if (tsOffset == 0 && hitEof && filled < 1024) {
                        SourceHealthTracker.recordHostFailure(uriKey)
                        throw CorruptSegmentException("Camouflaged stub segment ($filled bytes)")
                    }
                    if (tsOffset > 0) {
                        pngTsOffsets.put(uriKey, tsOffset, ttlMs = 30L * 60L * 1000L)
                    }
                    peekPos = tsOffset
                    peekLimit = filled
                    return if (len != C.LENGTH_UNSET.toLong() && len > tsOffset) len - tsOffset else C.LENGTH_UNSET.toLong()
                }
                peekPos = 0
                peekLimit = filled
            }
            return len
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val plBytes = filteredPlaylistBytes
            if (plBytes != null) {
                if (filteredPlaylistPos < plBytes.size) {
                    val avail = plBytes.size - filteredPlaylistPos
                    val toCopy = minOf(avail, length)
                    System.arraycopy(plBytes, filteredPlaylistPos, buffer, offset, toCopy)
                    filteredPlaylistPos += toCopy
                    return toCopy
                }
                return upstream.read(buffer, offset, length)
            }
            if (peekPos < peekLimit) {
                val buf = peekBuf
                if (buf != null) {
                    val avail = peekLimit - peekPos
                    val toCopy = minOf(avail, length)
                    System.arraycopy(buf, peekPos, buffer, offset, toCopy)
                    peekPos += toCopy
                    return toCopy
                }
            }
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): MutableMap<String, MutableList<String>> = upstream.responseHeaders

        override fun close() {
            peekPos = 0
            peekLimit = 0
            filteredPlaylistBytes = null
            filteredPlaylistPos = 0
            upstream.close()
        }
    }

    fun buildDataSourceFactory(context: Context): DataSource.Factory {
        cachedDataSourceFactory?.let { return it }
        return synchronized(this) {
            cachedDataSourceFactory ?: run {
                val okHttpFactory = OkHttpDataSource.Factory(streamingOkHttpClient)
                    .setUserAgent(HttpClientProvider.DEFAULT_UA)
                val rawUpstream = DefaultDataSource.Factory(context.applicationContext, okHttpFactory)
                val sanitizingUpstream = DataSource.Factory {
                    SanitizingTsDataSource(rawUpstream.createDataSource()) {
                        runCatching { PrefsStore.getSettings().extensions.adblock }.getOrDefault(true)
                    }
                }
                CacheDataSource.Factory()
                    .setCache(getCache(context))
                    .setUpstreamDataSourceFactory(sanitizingUpstream)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .also { cachedDataSourceFactory = it }
            }
        }
    }

    fun createLoadErrorPolicy(context: Context): SmartLoadErrorHandlingPolicy {
        val isLow = isLowRamProfile || com.hoathinh3d.donghua.core.DeviceProfileResolver.isLowRamDevice(context.applicationContext)
        return SmartLoadErrorHandlingPolicy(
            minRetryCount = if (isLow) 2 else 3,
            maxRetryDelayMs = if (isLow) 1_200L else 2_000L
        )
    }

    fun buildMediaSourceFactory(context: Context): DefaultMediaSourceFactory {
        return DefaultMediaSourceFactory(buildDataSourceFactory(context))
            .setLoadErrorHandlingPolicy(createLoadErrorPolicy(context))
    }

    fun buildHlsMediaSourceFactory(context: Context): HlsMediaSource.Factory {
        return HlsMediaSource.Factory(buildDataSourceFactory(context))
            .setAllowChunklessPreparation(true)
            .setLoadErrorHandlingPolicy(createLoadErrorPolicy(context))
    }

    fun getCacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, CACHE_DIR_NAME)

    fun getCacheSizeBytes(context: Context): Long {
        val dir = getCacheDir(context)
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun clearCache(context: Context): Boolean {
        return synchronized(this) {
            runCatching {
                cachedDataSourceFactory = null
                simpleCache?.release()
                simpleCache = null
                val dir = getCacheDir(context)
                if (dir.exists()) dir.deleteRecursively()
                true
            }.getOrDefault(false)
        }
    }

    fun release() {
        synchronized(this) {
            cachedDataSourceFactory = null
            runCatching { simpleCache?.release() }
            simpleCache = null
        }
    }

    /**
     * Nạp trước playlist + 2 phân đoạn đầu tiên của tập kế tiếp vào SimpleCache
     * thông qua SanitizingTsDataSource để chuyển tập đạt độ trễ 0ms.
     */
    suspend fun prefetchHlsStart(context: Context, streamUrl: String) = withContext(Dispatchers.IO) {
        if (streamUrl.isBlank() || streamUrl.startsWith("file://")) return@withContext
        val pathLow = streamUrl.substringBefore('?').substringBefore('#').lowercase()
        if (!pathLow.endsWith(".m3u8") &&
            !pathLow.endsWith(".m3u") &&
            !pathLow.contains(".m3u8/") &&
            !pathLow.contains("/stream-plain")
        ) {
            return@withContext
        }
        if (prefetchedStreams.get(streamUrl) != null) return@withContext
        prefetchedStreams.put(streamUrl, true, ttlMs = 15L * 60L * 1000L)

        runCatching {
            val appCtx = context.applicationContext
            if (com.hoathinh3d.donghua.core.DeviceProfileResolver.isUltraLowRamDevice(appCtx)) {
                return@withContext
            }
            val dsFactory = buildDataSourceFactory(appCtx)
            val masterText = readUriTextViaDataSource(dsFactory.createDataSource(), streamUrl, maxBytes = 256 * 1024)
            var mediaUrl = streamUrl
            var mediaText = masterText
            var parsed = HlsOfflineManager.parseM3u8Lines(masterText)
            if (parsed.isMaster && parsed.variants.isNotEmpty()) {
                val presetMaxH = PlayerUtils.maxHeightForQualityPreset(PrefsStore.getSettings().defaultQuality)
                val maxH = com.hoathinh3d.donghua.core.DeviceProfileResolver.recommendedMaxVideoHeight(
                    appCtx,
                    presetMaxH
                ) ?: 1080
                val chosenVariant = HlsOfflineManager.pickBestVariant(parsed, maxH) ?: parsed.variants.last()
                mediaUrl = HlsOfflineManager.resolvePlaylistUrl(streamUrl, chosenVariant)
                mediaText = readUriTextViaDataSource(dsFactory.createDataSource(), mediaUrl, maxBytes = 512 * 1024)
                parsed = HlsOfflineManager.parseM3u8Lines(mediaText)
            }
            val firstSegments = parsed.segments.take(2)
            for (segRel in firstSegments) {
                val segUrl = HlsOfflineManager.resolvePlaylistUrl(mediaUrl, segRel)
                warmSegmentIntoCache(dsFactory.createDataSource(), segUrl, maxBytes = 3 * 1024 * 1024)
            }
        }.onFailure {
            prefetchedStreams.remove(streamUrl)
        }
    }

    private fun readUriTextViaDataSource(ds: DataSource, url: String, maxBytes: Int): String {
        return try {
            ds.open(DataSpec(Uri.parse(url)))
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < maxBytes) {
                val n = ds.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString("UTF-8")
        } finally {
            runCatching { ds.close() }
        }
    }

    private fun warmSegmentIntoCache(ds: DataSource, url: String, maxBytes: Int) {
        try {
            ds.open(DataSpec(Uri.parse(url)))
            val buf = ByteArray(16384)
            var total = 0
            while (total < maxBytes) {
                val n = ds.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                total += n
            }
        } finally {
            runCatching { ds.close() }
        }
    }
}

/**
 * PHẦN 3: Helper tích hợp [VideoStream] (kèm custom HTTP Headers như `Referer`, `Origin`, `User-Agent`)
 * vào [DefaultHttpDataSource.Factory] của Media3 ExoPlayer để phát không bị lỗi 403 Forbidden.
 */
@OptIn(UnstableApi::class)
object ExoPlayerStreamHelper {

    fun createHttpDataSourceFactory(videoStream: VideoStream): HttpDataSource.Factory {
        val ua = videoStream.headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: HttpClientProvider.DEFAULT_UA
        val extraProps = LinkedHashMap<String, String>()
        for ((k, v) in videoStream.headers) {
            if (!k.equals("User-Agent", ignoreCase = true) && v.isNotBlank()) {
                extraProps[k] = v
            }
        }
        return OkHttpDataSource.Factory(HlsCacheProvider.streamingOkHttpClient)
            .setUserAgent(ua)
            .setDefaultRequestProperties(extraProps)
    }

    fun buildMediaItem(videoStream: VideoStream): MediaItem {
        val builder = MediaItem.Builder().setUri(videoStream.streamUrl)
        val subUrl = videoStream.subtitleUrl?.trim().orEmpty()
        if (subUrl.isNotBlank()) {
            val mime = if (subUrl.contains(".srt", ignoreCase = true)) {
                MimeTypes.APPLICATION_SUBRIP
            } else {
                MimeTypes.TEXT_VTT
            }
            builder.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                        .setMimeType(mime)
                        .setLanguage("vi")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                )
            )
        }
        return builder.build()
    }

    fun buildMediaSource(context: Context, videoStream: VideoStream): MediaSource {
        HlsCacheProvider.registerStreamHeaders(videoStream.streamUrl, videoStream.headers)
        val httpFactory = createHttpDataSourceFactory(videoStream)
        val upstreamFactory = DefaultDataSource.Factory(context.applicationContext, httpFactory)
        val mediaItem = buildMediaItem(videoStream)
        val isHls = videoStream.streamUrl.contains(".m3u8", ignoreCase = true) ||
            videoStream.streamUrl.contains("/master.m3u8", ignoreCase = true) ||
            videoStream.streamUrl.contains("/stream-plain", ignoreCase = true)
        return if (isHls) {
            // Ưu tiên cache + bộ lọc PNG-TS & QC hợp nhất trong HlsCacheProvider (đã nạp header động theo domain)
            HlsCacheProvider.buildHlsMediaSourceFactory(context).createMediaSource(mediaItem)
        } else {
            ProgressiveMediaSource.Factory(upstreamFactory)
                .setLoadErrorHandlingPolicy(HlsCacheProvider.createLoadErrorPolicy(context))
                .createMediaSource(mediaItem)
        }
    }

    fun playVideoStream(context: Context, player: ExoPlayer, videoStream: VideoStream) {
        val mediaSource = buildMediaSource(context, videoStream)
        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true
    }
}
