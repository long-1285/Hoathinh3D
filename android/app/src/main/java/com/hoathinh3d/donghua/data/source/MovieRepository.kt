package com.hoathinh3d.donghua.data.source

import com.hoathinh3d.donghua.core.AppCacheRegistry
import com.hoathinh3d.donghua.core.BoundedLruCache
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.data.model.CatalogAudioFilter
import com.hoathinh3d.donghua.data.model.CatalogPageResult
import com.hoathinh3d.donghua.data.model.CatalogSortMode
import com.hoathinh3d.donghua.data.model.CatalogStatusFilter
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.FavoriteEpisodeMeta
import com.hoathinh3d.donghua.data.model.GenreItem
import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.model.MovieDetailResult
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.model.WpSourceRef
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

object MovieRepository {
    private const val CACHE_TTL_MS = 2L * 60L * 60L * 1000L
    private const val CAT_CACHE_TTL_MS = 90L * 1000L

    private val memoryCache = BoundedLruCache<String, Any>(96)

    init {
        AppCacheRegistry.register { clearAll ->
            if (clearAll) memoryCache.clear() else memoryCache.trimToFraction(0.5f)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getCached(key: String): T? = memoryCache.get(key) as? T

    private fun setCached(key: String, data: Any, ttlMs: Long = CACHE_TTL_MS) {
        memoryCache.put(key, data, ttlMs)
    }

    private fun normalizeLeadingGenre(genres: List<GenreItem>): List<GenreItem> {
        if (genres.isEmpty()) return InitialData.GENRES_DATA
        return genres.map { g ->
            if (g.id == "Tất cả" && g.label != "Thể loại phim") g.copy(label = "Thể loại phim") else g
        }
    }

    fun isDeadOrBlankPoster(url: String?): Boolean {
        val clean = url?.trim().orEmpty()
        if (clean.isEmpty()) return true
        val low = clean.lowercase()
        return low.startsWith("data:image") ||
            low.contains("blank.gif") ||
            low.contains("placeholder") ||
            low.endsWith("/dead.jpg") ||
            low.contains("phimimg.com/upload/vod/20231128-1/dead.jpg")
    }

    fun normalizePosterUrl(rawUrl: String?, baseUrl: String = ""): String {
        val raw = rawUrl?.trim().orEmpty()
        if (raw.isEmpty() || raw.startsWith("data:image", ignoreCase = true)) return ""
        val low = raw.lowercase()
        if (low.contains("blank.gif") || low.contains("placeholder")) return ""
        return when {
            low.startsWith("http://") || low.startsWith("https://") -> raw
            raw.startsWith("//") -> "https:$raw"
            baseUrl.isNotBlank() -> "${baseUrl.trimEnd('/')}/${raw.trimStart('/')}"
            else -> raw
        }
    }

    fun extractPosterUrl(imgEl: Element?, baseUrl: String): String {
        if (imgEl == null) return ""
        val attrs = listOf("data-src", "data-lazy-src", "data-original", "data-url", "src")
        for (attr in attrs) {
            val abs = imgEl.absUrl(attr)
            val normAbs = normalizePosterUrl(abs, baseUrl)
            if (normAbs.isNotEmpty() && !isDeadOrBlankPoster(normAbs)) return normAbs
            val raw = imgEl.attr(attr)
            val normRaw = normalizePosterUrl(raw, baseUrl)
            if (normRaw.isNotEmpty() && !isDeadOrBlankPoster(normRaw)) return normRaw
        }
        val srcset = imgEl.attr("data-srcset").ifBlank { imgEl.attr("srcset") }
        if (srcset.isNotBlank()) {
            val firstCandidate = srcset.split(',').firstOrNull()?.trim()?.substringBefore(' ')
            val normSet = normalizePosterUrl(firstCandidate, baseUrl)
            if (normSet.isNotEmpty()) return normSet
        }
        return ""
    }

    fun getOptimizedPosterUrl(url: String, width: Int = 420): String {
        if (isDeadOrBlankPoster(url) || !url.startsWith("http")) return ""
        val migrated = com.hoathinh3d.donghua.core.RemoteSourceConfig.rewriteUrl(url)
        val low = migrated.lowercase()
        if (low.contains("wsrv.nl") ||
            low.endsWith(".webp") ||
            low.endsWith(".avif") ||
            low.contains("output=webp") ||
            low.contains("cdn.500phim.net") ||
            low.contains("phimimg.com") ||
            low.contains("yanhh3d.") ||
            low.contains("googleusercontent.com")
        ) {
            return migrated
        }
        return "https://wsrv.nl/?url=${URLEncoder.encode(migrated, "UTF-8")}&w=$width&output=webp&q=82"
    }

    fun clearCache() {
        memoryCache.clear()
    }

    fun isDirectStreamServer(server: ServerGroup): Boolean =
        server.episodes.any { ep ->
            ep.linkM3u8.isNotBlank() ||
                ep.wpServerSv.equals("hls", ignoreCase = true) ||
                ((ep.wpPostId ?: ep.yanPostId ?: 0) > 0 &&
                    !(ep.wpServerType ?: ep.yanServerType).isNullOrBlank() &&
                    !ep.wpServerSv.equals("embed", ignoreCase = true))
        }

    fun isTrailerServerName(serverName: String?): Boolean {
        val low = (serverName ?: "").lowercase()
        return Regex("""(?:^|[^a-z0-9])(trailer|teaser|preview)(?:[^a-z0-9]|$)""").containsMatchIn(low)
    }

    internal fun sourceTierForName(serverName: String?): Int {
        val lowName = (serverName ?: "").lowercase()
        return when {
            lowName.contains("yanhh3d now") -> 3
            lowName.contains("trình phát tích hợp") || lowName.contains("kkphim") || lowName.contains("500phim") -> 2
            else -> 1
        }
    }

    /**
     * Phương án 2: Chỉ hiển thị và phát các máy chủ có luồng trực tiếp HLS/MP4
     * trên Media3 ExoPlayer (ẩn hoàn toàn các máy chủ chỉ có Embed hoặc Trailer).
     */
    fun visibleServerIndices(
        serverGroups: List<ServerGroup>,
        @Suppress("UNUSED_PARAMETER") includeIdx: Int = -1
    ): List<Int> {
        if (serverGroups.isEmpty()) return emptyList()
        val direct = serverGroups.indices.filter { isDirectStreamServer(serverGroups[it]) }
        val nonTrailer = direct.filterNot { isTrailerServerName(serverGroups[it].serverName) }
        return nonTrailer.ifEmpty { direct }
    }

    fun isDubbedServerName(serverName: String?): Boolean {
        val low = (serverName ?: "").lowercase()
        return low.contains("thuyết") ||
            low.contains("thuyet") ||
            low.contains("lồng tiếng") ||
            low.contains("long tieng") ||
            low.contains("dub")
    }

    @Volatile
    var prefer1080pOnUltraLowRam: Boolean = false

    private fun shouldPrefer1080pDefault(): Boolean {
        if (prefer1080pOnUltraLowRam) return true
        val presetH = runCatching {
            com.hoathinh3d.donghua.player.PlayerUtils.maxHeightForQualityPreset(PrefsStore.getSettings().defaultQuality)
        }.getOrNull()
        return presetH != null && presetH <= 1080
    }

    internal fun serverQualityScore(serverName: String?, prefer1080p: Boolean): Int {
        if (isTrailerServerName(serverName)) return -100
        val low = (serverName ?: "").lowercase()
        return when {
            low.contains("4k-") || low.contains("2160-") -> -2
            low.contains("1080-") -> -1
            low.contains("1080+") || Regex("""\(1080p?\)""").containsMatchIn(low) ||
                (low.contains("1080") && !low.contains("1080-")) -> if (prefer1080p) 3 else 2
            low.contains("4k") || low.contains("2160") -> if (prefer1080p) 2 else 3
            Regex("""\bhd\b|\(hd\)""").containsMatchIn(low) -> 1
            else -> 0
        }
    }

    private fun combinedServerPenalty(server: ServerGroup): Int {
        val serverFail = SourceHealthTracker.failurePenalty(server.serverName)
        val sampleUrl = server.episodes.firstOrNull { it.linkM3u8.isNotBlank() }?.linkM3u8
            ?: server.episodes.firstOrNull { !it.wpPageUrl.isNullOrBlank() }?.wpPageUrl
        val hostFail = SourceHealthTracker.hostFailurePenalty(sampleUrl)
        return serverFail + (hostFail / 2)
    }

    fun selectPreferredServerIdx(
        serverGroups: List<ServerGroup>,
        preferredAudio: String = "Thuyết Minh",
        prefer1080p: Boolean = shouldPrefer1080pDefault()
    ): Int {
        if (serverGroups.isEmpty()) return 0

        data class RankedServer(
            val idx: Int,
            val epCount: Int,
            val hasDirectHls: Boolean,
            val failurePenalty: Int,
            val latencyPenalty: Int,
            val sourceTier: Int,
            val qualityScore: Int,
            val isDubbed: Boolean,
            val isExactThuyetMinh: Boolean
        )

        val indexed = serverGroups.mapIndexed { idx, g ->
            val name = g.serverName
            val lowName = name.lowercase()
            val tier = sourceTierForName(name)
            RankedServer(
                idx = idx,
                epCount = g.episodes.size,
                hasDirectHls = isDirectStreamServer(g) && !isTrailerServerName(name),
                failurePenalty = combinedServerPenalty(g),
                latencyPenalty = SourceHealthTracker.latencyPenalty(name),
                sourceTier = tier,
                qualityScore = serverQualityScore(name, prefer1080p),
                isDubbed = isDubbedServerName(name),
                isExactThuyetMinh = lowName.contains("thuyết")
            )
        }

        val wantDubbed = preferredAudio == "Thuyết Minh"
        // Luôn ưu tiên âm thanh mặc định (Thuyết Minh / Lồng Tiếng) trước,
        // trong nhóm đó ưu tiên luồng trực tiếp > máy chủ khỏe (không lỗi gần đây) > nguồn gốc nhiều gương CDN > nhiều tập nhất > 1080p trên máy Ultra-Low RAM > độ trễ thấp.
        val matching = indexed.filter { if (wantDubbed) it.isDubbed else !it.isDubbed }
        val pool = matching.ifEmpty { indexed }

        val sorted = pool.sortedWith(
            Comparator { a, b ->
                if (b.hasDirectHls != a.hasDirectHls) return@Comparator if (b.hasDirectHls) 1 else -1
                if (a.failurePenalty != b.failurePenalty) return@Comparator a.failurePenalty - b.failurePenalty
                if (b.sourceTier != a.sourceTier) return@Comparator b.sourceTier - a.sourceTier
                if (b.epCount != a.epCount) return@Comparator b.epCount - a.epCount
                if (b.qualityScore != a.qualityScore) return@Comparator b.qualityScore - a.qualityScore
                if (a.latencyPenalty != b.latencyPenalty) return@Comparator a.latencyPenalty - b.latencyPenalty
                if (wantDubbed && b.isExactThuyetMinh != a.isExactThuyetMinh) {
                    return@Comparator if (b.isExactThuyetMinh) 1 else -1
                }
                a.idx - b.idx
            }
        )
        return sorted.first().idx
    }

    /**
     * Khử trùng và xếp hạng lại danh sách Server theo sức khỏe CDN, luồng HLS trực tiếp,
     * nhóm âm thanh ưu tiên (Thuyết Minh), độ đầy đủ số tập, khóa 1080p cho Ultra-Low RAM và độ trễ thấp.
     */
    fun rankServerGroups(
        serverGroups: List<ServerGroup>,
        preferredAudio: String = "Thuyết Minh",
        prefer1080p: Boolean = shouldPrefer1080pDefault()
    ): List<ServerGroup> {
        if (serverGroups.size <= 1) return serverGroups
        val deduped = serverGroups.distinctBy { it.serverName.trim().lowercase() }
        val wantDubbed = preferredAudio == "Thuyết Minh"
        return deduped.withIndex().sortedWith(
            Comparator { a, b ->
                val ga = a.value
                val gb = b.value
                val penA = combinedServerPenalty(ga)
                val penB = combinedServerPenalty(gb)
                if (penA != penB) return@Comparator penA - penB
                val hlsA = isDirectStreamServer(ga)
                val hlsB = isDirectStreamServer(gb)
                if (hlsB != hlsA) return@Comparator if (hlsB) 1 else -1
                val dubA = isDubbedServerName(ga.serverName)
                val dubB = isDubbedServerName(gb.serverName)
                if (dubA != dubB) return@Comparator if (dubA == wantDubbed) -1 else 1
                val tierA = sourceTierForName(ga.serverName)
                val tierB = sourceTierForName(gb.serverName)
                if (tierB != tierA) return@Comparator tierB - tierA
                if (gb.episodes.size != ga.episodes.size) return@Comparator gb.episodes.size - ga.episodes.size
                val qA = serverQualityScore(ga.serverName, prefer1080p)
                val qB = serverQualityScore(gb.serverName, prefer1080p)
                if (qB != qA) return@Comparator qB - qA
                val latA = SourceHealthTracker.latencyPenalty(ga.serverName)
                val latB = SourceHealthTracker.latencyPenalty(gb.serverName)
                if (latA != latB) return@Comparator latA - latB
                a.index - b.index
            }
        ).map { it.value }
    }

    fun serverHasEpisode(srv: ServerGroup, targetEpNum: Int): Boolean {
        return srv.episodes.anyIndexed { idx, ep ->
            if (com.hoathinh3d.donghua.player.PlayerUtils.extractEpisodeNumber(ep, idx) == targetEpNum) {
                return@anyIndexed true
            }
            val target = ep.slug.ifEmpty { ep.name }
            val m = Regex("""(\d+)\s*[-–]\s*(\d+)""").find(target) ?: return@anyIndexed false
            val start = m.groupValues[1].toIntOrNull() ?: return@anyIndexed false
            val end = m.groupValues[2].toIntOrNull() ?: return@anyIndexed false
            targetEpNum in minOf(start, end)..maxOf(start, end)
        }
    }

    /**
     * Khi người dùng chọn phát tập [targetEpNum] ở máy chủ [preferredServerIdx],
     * nếu máy chủ đó không có tập [targetEpNum] (VD: chỉ có Tập 44..168) thì tìm máy chủ khác
     * cùng nhóm âm thanh có chứa đúng tập [targetEpNum] (VD: 500Phim / PhimAPI có Tập 1..107).
     */
    fun resolveServerIdxForEpisode(
        serverGroups: List<ServerGroup>,
        preferredServerIdx: Int,
        targetEpNum: Int
    ): Int {
        if (serverGroups.isEmpty()) return 0
        val safeIdx = preferredServerIdx.coerceIn(0, serverGroups.lastIndex)
        if (serverHasEpisode(serverGroups[safeIdx], targetEpNum)) return safeIdx

        val wantDub = isDubbedServerName(serverGroups[safeIdx].serverName)
        val visible = visibleServerIndices(serverGroups, safeIdx)
        val candidates = visible.filter { serverHasEpisode(serverGroups[it], targetEpNum) }
        if (candidates.isEmpty()) return safeIdx
        val sameAudioSorted = candidates
            .filter { isDubbedServerName(serverGroups[it].serverName) == wantDub }
            .sortedWith(
                compareBy<Int>(
                    { combinedServerPenalty(serverGroups[it]) },
                    { SourceHealthTracker.latencyPenalty(serverGroups[it].serverName) }
                )
            )
        return sameAudioSorted.firstOrNull()
            ?: candidates.minWithOrNull(
                compareBy<Int>(
                    { combinedServerPenalty(serverGroups[it]) },
                    { SourceHealthTracker.latencyPenalty(serverGroups[it].serverName) }
                )
            )
            ?: safeIdx
    }

    /**
     * Chọn máy chủ dự phòng khi auto-failover:
     * - Bắt buộc loại trừ các máy chủ đã thất bại ([failedServerKeys]) và URL đã lỗi ([isAlreadyFailedUrl]).
     * - Bắt buộc máy chủ dự phòng phải CÓ tập [targetEpNum] (tránh tự ý nhảy lùi sang tập cũ của nguồn khác).
     * - Ưu tiên giữ nguyên nhóm âm thanh (Thuyết Minh / Vietsub) và độ ổn định + tốc độ phản hồi [SourceHealthTracker] cao nhất.
     */
    fun selectFailoverServerIdx(
        serverGroups: List<ServerGroup>,
        currentServerIdx: Int,
        targetEpNum: Int,
        failedServerKeys: Set<String>,
        isAlreadyFailedUrl: (Int) -> Boolean = { false }
    ): Int {
        if (serverGroups.isEmpty()) return -1
        val currentSrv = serverGroups.getOrNull(currentServerIdx)
        val currentlyDubbed = isDubbedServerName(currentSrv?.serverName)
        val failoverPrefer1080 = shouldPrefer1080pDefault()
        val candidates = visibleServerIndices(serverGroups)
            .filter { idx ->
                if (idx == currentServerIdx) return@filter false
                val srv = serverGroups[idx]
                val key = SourceHealthTracker.normalizeKey(srv.serverName)
                if (key.isNotEmpty() && failedServerKeys.contains(key)) return@filter false
                if (!serverHasEpisode(srv, targetEpNum)) return@filter false
                !isAlreadyFailedUrl(idx)
            }
            .sortedWith(
                compareBy<Int>(
                    { if (isTrailerServerName(serverGroups[it].serverName)) 1 else 0 },
                    { if (serverQualityScore(serverGroups[it].serverName, failoverPrefer1080) < 0) 1 else 0 },
                    { combinedServerPenalty(serverGroups[it]) },
                    { -sourceTierForName(serverGroups[it].serverName) },
                    { -serverQualityScore(serverGroups[it].serverName, failoverPrefer1080) },
                    { SourceHealthTracker.latencyPenalty(serverGroups[it].serverName) },
                    { -serverGroups[it].episodes.size }
                )
            )

        return candidates.firstOrNull { idx ->
            isDubbedServerName(serverGroups[idx].serverName) == currentlyDubbed
        } ?: candidates.firstOrNull() ?: -1
    }

    private inline fun <T> List<T>.anyIndexed(predicate: (Int, T) -> Boolean): Boolean {
        for (i in indices) {
            if (predicate(i, get(i))) return true
        }
        return false
    }

    private val AUDIO_PARENS_REGEX = Regex(
        """[\(\[\{]\s*(?:(?:thuyet\s*minh|thuyết\s*minh|long\s*tieng|lồng\s*tiếng|vietsub|tieng\s*viet|tiếng\s*việt|full|fhd|uhd|hd|4k|tm|lt|vs|ban\s*dep|bản\s*đẹp|uncut|unrated)(?:[\s,/+\-–|]*(?:thuyet\s*minh|thuyết\s*minh|long\s*tieng|lồng\s*tiếng|vietsub|tieng\s*viet|tiếng\s*việt|full|fhd|uhd|hd|4k|tm|lt|vs|ban\s*dep|bản\s*đẹp|uncut|unrated))*)\s*[\)\]\}]""",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_YEAR_PARENS_REGEX = Regex("""(?<=\S)\s*[\(\[]\s*(?:19|20)\d{2}\s*[\)\]]\s*$""")
    private val SEASON_PARENS_REGEX = Regex(
        """[\(\[\{]\s*(?:(?:phần|phan|mùa|mua|season|part|ss|s)\s*\d+|(?:first|second|third|fourth|fifth|1st|2nd|3rd|\d+th|final)\s+season)\s*[\)\]\}]""",
        RegexOption.IGNORE_CASE
    )
    private val SEASON_TRAILING_REGEX = Regex(
        """(?:\s*[-–:]?\s*\b(?:(?:phần|phan|mùa|mua|season|part)\s*\d+|(?:first|second|third|fourth|fifth|1st|2nd|3rd|\d+th|final)\s+season))\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val SEASON_CAPTURE_TITLE_REGEX = Regex(
        """\b(?:phần|phan|mùa|mua|season|part|ss)\s*(\d+)\b|\bS(\d{1,2})\b""",
        RegexOption.IGNORE_CASE
    )
    private val SEASON_CAPTURE_SLUG_REGEX = Regex(
        """-(?:phan|mua|season|part|ss)-?(\d+)(?:$|-)|-s(\d{1,2})(?:$|-)""",
        RegexOption.IGNORE_CASE
    )

    private fun canonicalSlugKey(movie: DonghuaMovie): String {
        val raw = movie.slug?.takeIf { it.isNotBlank() } ?: movie.id
        return raw.trim().trimEnd('/').lowercase()
    }

    private val DIACRITIC_ORDER_NORMALIZATIONS = listOf(
        "oà" to "òa", "oá" to "óa", "oả" to "ỏa", "oã" to "õa", "oạ" to "ọa",
        "oè" to "òe", "oé" to "óe", "oẻ" to "ỏe", "oẽ" to "õe", "oẹ" to "ọe",
        "uỳ" to "ùy", "uý" to "úy", "uỷ" to "ủy", "uỹ" to "ũy", "uỵ" to "ụy"
    )

    fun normalizeTitleKeepingDiacritics(title: String?): String {
        if (title.isNullOrBlank()) return ""
        var s = Normalizer.normalize(title, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
        for ((oldForm, newForm) in DIACRITIC_ORDER_NORMALIZATIONS) {
            if (s.contains(oldForm)) s = s.replace(oldForm, newForm)
        }
        s = stripSeasonAndAudioTags(s)
        val cleaned = StringBuilder(s.length)
        var lastSpace = true
        for (ch in s) {
            if (ch.isLetterOrDigit()) {
                cleaned.append(ch)
                lastSpace = false
            } else if (!lastSpace) {
                cleaned.append(' ')
                lastSpace = true
            }
        }
        return cleaned.toString().trim()
    }

    private fun hasVietnameseDiacritics(normalizedTitle: String): Boolean {
        if (normalizedTitle.isBlank()) return false
        return normalizedTitle != VietnameseSearch.removeVietnameseTones(normalizedTitle)
    }

    fun isAnimationGenreList(
        genres: List<String>,
        sources: List<String> = emptyList(),
        studio: String? = null
    ): Boolean {
        val srcLow = sources.joinToString(" ").lowercase()
        if (srcLow.contains("yanhh3d")) return true
        val combined = (genres + listOfNotNull(studio)).joinToString(" ").lowercase()
        return combined.contains("hoạt hình") ||
            combined.contains("hoat hinh") ||
            combined.contains("anime") ||
            combined.contains("donghua") ||
            combined.contains("tu tiên") ||
            combined.contains("tu tien") ||
            combined.contains("tiên hiệp") ||
            combined.contains("tien hiep") ||
            combined.contains("huyền huyễn") ||
            combined.contains("huyen huyen") ||
            Regex("""\b(?:3d|2d)\b""").containsMatchIn(combined)
    }

    private fun isNonAnimationLiveActionHint(
        genres: List<String>,
        countries: List<String>,
        candidateSourceId: String
    ): Boolean {
        if (isAnimationGenreList(genres)) return false
        val cLow = countries.joinToString(" ").lowercase()
        if (cLow.contains("việt nam") || cLow.contains("viet nam") ||
            cLow.contains("thái lan") || cLow.contains("thai lan") ||
            cLow.contains("ấn độ") || cLow.contains("an do") ||
            cLow.contains("philippines")
        ) {
            return true
        }
        val isMixedCatalogSource = candidateSourceId.equals(KKPhimSourceProvider.SOURCE_ID, ignoreCase = true) ||
            candidateSourceId.equals(Phim500SourceProvider.SOURCE_ID, ignoreCase = true) ||
            candidateSourceId.equals(NguonCSourceProvider.SOURCE_ID, ignoreCase = true)
        return isMixedCatalogSource && genres.isNotEmpty()
    }

    fun isExactCrossSourceTitleMatch(
        expectedTitle: String?,
        candidateTitle: String?,
        candidateOriginTitle: String? = null,
        expectedOriginTitle: String? = null
    ): Boolean {
        val expRaw = expectedTitle?.trim().orEmpty()
        val candRaw = candidateTitle?.trim().orEmpty()
        if (expRaw.isBlank() || candRaw.isBlank()) return false

        val expPlain = VietnameseSearch.removeVietnameseTones(stripSeasonAndAudioTags(expRaw))
        val candPlain = VietnameseSearch.removeVietnameseTones(stripSeasonAndAudioTags(candRaw))
        val expFullPlain = VietnameseSearch.removeVietnameseTones(expRaw)
        val candFullPlain = VietnameseSearch.removeVietnameseTones(candRaw)

        val expOrigClean = expectedOriginTitle?.let {
            val idx = it.indexOf("•")
            if (idx >= 0) it.substring(idx + 1).trim() else it.trim()
        }.orEmpty()
        val expOrigPlain = VietnameseSearch.removeVietnameseTones(stripSeasonAndAudioTags(expOrigClean))
        val candOrigPlain = VietnameseSearch.removeVietnameseTones(stripSeasonAndAudioTags(candidateOriginTitle.orEmpty()))

        val plainMatches = (expPlain.isNotEmpty() && expPlain == candPlain) ||
            (expFullPlain.isNotEmpty() && expFullPlain == candFullPlain) ||
            (expOrigPlain.length >= 4 && candOrigPlain.length >= 4 &&
                (expOrigPlain == candOrigPlain || expOrigPlain == candPlain || expPlain == candOrigPlain))
        if (!plainMatches) return false

        // Nếu cả 2 bên đều có dấu tiếng Việt thì dấu thanh phải khớp nhau (chặn "Hoả Vượng" != "Hoa Vương")
        val expDiac = normalizeTitleKeepingDiacritics(expRaw)
        val candDiac = normalizeTitleKeepingDiacritics(candRaw)
        if (hasVietnameseDiacritics(expDiac) && hasVietnameseDiacritics(candDiac) && expDiac != candDiac) {
            return false
        }
        return true
    }

    /**
     * Ngăn ghép nhầm phim khác hoàn toàn ở nguồn khác chỉ vì trùng slug không dấu
     * (VD: Hoạt Hình 3D "Hoả Vượng" [hoa-vuong] vs phim bộ Việt Nam "Hoa Vương" [hoa-vuong] hay "Hoa Vương Hải Tặc").
     */
    fun isCompatibleCrossSourceDetail(
        expectedMovie: DonghuaMovie?,
        candidateTitle: String?,
        candidateOriginTitle: String? = null,
        candidateGenres: List<String> = emptyList(),
        candidateCountries: List<String> = emptyList(),
        candidateSourceId: String = ""
    ): Boolean {
        if (expectedMovie == null) return true
        if (candidateSourceId.isNotBlank()) {
            val sameOriginSource = expectedMovie.sources.any { it.equals(candidateSourceId, ignoreCase = true) } ||
                expectedMovie.wpSources?.any { it.sourceName.equals(candidateSourceId, ignoreCase = true) } == true
            if (sameOriginSource) return true
        }

        if (!candidateTitle.isNullOrBlank() &&
            !isExactCrossSourceTitleMatch(
                expectedTitle = expectedMovie.title,
                candidateTitle = candidateTitle,
                candidateOriginTitle = candidateOriginTitle,
                expectedOriginTitle = expectedMovie.originalTitle
            )
        ) {
            return false
        }

        val expIsAnim = isAnimationGenreList(expectedMovie.genres, expectedMovie.sources, expectedMovie.studio)
        if (expIsAnim) {
            if (isNonAnimationLiveActionHint(candidateGenres, candidateCountries, candidateSourceId)) {
                return false
            }
        } else if (candidateSourceId.equals("YanHH3D", ignoreCase = true) ||
            candidateSourceId.equals("YanHH3DNow", ignoreCase = true)
        ) {
            return false
        }
        return true
    }

    private fun baseSlugWithoutAudioSuffix(slugKey: String): String {
        return slugKey
            .replace(Regex("-(thuyet-minh|long-tieng|vietsub|tieng-viet|ban-dep|full|4k|fhd|uhd|hd|tm|lt|vs)+$"), "")
            .trim('-')
    }

    internal fun baseSlugWithoutSeasonOrAudio(slugKey: String): String {
        return baseSlugWithoutAudioSuffix(slugKey)
            .replace(Regex("-(?:(?:phan|mua|season|part|ss)-?\\d+|s\\d{1,2}|(?:first|second|third|fourth|fifth|1st|2nd|3rd|\\d+th|final)-season|(?:19|20)\\d{2})+$"), "")
            .trim('-')
    }

    internal fun canonicalTitleKey(title: String?): String {
        val stripped = title.orEmpty()
            .replace(AUDIO_PARENS_REGEX, " ")
            .replace(TRAILING_YEAR_PARENS_REGEX, " ")
        val norm = VietnameseSearch.removeVietnameseTones(stripped)
            .replace(Regex("(?:[-–:/]?\\s*\\b(?:thuyet minh|long tieng|vietsub|tieng viet|ban dep|uncut|full|fhd|uhd|4k)\\b)+\\s*$"), " ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        return norm
    }

    internal fun stripSeasonAndAudioTags(title: String?): String {
        var cur = title.orEmpty()
            .replace(AUDIO_PARENS_REGEX, " ")
            .replace(SEASON_PARENS_REGEX, " ")
            .replace(TRAILING_YEAR_PARENS_REGEX, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        // Lặp tối đa 2 lần để bóc cả các hậu tố nối tiếp như "Ten Phim - Phần 2 (Thuyết Minh)"
        repeat(2) {
            cur = cur.replace(SEASON_TRAILING_REGEX, "")
                .replace(SEASON_PARENS_REGEX, " ")
                .replace(AUDIO_PARENS_REGEX, " ")
                .replace(Regex("[\\s\\-–:]+$"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
        return cur
    }

    internal fun seriesCanonicalKey(title: String?): String {
        return canonicalTitleKey(stripSeasonAndAudioTags(title))
    }

    internal fun extractSeasonNumber(title: String?, slug: String? = null): Int? {
        val t = title.orEmpty()
        val mTitle = SEASON_CAPTURE_TITLE_REGEX.findAll(t).lastOrNull()
        if (mTitle != null) {
            val n = mTitle.groupValues[1].ifEmpty { mTitle.groupValues[2] }.toIntOrNull()
            if (n != null && n in 1..99) return n
        }
        val lowTitle = t.lowercase()
        when {
            lowTitle.contains("second season") || lowTitle.contains("2nd season") -> return 2
            lowTitle.contains("third season") || lowTitle.contains("3rd season") -> return 3
            lowTitle.contains("fourth season") || lowTitle.contains("4th season") -> return 4
            lowTitle.contains("fifth season") || lowTitle.contains("5th season") -> return 5
            lowTitle.contains("first season") || lowTitle.contains("1st season") -> return 1
        }
        val s = slug.orEmpty().lowercase()
        val mSlug = SEASON_CAPTURE_SLUG_REGEX.findAll(s).lastOrNull()
        if (mSlug != null) {
            val n = mSlug.groupValues[1].ifEmpty { mSlug.groupValues[2] }.toIntOrNull()
            if (n != null && n in 1..99) return n
        }
        if (s.endsWith("-second-season") || s.endsWith("-2nd-season")) return 2
        if (s.endsWith("-third-season") || s.endsWith("-3rd-season")) return 3
        return null
    }

    internal fun hasExplicitSeasonHint(query: String?): Boolean {
        val norm = VietnameseSearch.removeVietnameseTones(query.orEmpty()).trim()
        if (norm.isEmpty()) return false
        return Regex("""\b(?:phan|mua|season|part|ss)\s*\d+\b|\bs\d{1,2}\b|\b\d{1,2}$""").containsMatchIn(norm)
    }

    private fun extractYearHint(movie: DonghuaMovie): Int? {
        return Regex("""\b((?:19|20)\d{2})\b""").find(movie.studio)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun mergeSeriesRepresentative(existing: DonghuaMovie, incoming: DonghuaMovie): DonghuaMovie {
        val existingLive = !isDeadOrBlankPoster(existing.poster)
        val incomingLive = !isDeadOrBlankPoster(incoming.poster)
        val existingSeason = extractSeasonNumber(existing.title, existing.slug) ?: 0
        val incomingSeason = extractSeasonNumber(incoming.title, incoming.slug) ?: 0
        val preferIncoming = when {
            !existingLive && incomingLive -> true
            existingLive && !incomingLive -> false
            incomingSeason != existingSeason -> incomingSeason > existingSeason
            else -> incoming.latestEp > existing.latestEp && existing.latestEp <= 1
        }
        val winner = if (preferIncoming) incoming else existing
        val loser = if (preferIncoming) existing else incoming
        val wpMap = LinkedHashMap<String, WpSourceRef>()
        (winner.wpSources.orEmpty() + loser.wpSources.orEmpty()).forEach { ws ->
            wpMap["${ws.baseUrl}_${ws.postId}_${ws.url}"] = ws
        }
        val chosenPoster = when {
            !isDeadOrBlankPoster(winner.poster) -> winner.poster
            !isDeadOrBlankPoster(loser.poster) -> loser.poster
            else -> winner.poster.ifBlank { loser.poster }
        }
        val chosenThumb = when {
            !isDeadOrBlankPoster(winner.thumb) -> winner.thumb
            !isDeadOrBlankPoster(loser.thumb) -> loser.thumb
            chosenPoster.isNotBlank() -> chosenPoster
            else -> winner.thumb
        }
        return winner.copy(
            poster = chosenPoster,
            thumb = chosenThumb,
            wpSources = if (wpMap.isNotEmpty()) wpMap.values.toList() else winner.wpSources,
            description = winner.description?.takeIf { it.isNotBlank() } ?: loser.description,
            genres = (winner.genres + loser.genres).distinct(),
            sources = (winner.sources + loser.sources).distinct(),
            audioModes = (winner.audioModes + loser.audioModes).distinct()
        )
    }

    /**
     * Gom các phần (Phần 1..Phần N / Mùa 1..N / Season 1..N) của cùng một bộ phim thuộc [onlyForSourceId]
     * thành 1 thẻ đại diện duy nhất (ưu tiên phần mới nhất / poster sống) để tránh lặp hàng loạt trên lưới.
     */
    fun collapseSeriesDuplicates(
        movies: List<DonghuaMovie>,
        onlyForSourceId: String? = KKPhimSourceProvider.SOURCE_ID
    ): List<DonghuaMovie> {
        if (movies.size <= 1) return movies
        val out = ArrayList<DonghuaMovie>(movies.size)
        val seriesKeyToIndices = HashMap<String, MutableList<Int>>()
        val baseSlugToIndices = HashMap<String, MutableList<Int>>()
        val origPosterToIndices = HashMap<String, MutableList<Int>>()

        fun addIndex(map: HashMap<String, MutableList<Int>>, key: String, idx: Int) {
            if (key.isEmpty()) return
            val list = map.getOrPut(key) { ArrayList(2) }
            if (!list.contains(idx)) list.add(idx)
        }

        for (movie in movies) {
            val eligible = onlyForSourceId == null ||
                movie.sources.any { it.equals(onlyForSourceId, ignoreCase = true) }
            if (!eligible) {
                out.add(movie)
                continue
            }
            val slugKey = canonicalSlugKey(movie)
            val baseSlug = baseSlugWithoutSeasonOrAudio(slugKey)
            val seriesKey = seriesCanonicalKey(movie.title)
            val origKey = seriesCanonicalKey(movie.originalTitle)
            val titleKey = canonicalTitleKey(movie.title)
            val hasSeasonTag = extractSeasonNumber(movie.title, slugKey) != null ||
                (seriesKey.isNotEmpty() && seriesKey != titleKey)
            val origPosterKey = if (origKey.length >= 6 && !isDeadOrBlankPoster(movie.poster)) {
                "$origKey|${movie.poster.trim()}"
            } else ""

            val candidates = LinkedHashSet<Int>()
            if (seriesKey.length >= 4) seriesKeyToIndices[seriesKey]?.let { candidates.addAll(it) }
            if (baseSlug.length >= 4) baseSlugToIndices[baseSlug]?.let { candidates.addAll(it) }
            if (origPosterKey.isNotEmpty()) origPosterToIndices[origPosterKey]?.let { candidates.addAll(it) }

            val curYear = extractYearHint(movie)
            var matchedIdx: Int? = null
            for (idx in candidates) {
                val existing = out.getOrNull(idx) ?: continue
                val prevSlug = canonicalSlugKey(existing)
                val prevBaseSlug = baseSlugWithoutSeasonOrAudio(prevSlug)
                val prevSeriesKey = seriesCanonicalKey(existing.title)
                val prevTitleKey = canonicalTitleKey(existing.title)
                val prevHasSeasonTag = extractSeasonNumber(existing.title, prevSlug) != null ||
                    (prevSeriesKey.isNotEmpty() && prevSeriesKey != prevTitleKey)
                val prevYear = extractYearHint(existing)
                val hugeYearGapWithoutSeason = prevYear != null && curYear != null &&
                    kotlin.math.abs(prevYear - curYear) > 15 &&
                    (!prevHasSeasonTag || !hasSeasonTag)
                val identityMatches = prevHasSeasonTag || hasSeasonTag ||
                    (baseSlug.isNotEmpty() && prevBaseSlug == baseSlug) ||
                    (existing.poster.isNotBlank() && existing.poster == movie.poster)
                if (!hugeYearGapWithoutSeason && identityMatches) {
                    matchedIdx = idx
                    break
                }
            }

            if (matchedIdx != null) {
                out[matchedIdx] = mergeSeriesRepresentative(out[matchedIdx], movie)
                if (seriesKey.length >= 4) addIndex(seriesKeyToIndices, seriesKey, matchedIdx)
                if (baseSlug.length >= 4) addIndex(baseSlugToIndices, baseSlug, matchedIdx)
                if (origPosterKey.isNotEmpty()) addIndex(origPosterToIndices, origPosterKey, matchedIdx)
            } else {
                val newIdx = out.size
                out.add(movie)
                if (seriesKey.length >= 4) addIndex(seriesKeyToIndices, seriesKey, newIdx)
                if (baseSlug.length >= 4) addIndex(baseSlugToIndices, baseSlug, newIdx)
                if (origPosterKey.isNotEmpty()) addIndex(origPosterToIndices, origPosterKey, newIdx)
            }
        }
        return out
    }

    private fun mergeMoviePair(existing: DonghuaMovie, incoming: DonghuaMovie): DonghuaMovie {
        val existingDead = isDeadOrBlankPoster(existing.poster)
        val incomingLive = !isDeadOrBlankPoster(incoming.poster)
        val preferIncomingIdentity = existingDead && incomingLive
        val chosenPoster = when {
            existingDead && incomingLive -> incoming.poster
            !existingDead -> existing.poster
            !incoming.poster.isBlank() -> incoming.poster
            else -> ""
        }
        val chosenThumb = when {
            !isDeadOrBlankPoster(existing.thumb) -> existing.thumb
            !isDeadOrBlankPoster(incoming.thumb) -> incoming.thumb
            chosenPoster.isNotBlank() -> chosenPoster
            else -> existing.thumb
        }
        val wpMap = LinkedHashMap<String, WpSourceRef>()
        (existing.wpSources.orEmpty() + incoming.wpSources.orEmpty()).forEach { ws ->
            wpMap["${ws.baseUrl}_${ws.postId}_${ws.url}"] = ws
        }
        return existing.copy(
            id = if (preferIncomingIdentity) incoming.id else existing.id,
            slug = if (preferIncomingIdentity) incoming.slug ?: existing.slug else existing.slug ?: incoming.slug,
            title = if (preferIncomingIdentity) incoming.title else existing.title,
            originalTitle = if (preferIncomingIdentity) incoming.originalTitle else existing.originalTitle,
            studio = if (preferIncomingIdentity) incoming.studio else existing.studio,
            poster = chosenPoster,
            thumb = chosenThumb,
            yanPostId = incoming.yanPostId ?: existing.yanPostId,
            yanUrl = incoming.yanUrl ?: existing.yanUrl,
            customWebUrl = existing.customWebUrl ?: incoming.customWebUrl,
            wpSources = if (wpMap.isNotEmpty()) wpMap.values.toList() else null,
            statusLabel = existing.statusLabel ?: incoming.statusLabel,
            latestEp = maxOf(existing.latestEp, incoming.latestEp),
            totalEp = maxOf(existing.totalEp, incoming.totalEp),
            description = existing.description?.takeIf { it.isNotBlank() } ?: incoming.description,
            genres = (existing.genres + incoming.genres).distinct(),
            sources = (existing.sources + incoming.sources).distinct(),
            audioModes = (existing.audioModes + incoming.audioModes).distinct()
        )
    }

    fun mergeMovieLists(lists: List<List<DonghuaMovie>>): List<DonghuaMovie> {
        val resultsMap = LinkedHashMap<String, DonghuaMovie>()
        val idToKey = HashMap<String, String>()
        val baseSlugToKey = HashMap<String, String>()
        val titleToKey = HashMap<String, String>()
        for (list in lists) {
            for (movie in list) {
                val idKey = movie.id.trim().lowercase()
                val slugKey = canonicalSlugKey(movie)
                val baseSlug = baseSlugWithoutAudioSuffix(slugKey)
                val titleKey = canonicalTitleKey(movie.title)
                val origKey = canonicalTitleKey(movie.originalTitle)
                val matchedKey = when {
                    resultsMap.containsKey(slugKey) -> slugKey
                    idKey.isNotEmpty() && idToKey.containsKey(idKey) -> idToKey.getValue(idKey)
                    baseSlug.isNotEmpty() && baseSlugToKey[baseSlug]?.let { existingK ->
                        val prev = resultsMap[existingK]
                        prev != null && (titleKey.isEmpty() || canonicalTitleKey(prev.title) == titleKey)
                    } == true -> baseSlugToKey.getValue(baseSlug)
                    titleKey.isNotEmpty() && titleToKey[titleKey]?.let { existingK ->
                        val prev = resultsMap[existingK]
                        val sameSource = prev != null && prev.sources.any { ps ->
                            movie.sources.any { ms -> ps.equals(ms, ignoreCase = true) }
                        }
                        prev != null && (
                            isDeadOrBlankPoster(prev.poster) ||
                                isDeadOrBlankPoster(movie.poster) ||
                                prev.slug == movie.slug ||
                                baseSlugWithoutAudioSuffix(canonicalSlugKey(prev)) == baseSlug ||
                                sameSource ||
                                titleKey.length >= 6 ||
                                (origKey.isNotEmpty() && origKey == canonicalTitleKey(prev.originalTitle)) ||
                                (prev.poster.isNotBlank() && prev.poster == movie.poster)
                            )
                    } == true -> titleToKey.getValue(titleKey)
                    else -> slugKey
                }
                val existing = resultsMap[matchedKey]
                if (existing == null) {
                    resultsMap[matchedKey] = movie
                    if (idKey.isNotEmpty() && !idToKey.containsKey(idKey)) {
                        idToKey[idKey] = matchedKey
                    }
                    if (baseSlug.isNotEmpty() && !baseSlugToKey.containsKey(baseSlug)) {
                        baseSlugToKey[baseSlug] = matchedKey
                    }
                    if (titleKey.isNotEmpty() && !titleToKey.containsKey(titleKey)) {
                        titleToKey[titleKey] = matchedKey
                    }
                } else {
                    resultsMap[matchedKey] = mergeMoviePair(existing, movie)
                }
            }
        }
        return resultsMap.values.toList()
    }

    suspend fun fetchCategoriesForSource(
        sourceId: String,
        forceRefresh: Boolean = false
    ): List<GenreItem> {
        val cacheKey = "cats_v6_$sourceId"
        if (!forceRefresh) {
            getCached<List<GenreItem>>(cacheKey)?.let { if (it.isNotEmpty()) return normalizeLeadingGenre(it) }
        }

        if (sourceId == Phim500SourceProvider.SOURCE_ID) {
            val cats = Phim500SourceProvider.fetchCategoriesForApp(forceRefresh = forceRefresh)
            if (cats.isNotEmpty()) {
                val normalized = normalizeLeadingGenre(cats)
                setCached(cacheKey, normalized, CAT_CACHE_TTL_MS)
                return normalized
            }
        }
        if (sourceId == NguonCSourceProvider.SOURCE_ID) {
            val cats = NguonCSourceProvider.fetchCategoriesForApp(forceRefresh = forceRefresh)
            if (cats.isNotEmpty()) {
                val normalized = normalizeLeadingGenre(cats)
                setCached(cacheKey, normalized, CAT_CACHE_TTL_MS)
                return normalized
            }
        }
        if (sourceId == KKPhimSourceProvider.SOURCE_ID) {
            val cats = KKPhimSourceProvider.fetchCategoriesForApp(forceRefresh = forceRefresh)
            if (cats.isNotEmpty()) {
                val normalized = normalizeLeadingGenre(cats)
                setCached(cacheKey, normalized, CAT_CACHE_TTL_MS)
                return normalized
            }
        }
        if (sourceId == "YanHH3DNow") {
            val cats = YanHh3dNowScraper.fetchCategories(
                YanHh3dNowScraper.YAN_NOW_BASE,
                "YanHH3D Now",
                forceRefresh = forceRefresh
            )
            if (cats.isNotEmpty()) {
                val normalized = normalizeLeadingGenre(cats)
                setCached(cacheKey, normalized, CAT_CACHE_TTL_MS)
                return normalized
            }
        }
        if (sourceId == "YanHH3D") {
            val tax = YanHh3dScraper.fetchTaxonomies(
                YanHh3dScraper.YAN_BASE,
                forceRefresh = forceRefresh
            )
            if (tax.genres.isNotEmpty()) {
                val normalized = normalizeLeadingGenre(tax.genres)
                setCached(cacheKey, normalized, CAT_CACHE_TTL_MS)
                return normalized
            }
        }
        return normalizeLeadingGenre(InitialData.GENRES_DATA)
    }

    suspend fun fetchGenrePage(
        sourceId: String,
        genre: GenreItem,
        page: Int = 1,
        limit: Int = 30,
        forceRefresh: Boolean = false
    ): CatalogPageResult {
        val cacheKey = "src_genre_page_v7_${sourceId}_${genre.id}_${genre.sourceSlug ?: ""}_${genre.wpCategoryId ?: ""}_${genre.wpStatusId ?: ""}_$page"
        if (!forceRefresh) {
            getCached<CatalogPageResult>(cacheKey)?.let { if (it.movies.isNotEmpty()) return it }
        }

        return try {
            val topicSlug = genre.sourceSlug ?: ""
            val result: CatalogPageResult = if (sourceId == Phim500SourceProvider.SOURCE_ID) {
                Phim500SourceProvider.fetchGenreCatalogForApp(genre, page)
            } else if (sourceId == NguonCSourceProvider.SOURCE_ID) {
                NguonCSourceProvider.fetchGenreCatalogForApp(genre, page)
            } else if (sourceId == KKPhimSourceProvider.SOURCE_ID) {
                KKPhimSourceProvider.fetchGenreCatalogForApp(genre, page)
            } else if (sourceId == "YanHH3DNow") {
                resolveNowTopicPage(topicSlug, genre.id, page, forceRefresh)
            } else if (topicSlug == "yanhh3d-moi-cap-nhat" || topicSlug == "top-yanhh3d-xem-nhieu") {
                val wpPage = YanHh3dScraper.fetchArchiveHtmlPage(
                    baseUrl = YanHh3dScraper.YAN_BASE,
                    path = topicSlug,
                    sourceName = "YanHH3D",
                    page = page,
                    forcedGenre = genre.id,
                    bypassCache = forceRefresh || topicSlug == "top-yanhh3d-xem-nhieu"
                )
                CatalogPageResult(
                    movies = wpPage.movies,
                    page = page,
                    totalPages = wpPage.totalPages.coerceAtLeast(if (wpPage.movies.isNotEmpty()) page else 1)
                )
            } else if (topicSlug.startsWith("topic:")) {
                resolveYanTopicPage(topicSlug, genre.id, page, limit, forceRefresh)
            } else {
                val postOptsId = if (topicSlug.startsWith("post_options:")) {
                    topicSlug.substringAfter("post_options:").toIntOrNull()
                } else null
                val res = YanHh3dScraper.fetchMovies(
                    baseUrl = YanHh3dScraper.YAN_BASE,
                    sourceName = "YanHH3D",
                    page = page,
                    perPage = limit,
                    categoryId = genre.wpCategoryId ?: genre.yanCategoryId,
                    statusId = genre.wpStatusId ?: genre.yanStatusId,
                    postOptionsId = postOptsId
                )
                val tagged = res.movies.map { m ->
                    if (genre.id != "Tất cả" &&
                        genre.id != "Đang chiếu" &&
                        genre.id != "Hoàn thành" &&
                        genre.id != "Đề Cử Hot" &&
                        !m.genres.contains(genre.id)
                    ) {
                        m.copy(genres = listOf(genre.id) + m.genres)
                    } else m
                }
                CatalogPageResult(
                    movies = tagged,
                    page = page,
                    totalPages = res.totalPages.coerceAtLeast(if (tagged.isNotEmpty()) page else 1)
                )
            }
            if (result.movies.isNotEmpty()) setCached(cacheKey, result, CAT_CACHE_TTL_MS)
            result
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            CatalogPageResult(emptyList(), page, 1)
        }
    }

    private suspend fun resolveNowTopicPage(
        topicSlug: String,
        genreLabel: String,
        page: Int,
        forceRefresh: Boolean
    ): CatalogPageResult {
        val base = YanHh3dNowScraper.YAN_NOW_BASE
        val src = "YanHH3D Now"
        return when (topicSlug) {
            "topic:phim-hot" -> {
                val topHot = if (page == 1) {
                    runCatching { YanHh3dNowScraper.fetchRealtimeTrendingTop10(base, src) }.getOrDefault(emptyList())
                } else emptyList()
                val latest = YanHh3dNowScraper.fetchMoviesByPath(
                    "moi-cap-nhat",
                    page,
                    base,
                    src,
                    forcedGenre = genreLabel,
                    bypassCache = forceRefresh || page == 1
                )
                val merged = mergeCatalogPages(
                    topHot.map { m -> m.copy(genres = (listOf(genreLabel) + m.genres).distinct()) },
                    latest.movies
                )
                CatalogPageResult(merged, page, latest.totalPages.coerceAtLeast(1))
            }
            "topic:phim-chieu-rap" -> {
                val ova = YanHh3dNowScraper.fetchMoviesByPath("phim-le", page, base, src, genreLabel, forceRefresh)
                val matched = if (page == 1 && ova.movies.isEmpty()) {
                    YanHh3dNowScraper.searchMovies("movie", base, src).map {
                        it.copy(genres = (listOf(genreLabel) + it.genres).distinct())
                    }
                } else ova.movies
                CatalogPageResult(matched, page, ova.totalPages.coerceAtLeast(1))
            }
            "topic:phim-bo" -> {
                val series = YanHh3dNowScraper.fetchMoviesByPath("dang-chieu", page, base, src, genreLabel, forceRefresh)
                CatalogPageResult(series.movies, page, series.totalPages.coerceAtLeast(1))
            }
            "topic:phim-hanh-dong" -> coroutineScope {
                val kfDef = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/hhkungfu", page, base, src, genreLabel, forceRefresh) }
                val khDef = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/kiem-hiep", page, base, src, genreLabel, forceRefresh) }
                val kf = kfDef.await()
                val kh = khDef.await()
                val merged = mergeCatalogPages(kf.movies, kh.movies)
                CatalogPageResult(merged, page, maxOf(kf.totalPages, kh.totalPages, 1))
            }
            "topic:tinh-cam" -> coroutineScope {
                val ctDef = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/co-trang", page, base, src, genreLabel, forceRefresh) }
                val hdDef = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/hien-dai", page, base, src, genreLabel, forceRefresh) }
                val ct = ctDef.await()
                val hd = hdDef.await()
                val merged = mergeCatalogPages(hd.movies, ct.movies)
                CatalogPageResult(merged, page, maxOf(ct.totalPages, hd.totalPages, 1))
            }
            else -> {
                val nowPage = YanHh3dNowScraper.fetchMoviesByPath(
                    path = topicSlug.ifBlank { "moi-cap-nhat" },
                    page = page,
                    baseUrl = base,
                    sourceName = src,
                    forcedGenre = genreLabel,
                    bypassCache = forceRefresh
                )
                CatalogPageResult(
                    movies = nowPage.movies,
                    page = page,
                    totalPages = nowPage.totalPages.coerceAtLeast(if (nowPage.movies.isNotEmpty()) page else 1)
                )
            }
        }
    }

    private suspend fun resolveYanTopicPage(
        topicSlug: String,
        genreLabel: String,
        page: Int,
        limit: Int,
        forceRefresh: Boolean
    ): CatalogPageResult {
        val base = YanHh3dScraper.YAN_BASE
        val src = "YanHH3D"
        return when (topicSlug) {
            "topic:phim-chieu-rap", "topic:phim-le" -> {
                val arch = YanHh3dScraper.fetchArchiveHtmlPage(base, "yanhh3d-moi-cap-nhat", src, page, genreLabel, forceRefresh)
                val singleEp = arch.movies.filter { it.totalEp <= 2 }
                val list = (if (singleEp.size >= 3) singleEp else arch.movies).map {
                    it.copy(genres = (listOf(genreLabel) + it.genres).distinct())
                }
                CatalogPageResult(list, page, arch.totalPages)
            }
            "topic:phim-bo" -> {
                val wp = YanHh3dScraper.fetchMovies(base, src, page, limit)
                val list = wp.movies.filter { it.totalEp > 1 || it.latestEp > 1 }.ifEmpty { wp.movies }.map {
                    it.copy(genres = (listOf(genreLabel) + it.genres).distinct())
                }
                CatalogPageResult(list, page, wp.totalPages.coerceAtLeast(1))
            }
            "topic:phim-hanh-dong" -> {
                val wp = YanHh3dScraper.fetchMovies(base, src, page, limit, categoryId = 23)
                val list = wp.movies.map { it.copy(genres = (listOf(genreLabel) + it.genres).distinct()) }
                CatalogPageResult(list, page, wp.totalPages.coerceAtLeast(1))
            }
            "topic:tinh-cam" -> {
                val wp = YanHh3dScraper.fetchMovies(base, src, page, limit, categoryId = 15)
                val list = wp.movies.map { it.copy(genres = (listOf(genreLabel) + it.genres).distinct()) }
                CatalogPageResult(list, page, wp.totalPages.coerceAtLeast(1))
            }
            else -> {
                val wp = YanHh3dScraper.fetchMovies(base, src, page, limit)
                CatalogPageResult(wp.movies, page, wp.totalPages.coerceAtLeast(1))
            }
        }
    }

    suspend fun fetchBySourceAndGenre(
        sourceId: String,
        genre: GenreItem,
        page: Int = 1,
        limit: Int = 30
    ): List<DonghuaMovie> = fetchGenrePage(sourceId, genre, page, limit).movies

    suspend fun fetchDonghuaPage(
        page: Int = 1,
        limit: Int = 30,
        preferredSourceId: String = "YanHH3DNow",
        bypassCache: Boolean = false
    ): CatalogPageResult {
        val cacheKey = "page_src_v5_${preferredSourceId}_${page}_$limit"
        if (!bypassCache) {
            getCached<CatalogPageResult>(cacheKey)?.let { if (it.movies.isNotEmpty()) return it }
        }

        val primary = runCatching {
            when (preferredSourceId) {
                Phim500SourceProvider.SOURCE_ID -> Phim500SourceProvider.fetchHomeCatalogForApp(page)
                NguonCSourceProvider.SOURCE_ID -> NguonCSourceProvider.fetchHomeCatalogForApp(page)
                KKPhimSourceProvider.SOURCE_ID -> KKPhimSourceProvider.fetchHomeCatalogForApp(page)
                "YanHH3D" -> {
                    val res = YanHh3dScraper.fetchMovies(YanHh3dScraper.YAN_BASE, "YanHH3D", page, limit, bypassCache = bypassCache)
                    CatalogPageResult(res.movies, page, res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1))
                }
                else -> {
                    val res = YanHh3dNowScraper.fetchMoviesByPath("moi-cap-nhat", page, bypassCache = bypassCache)
                    CatalogPageResult(res.movies, page, res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1))
                }
            }
        }.getOrDefault(CatalogPageResult(emptyList(), page, 1))

        if (primary.movies.isNotEmpty()) {
            setCached(cacheKey, primary)
            return primary
        }
        if (page > 1) return CatalogPageResult(emptyList(), page, page)

        val fallback = runCatching {
            if (preferredSourceId == "YanHH3D") {
                val res = YanHh3dNowScraper.fetchMoviesByPath("moi-cap-nhat", page, bypassCache = bypassCache)
                CatalogPageResult(res.movies, page, res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1))
            } else {
                val res = YanHh3dScraper.fetchMovies(YanHh3dScraper.YAN_BASE, "YanHH3D", page, limit, bypassCache = bypassCache)
                CatalogPageResult(res.movies, page, res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1))
            }
        }.getOrDefault(CatalogPageResult(emptyList(), page, 1))

        if (fallback.movies.isNotEmpty()) {
            setCached(cacheKey, fallback)
        }
        return fallback
    }

    /**
     * Đồng bộ trực tiếp danh sách phim theo Trạng thái (Đang chiếu / Hoàn thành / Phim lẻ) từ nguồn đang chọn.
     */
    suspend fun fetchStatusCatalogPage(
        sourceId: String,
        statusFilter: CatalogStatusFilter,
        page: Int = 1
    ): CatalogPageResult {
        if (statusFilter == CatalogStatusFilter.ALL) {
            return fetchDonghuaPage(page, 30, sourceId)
        }
        if (statusFilter == CatalogStatusFilter.SINGLE) {
            return runCatching {
                val rawPage = when (sourceId) {
                    "YanHH3DNow" -> {
                        val single = YanHh3dNowScraper.fetchMoviesByPath(
                            path = "phim-le",
                            page = page,
                            baseUrl = YanHh3dNowScraper.YAN_NOW_BASE,
                            sourceName = "YanHH3D Now",
                            forcedGenre = "Phim Lẻ",
                            bypassCache = page == 1
                        )
                        val used = if (single.movies.isNotEmpty()) single else YanHh3dNowScraper.fetchMoviesByPath(
                            path = "phim-chieu-rap",
                            page = page,
                            baseUrl = YanHh3dNowScraper.YAN_NOW_BASE,
                            sourceName = "YanHH3D Now",
                            forcedGenre = "Phim Lẻ",
                            bypassCache = page == 1
                        )
                        CatalogPageResult(
                            movies = used.movies,
                            page = page,
                            totalPages = used.totalPages.coerceAtLeast(if (used.movies.isNotEmpty()) page else 1)
                        )
                    }
                    "YanHH3D" -> resolveYanTopicPage("topic:phim-le", "Phim Lẻ", page, 30, forceRefresh = page == 1)
                    Phim500SourceProvider.SOURCE_ID -> Phim500SourceProvider.fetchGenreCatalogForApp(
                        GenreItem("Phim Lẻ", "Phim Lẻ", "film", sourceSlug = "phim-le"),
                        page
                    )
                    NguonCSourceProvider.SOURCE_ID -> NguonCSourceProvider.fetchGenreCatalogForApp(
                        GenreItem("Phim Lẻ", "Phim Lẻ", "film", sourceSlug = "danh-sach/phim-le"),
                        page
                    )
                    KKPhimSourceProvider.SOURCE_ID -> KKPhimSourceProvider.fetchGenreCatalogForApp(
                        GenreItem("Phim Lẻ", "Phim Lẻ", "film", sourceSlug = "danh-sach/phim-le"),
                        page
                    )
                    else -> CatalogPageResult(emptyList(), page, 1)
                }
                val tagged = rawPage.movies.map { m ->
                    if (m.genres.any { it.contains("phim lẻ", true) || it.contains("ova", true) }) m
                    else m.copy(genres = (listOf("Phim Lẻ") + m.genres).distinct())
                }
                CatalogPageResult(
                    movies = tagged,
                    page = rawPage.page,
                    totalPages = rawPage.totalPages.coerceAtLeast(if (tagged.isNotEmpty()) page else 1)
                )
            }.getOrDefault(CatalogPageResult(emptyList(), page, 1))
        }
        val wantCompleted = statusFilter == CatalogStatusFilter.COMPLETED
        return runCatching {
            when (sourceId) {
                "YanHH3DNow" -> {
                    val path = if (wantCompleted) "hoan-thanh" else "dang-chieu"
                    val res = YanHh3dNowScraper.fetchMoviesByPath(
                        path = path,
                        page = page,
                        baseUrl = YanHh3dNowScraper.YAN_NOW_BASE,
                        sourceName = "YanHH3D Now",
                        forcedGenre = if (wantCompleted) "Hoàn thành" else "Đang chiếu",
                        bypassCache = page == 1
                    )
                    CatalogPageResult(
                        movies = res.movies,
                        page = page,
                        totalPages = res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1)
                    )
                }
                "YanHH3D" -> {
                    val res = if (wantCompleted) {
                        YanHh3dScraper.fetchMovies(
                            baseUrl = YanHh3dScraper.YAN_BASE,
                            sourceName = "YanHH3D",
                            page = page,
                            perPage = 30,
                            statusId = 12,
                            bypassCache = page == 1
                        )
                    } else {
                        YanHh3dScraper.fetchMovies(
                            baseUrl = YanHh3dScraper.YAN_BASE,
                            sourceName = "YanHH3D",
                            page = page,
                            perPage = 30,
                            bypassCache = page == 1
                        )
                    }
                    val filtered = res.movies.filter { CatalogQueryEngine.matchesStatusFilter(it, statusFilter) }
                    CatalogPageResult(filtered, page, res.totalPages.coerceAtLeast(1))
                }
                else -> {
                    val p1 = fetchDonghuaPage(page, 30, sourceId, bypassCache = page == 1)
                    val extra = if (page == 1 && p1.totalPages > 1) {
                        fetchDonghuaPage(2, 30, sourceId)
                    } else {
                        CatalogPageResult(emptyList(), page, p1.totalPages)
                    }
                    val combined = mergeCatalogPages(p1.movies, extra.movies)
                    val matched = combined.filter { CatalogQueryEngine.matchesStatusFilter(it, statusFilter) }
                    val finalMatched = if (sourceId == KKPhimSourceProvider.SOURCE_ID) {
                        collapseSeriesDuplicates(matched, onlyForSourceId = KKPhimSourceProvider.SOURCE_ID)
                    } else matched
                    CatalogPageResult(finalMatched, page, maxOf(p1.totalPages, 1))
                }
            }
        }.getOrDefault(CatalogPageResult(emptyList(), page, 1))
    }

    suspend fun fetchDonghuaList(
        page: Int = 1,
        limit: Int = 30,
        preferredSourceId: String = "YanHH3DNow"
    ): List<DonghuaMovie> = fetchDonghuaPage(page, limit, preferredSourceId).movies

    /**
     * Gộp trang phim mới vào danh sách hiện có, giữ nguyên thứ tự trước đó và khử trùng lặp theo slug/id/tên chuẩn hóa
     * (kèm gom các phần nối tiếp của cùng series trên KKPhim).
     */
    fun mergeCatalogPages(
        existing: List<DonghuaMovie>,
        incoming: List<DonghuaMovie>
    ): List<DonghuaMovie> {
        val merged = when {
            incoming.isEmpty() -> mergeMovieLists(listOf(existing))
            existing.isEmpty() -> mergeMovieLists(listOf(incoming))
            else -> mergeMovieLists(listOf(existing, incoming))
        }
        return collapseSeriesDuplicates(merged, onlyForSourceId = KKPhimSourceProvider.SOURCE_ID)
    }

    /**
     * Đồng bộ Top 10 BXH Thịnh Hành theo thời gian thực trực tiếp từ Nguồn chính đang hoạt động.
     */
    suspend fun fetchRealtimeTrendingTop10(preferredSourceId: String = "YanHH3DNow"): List<DonghuaMovie> {
        if (preferredSourceId == Phim500SourceProvider.SOURCE_ID) {
            val p500Top = runCatching {
                Phim500SourceProvider.fetchTrendingTop10ForApp()
            }.getOrDefault(emptyList())
            if (p500Top.isNotEmpty()) return p500Top
        }

        if (preferredSourceId == NguonCSourceProvider.SOURCE_ID) {
            val ncTop = runCatching {
                NguonCSourceProvider.fetchTrendingTop10ForApp()
            }.getOrDefault(emptyList())
            if (ncTop.isNotEmpty()) return ncTop
        }

        if (preferredSourceId == KKPhimSourceProvider.SOURCE_ID) {
            val kkTop = runCatching {
                KKPhimSourceProvider.fetchTrendingTop10ForApp()
            }.getOrDefault(emptyList())
            if (kkTop.isNotEmpty()) return kkTop
        }

        if (preferredSourceId == "YanHH3D") {
            val yanTop = runCatching {
                YanHh3dScraper.fetchArchiveHtmlMovies(
                    baseUrl = YanHh3dScraper.YAN_BASE,
                    path = "top-yanhh3d-xem-nhieu",
                    sourceName = "YanHH3D",
                    page = 1,
                    bypassCache = true
                ).take(10)
            }.getOrDefault(emptyList())
            if (yanTop.isNotEmpty()) return yanTop
            val spotlightFallback = runCatching {
                val html = YanHh3dEeSourceProvider.fetchPageHtml("${YanHh3dEeSourceProvider.YAN_EE_BASE}/")
                YanHh3dScraper.parseSpotlightHtml(html, YanHh3dEeSourceProvider.YAN_EE_BASE, "YanHH3D VIP").take(10)
            }.getOrDefault(emptyList())
            if (spotlightFallback.isNotEmpty()) return spotlightFallback
        }

        val nowTop = runCatching {
            YanHh3dNowScraper.fetchRealtimeTrendingTop10(
                baseUrl = YanHh3dNowScraper.YAN_NOW_BASE,
                sourceName = "YanHH3D Now"
            ).take(10)
        }.getOrDefault(emptyList())
        if (nowTop.isNotEmpty()) return nowTop

        return runCatching {
            YanHh3dScraper.fetchArchiveHtmlMovies(
                baseUrl = YanHh3dScraper.YAN_BASE,
                path = "top-yanhh3d-xem-nhieu",
                sourceName = "YanHH3D",
                page = 1,
                bypassCache = true
            ).take(10)
        }.getOrDefault(emptyList())
    }

    suspend fun fetchMovieDetail(
        slug: String,
        movie: DonghuaMovie? = null
    ): MovieDetailResult = fetchMovieDetailFast(slug, movie, 1, null)

    /**
     * Fast-Path: Gọi song song tất cả nguồn, nhưng ngay khi nguồn ưu tiên trả về máy chủ HLS trực tiếp
     * thì bắn `onFastReady` tức thì (~300-800ms) để Player phát ngay không phải đợi nguồn dự phòng chậm.
     */
    suspend fun fetchMovieDetailFast(
        slug: String,
        movie: DonghuaMovie? = null,
        targetEpisode: Int = 1,
        onFastReady: (suspend (MovieDetailResult) -> Unit)? = null
    ): MovieDetailResult {
        if (slug.isBlank() && movie?.yanUrl.isNullOrBlank() && movie?.wpSources.isNullOrEmpty() && movie?.customWebUrl.isNullOrBlank()) {
            return MovieDetailResult()
        }

        val allSources = runCatching { PrefsStore.getSources() }.getOrDefault(InitialData.DEFAULT_BUILT_IN_SOURCES)
        val enabledIds = allSources.filter { it.enabled }.map { it.id }.sorted().joinToString(",")
        val cwSig = movie?.customWebUrl.orEmpty()
        val cacheKey = "detail_v7_${slug.ifBlank { movie?.id ?: "" }}_${enabledIds.hashCode()}_${cwSig.hashCode()}"
        getCached<MovieDetailResult>(cacheKey)?.let { cached ->
            if (cached.serverGroups.isNotEmpty()) {
                onFastReady?.invoke(cached)
                return cached
            }
        }

        val isExpectedAnim = movie == null || isAnimationGenreList(movie.genres, movie.sources, movie.studio)

        val isPhim500Movie = movie?.sources?.contains(Phim500SourceProvider.SOURCE_ID) == true ||
            movie?.sources?.contains(Phim500SourceProvider.SOURCE_NAME) == true ||
            movie?.wpSources?.any { it.baseUrl.contains("500phim.net", ignoreCase = true) } == true
        val isPhim500Enabled = allSources.any { it.id == Phim500SourceProvider.SOURCE_ID && it.enabled }

        val isNguonCMovie = movie?.sources?.contains(NguonCSourceProvider.SOURCE_ID) == true ||
            movie?.wpSources?.any { it.baseUrl.contains("nguonc.com", ignoreCase = true) } == true
        val isNguonCEnabled = allSources.any { it.id == NguonCSourceProvider.SOURCE_ID && it.enabled }

        val isKkPhimMovie = movie?.sources?.contains(KKPhimSourceProvider.SOURCE_ID) == true ||
            movie?.wpSources?.any {
                it.baseUrl.contains("kkphim", ignoreCase = true) || it.baseUrl.contains("phimapi.com", ignoreCase = true)
            } == true
        val isKkPhimEnabled = allSources.any { it.id == KKPhimSourceProvider.SOURCE_ID && it.enabled }

        val isYanNowMovie = movie?.sources?.any { it.contains("YanHH3D Now", true) || it == "YanHH3DNow" } == true ||
            YanHh3dNowScraper.isYanNowUrl(movie?.yanUrl) ||
            movie?.wpSources?.any { YanHh3dNowScraper.isYanNowUrl(it.baseUrl) } == true
        val isYanNowEnabled = allSources.any { it.id == "YanHH3DNow" && it.enabled }

        val isYanMovie = movie?.sources?.any { it.contains("YanHH3D VIP", true) || it == "YanHH3D" } == true ||
            com.hoathinh3d.donghua.core.RemoteSourceConfig.isYanEeUrl(movie?.yanUrl) ||
            movie?.wpSources?.any { com.hoathinh3d.donghua.core.RemoteSourceConfig.isYanEeUrl(it.baseUrl) } == true
        val isYanEnabled = allSources.any { it.id == "YanHH3D" && it.enabled }

        return coroutineScope {
            val mergeMutex = Mutex()
            val serverGroups = mutableListOf<ServerGroup>()
            var description = movie?.description.orEmpty()
            var poster = movie?.poster.orEmpty()
            var totalEp = 0
            var latestEp = 0
            var fastEmitted = false
            val willQueryYanNow = (isYanNowMovie || isYanNowEnabled) && (isYanNowMovie || isExpectedAnim)
            var yanNowDone = !willQueryYanNow
            val prefAudio = runCatching { PrefsStore.getSettings().defaultAudio }.getOrDefault("Thuyết Minh")

            suspend fun maybeEmitFastReady(force: Boolean = false) {
                if (onFastReady == null || fastEmitted) return
                val snapshot: MovieDetailResult? = mergeMutex.withLock {
                    if (fastEmitted || !serverGroups.any {
                            isDirectStreamServer(it) && !isTrailerServerName(it.serverName)
                        }
                    ) return@withLock null
                    val wantDubbed = prefAudio == "Thuyết Minh"
                    val hasPreferredReady = serverGroups.any { grp ->
                        isDirectStreamServer(grp) &&
                            !isTrailerServerName(grp.serverName) &&
                            isDubbedServerName(grp.serverName) == wantDubbed &&
                            (targetEpisode <= 1 || serverHasEpisode(grp, targetEpisode)) &&
                            (!willQueryYanNow || yanNowDone || sourceTierForName(grp.serverName) >= 3)
                    }
                    if (force || yanNowDone || hasPreferredReady) {
                        fastEmitted = true
                        MovieDetailResult(
                            serverGroups = rankServerGroups(serverGroups, prefAudio),
                            description = description.ifBlank { null },
                            poster = poster.ifBlank { null },
                            totalEp = if (totalEp > 0) totalEp else null,
                            latestEp = if (latestEp > 0) latestEp else null
                        )
                    } else null
                }
                if (snapshot != null) {
                    onFastReady.invoke(snapshot)
                }
            }

            suspend fun onProviderPart(
                part: MovieDetailResult,
                sourceId: String,
                filterDirectOnly: Boolean = false
            ) {
                if (part.serverGroups.isEmpty()) return
                if (!isCompatibleCrossSourceDetail(
                        expectedMovie = movie,
                        candidateTitle = part.title,
                        candidateOriginTitle = part.originTitle,
                        candidateGenres = part.genres,
                        candidateCountries = part.countries,
                        candidateSourceId = sourceId
                    )
                ) {
                    return
                }
                val groupsToAdd = if (filterDirectOnly) {
                    part.serverGroups.filter { isDirectStreamServer(it) }
                } else {
                    part.serverGroups
                }
                if (groupsToAdd.isEmpty()) {
                    mergeMutex.withLock {
                        if (description.isBlank() && !part.description.isNullOrBlank()) description = part.description
                        if (isDeadOrBlankPoster(poster) && !isDeadOrBlankPoster(part.poster)) {
                            poster = part.poster.orEmpty()
                        }
                        part.latestEp?.let { latestEp = maxOf(latestEp, it) }
                        part.totalEp?.let { totalEp = maxOf(totalEp, it) }
                    }
                    return
                }
                mergeMutex.withLock {
                    serverGroups.addAll(groupsToAdd)
                    if (description.isBlank() && !part.description.isNullOrBlank()) description = part.description
                    if (isDeadOrBlankPoster(poster) && !isDeadOrBlankPoster(part.poster)) {
                        poster = part.poster.orEmpty()
                    }
                    part.latestEp?.let { latestEp = maxOf(latestEp, it) }
                    part.totalEp?.let { totalEp = maxOf(totalEp, it) }
                }
                maybeEmitFastReady(force = false)
            }

            val fastWindowJob = if (onFastReady != null && willQueryYanNow) {
                async {
                    kotlinx.coroutines.delay(2_500L)
                    maybeEmitFastReady(force = true)
                }
            } else null

            val tasks = listOf(
                async {
                    if (slug.isNotBlank() && (isPhim500Movie || isPhim500Enabled)) {
                        val res = withTimeoutOrNull(6500L) {
                            Phim500SourceProvider.fetchDetailForApp(slug, expectedMovie = movie)
                        } ?: MovieDetailResult()
                        onProviderPart(res, Phim500SourceProvider.SOURCE_ID)
                    }
                },
                async {
                    if ((slug.isNotBlank() || !movie?.title.isNullOrBlank()) && (isNguonCMovie || isNguonCEnabled)) {
                        val res = withTimeoutOrNull(6000L) {
                            NguonCSourceProvider.fetchDetailForApp(slug, movie?.title, expectedMovie = movie)
                        } ?: MovieDetailResult()
                        onProviderPart(res, NguonCSourceProvider.SOURCE_ID)
                    }
                },
                async {
                    if ((slug.isNotBlank() || !movie?.title.isNullOrBlank()) && (isKkPhimMovie || isKkPhimEnabled)) {
                        val res = withTimeoutOrNull(6000L) {
                            KKPhimSourceProvider.fetchDetailForApp(slug, movie?.title, expectedMovie = movie)
                        } ?: MovieDetailResult()
                        onProviderPart(res, KKPhimSourceProvider.SOURCE_ID)
                    }
                },
                async {
                    if ((isYanNowMovie || isYanNowEnabled) && (isYanNowMovie || isExpectedAnim)) {
                        val res = withTimeoutOrNull(9000L) {
                            val nowUrl = (movie?.wpSources?.firstOrNull { YanHh3dNowScraper.isYanNowUrl(it.baseUrl) }?.url
                                ?: movie?.yanUrl?.takeIf { YanHh3dNowScraper.isYanNowUrl(it) })
                                ?.let { YanHh3dNowScraper.migrateLegacyDomainUrl(it) }
                            YanHh3dNowScraper.fetchMovieDetail(
                                slug = slug,
                                movieUrl = nowUrl,
                                movieTitle = movie?.title,
                                baseUrl = YanHh3dNowScraper.YAN_NOW_BASE,
                                sourceName = "YanHH3D Now",
                                fallbackDesc = movie?.description.orEmpty()
                            )
                        } ?: MovieDetailResult()
                        onProviderPart(res, "YanHH3DNow")
                    }
                    mergeMutex.withLock { yanNowDone = true }
                    maybeEmitFastReady(force = true)
                },
                async {
                    if ((isYanMovie || isYanEnabled) && (isYanMovie || isExpectedAnim)) {
                        val yanRes = withTimeoutOrNull(6500L) {
                            val known = movie?.wpSources?.firstOrNull {
                                com.hoathinh3d.donghua.core.RemoteSourceConfig.isYanEeUrl(it.baseUrl)
                            }
                            var targetUrl = (known?.url
                                ?: movie?.yanUrl?.takeIf { com.hoathinh3d.donghua.core.RemoteSourceConfig.isYanEeUrl(it) })
                                ?.let { com.hoathinh3d.donghua.core.RemoteSourceConfig.rewriteUrl(it) }
                            var postId = known?.postId ?: movie?.yanPostId ?: 0

                            if (targetUrl.isNullOrBlank() && slug.isNotBlank()) {
                                val exact = YanHh3dScraper.findByExactSlug(
                                    baseUrl = YanHh3dScraper.YAN_BASE,
                                    sourceName = "YanHH3D",
                                    slug = slug
                                )
                                if (exact != null && isExactCrossSourceTitleMatch(movie?.title, exact.title, exact.originalTitle, movie?.originalTitle)) {
                                    targetUrl = exact.wpSources?.firstOrNull()?.url ?: exact.yanUrl
                                    postId = exact.wpSources?.firstOrNull()?.postId ?: exact.yanPostId ?: 0
                                }
                            }

                            if (targetUrl.isNullOrBlank() && slug.isNotBlank()) {
                                runCatching {
                                    val searchKw = movie?.title ?: slug.replace('-', ' ')
                                    val res = YanHh3dScraper.fetchMovies(
                                        baseUrl = YanHh3dScraper.YAN_BASE,
                                        sourceName = "YanHH3D",
                                        perPage = 10,
                                        search = searchKw
                                    )
                                    val matched = res.movies.firstOrNull { m ->
                                        isExactCrossSourceTitleMatch(movie?.title ?: searchKw, m.title, m.originalTitle, movie?.originalTitle)
                                    }
                                    if (matched != null) {
                                        targetUrl = matched.wpSources?.firstOrNull()?.url ?: matched.yanUrl
                                        postId = matched.wpSources?.firstOrNull()?.postId ?: matched.yanPostId ?: 0
                                    }
                                }
                            }
                            if (targetUrl.isNullOrBlank()) {
                                MovieDetailResult()
                            } else {
                                YanHh3dScraper.fetchMovieDetail(
                                    baseUrl = YanHh3dScraper.YAN_BASE,
                                    sourceName = "YanHH3D",
                                    targetUrl = targetUrl!!,
                                    fallbackPostId = postId,
                                    fallbackDesc = movie?.description.orEmpty()
                                )
                            }
                        } ?: MovieDetailResult()
                        onProviderPart(yanRes, "YanHH3D", filterDirectOnly = true)
                    }
                }
            )
            tasks.awaitAll()
            fastWindowJob?.cancel()

            val dedupedServers = rankServerGroups(serverGroups, prefAudio)
            val maxGroupEps = dedupedServers.maxOfOrNull { it.episodes.size } ?: 0
            latestEp = maxOf(latestEp, maxGroupEps, movie?.latestEp ?: 0)
            totalEp = maxOf(totalEp, latestEp, movie?.totalEp ?: 0)

            val result = MovieDetailResult(
                serverGroups = dedupedServers,
                description = description.ifBlank { null },
                poster = poster.takeUnless { isDeadOrBlankPoster(it) },
                totalEp = if (totalEp > 0) totalEp else null,
                latestEp = if (latestEp > 0) latestEp else null
            )
            if (dedupedServers.isNotEmpty()) setCached(cacheKey, result)
            if (!fastEmitted && onFastReady != null) {
                onFastReady.invoke(result)
            }
            result
        }
    }

    suspend fun searchDonghua(keyword: String): List<DonghuaMovie> {
        val exp = VietnameseSearch.expandVietnameseSearchQueries(keyword)
        if (exp.raw.isEmpty()) return emptyList()

        val primaryKw = exp.expanded.ifEmpty { exp.raw }
        val allSources = runCatching { PrefsStore.getSources() }.getOrDefault(InitialData.DEFAULT_BUILT_IN_SOURCES)
        val enabledIds = allSources.filter { it.enabled }.map { it.id }.sorted().joinToString(",")
        val cacheKey = "search_v6_${primaryKw.lowercase()}_${enabledIds.hashCode()}"
        getCached<List<DonghuaMovie>>(cacheKey)?.let { return it }

        val queries = exp.apiKeywords.distinct().take(2)
        val isYanNowEnabled = allSources.any { it.id == "YanHH3DNow" && it.enabled }
        val isYanEnabled = allSources.any { it.id == "YanHH3D" && it.enabled }
        val isPhim500Enabled = allSources.any { it.id == Phim500SourceProvider.SOURCE_ID && it.enabled }
        val isNguonCEnabled = allSources.any { it.id == NguonCSourceProvider.SOURCE_ID && it.enabled }
        val isKkPhimEnabled = allSources.any { it.id == KKPhimSourceProvider.SOURCE_ID && it.enabled }
        val allLists = coroutineScope {
            val builtInTasks = queries.flatMap { kw ->
                listOf(
                    async {
                        if (isYanNowEnabled) {
                            withTimeoutOrNull(4_500L) {
                                runCatching {
                                    YanHh3dNowScraper.searchMovies(kw, YanHh3dNowScraper.YAN_NOW_BASE, "YanHH3D Now")
                                }.getOrDefault(emptyList())
                            } ?: emptyList()
                        } else emptyList()
                    },
                    async {
                        if (isYanEnabled) {
                            withTimeoutOrNull(4_500L) {
                                runCatching {
                                    YanHh3dScraper.fetchMovies(
                                        baseUrl = YanHh3dScraper.YAN_BASE,
                                        sourceName = "YanHH3D",
                                        perPage = 20,
                                        search = kw
                                    ).movies
                                }.getOrDefault(emptyList())
                            } ?: emptyList()
                        } else emptyList()
                    },
                    async {
                        if (isPhim500Enabled) {
                            withTimeoutOrNull(4_500L) {
                                runCatching {
                                    Phim500SourceProvider.searchAsDonghuaMovies(kw, limit = 20)
                                }.getOrDefault(emptyList())
                            } ?: emptyList()
                        } else emptyList()
                    },
                    async {
                        if (isNguonCEnabled) {
                            withTimeoutOrNull(4_500L) {
                                runCatching {
                                    NguonCSourceProvider.searchAsDonghuaMovies(kw, limit = 20)
                                }.getOrDefault(emptyList())
                            } ?: emptyList()
                        } else emptyList()
                    },
                    async {
                        if (isKkPhimEnabled) {
                            withTimeoutOrNull(4_500L) {
                                runCatching {
                                    KKPhimSourceProvider.searchAsDonghuaMovies(kw, limit = 20)
                                }.getOrDefault(emptyList())
                            } ?: emptyList()
                        } else emptyList()
                    }
                )
            }
            builtInTasks.awaitAll().filter { it.isNotEmpty() }
        }

        val merged = mergeMovieLists(allLists)
        val ranked = merged
            .map { it to VietnameseSearch.scoreMovieMatch(it, exp.raw) }
            .sortedWith(
                Comparator { a, b ->
                    if (b.second != a.second) b.second - a.second
                    else b.first.viewsNum.compareTo(a.first.viewsNum)
                }
            )
            .map { it.first }

        if (ranked.isNotEmpty()) setCached(cacheKey, ranked)
        return ranked
    }

    data class FavoritesCheckResult(
        val metaMap: Map<String, FavoriteEpisodeMeta>,
        val updatedMovies: List<DonghuaMovie>,
        val newlyUpdatedTitles: List<String>
    )

    suspend fun checkFavoritesNewEpisodes(
        favoriteIds: List<String>,
        knownMovies: List<DonghuaMovie>,
        deepCheckLimit: Int = 5
    ): FavoritesCheckResult = coroutineScope {
        val prevMeta = PrefsStore.getFavoriteMetaMap()
        val nextMeta = LinkedHashMap(prevMeta)
        val newlyUpdatedTitles = mutableListOf<String>()
        val updatedMovies = mutableListOf<DonghuaMovie>()

        val favMovies = favoriteIds.distinct().mapNotNull { favId ->
            knownMovies.firstOrNull { it.id == favId || it.slug == favId }
                ?: PrefsStore.getFavoriteMoviesMap()[favId]
        }
        val now = System.currentTimeMillis()
        val targets = favMovies.take(deepCheckLimit)

        val detailResults = targets.map { m ->
            async { runCatching { fetchMovieDetail(m.slug.orEmpty(), m) }.getOrNull() }
        }.awaitAll()

        val refreshedLatestById = HashMap<String, Int>()
        targets.forEachIndexed { idx, m ->
            val res = detailResults[idx]
            val ep = res?.latestEp
            if (res != null && ep != null && ep > 0) {
                refreshedLatestById[m.id] = ep
                val updated = m.copy(
                    latestEp = maxOf(m.latestEp, ep),
                    totalEp = maxOf(m.totalEp, res.totalEp ?: ep),
                    serverGroups = if (res.serverGroups.isNotEmpty()) res.serverGroups else m.serverGroups
                )
                updatedMovies.add(updated)
                PrefsStore.saveFavoriteMovieSnapshot(updated)
            }
        }

        for (m in favMovies) {
            val latestKnownEp = maxOf(m.latestEp.coerceAtLeast(1), refreshedLatestById[m.id] ?: 0)
            val existing = prevMeta[m.id]
            if (existing == null) {
                nextMeta[m.id] = FavoriteEpisodeMeta(
                    donghuaId = m.id,
                    lastSeenEp = latestKnownEp,
                    latestKnownEp = latestKnownEp,
                    newEpCount = 0,
                    lastCheckedAt = now
                )
            } else {
                val diff = (latestKnownEp - existing.lastSeenEp).coerceAtLeast(0)
                if (diff > 0 && latestKnownEp > existing.latestKnownEp) {
                    newlyUpdatedTitles.add("${m.title} (Tập $latestKnownEp)")
                }
                nextMeta[m.id] = FavoriteEpisodeMeta(
                    donghuaId = m.id,
                    lastSeenEp = existing.lastSeenEp,
                    latestKnownEp = latestKnownEp,
                    newEpCount = diff,
                    lastCheckedAt = now
                )
            }
        }

        PrefsStore.saveFavoriteMetaMap(nextMeta)
        FavoritesCheckResult(nextMeta, updatedMovies, newlyUpdatedTitles)
    }
}

object CatalogQueryEngine {

    fun matchesStatusFilter(movie: DonghuaMovie, statusFilter: CatalogStatusFilter): Boolean {
        return when (statusFilter) {
            CatalogStatusFilter.ALL -> true
            CatalogStatusFilter.ONGOING -> {
                val lbl = movie.statusLabel.orEmpty().lowercase()
                when {
                    lbl.contains("hoàn") || lbl.contains("full") || lbl.contains("completed") -> false
                    lbl.contains("đang") || lbl.contains("trailer") || lbl.contains("lên sóng") || lbl.contains("sắp") || lbl.contains("ongoing") -> true
                    else -> movie.totalEp <= 0 || movie.latestEp < movie.totalEp
                }
            }
            CatalogStatusFilter.COMPLETED -> {
                val lbl = movie.statusLabel.orEmpty().lowercase()
                when {
                    lbl.contains("hoàn") || lbl.contains("full") || lbl.contains("completed") -> true
                    lbl.contains("đang") || lbl.contains("trailer") || lbl.contains("lên sóng") || lbl.contains("sắp") || lbl.contains("ongoing") -> false
                    else -> movie.totalEp > 0 && movie.latestEp >= movie.totalEp
                }
            }
            CatalogStatusFilter.SINGLE -> {
                val lbl = movie.statusLabel.orEmpty().lowercase()
                val titleLow = movie.title.lowercase()
                val slugLow = movie.slug.orEmpty().lowercase()
                val hasSingleGenre = movie.genres.any { g ->
                    val gl = g.lowercase()
                    gl.contains("phim lẻ") || gl.contains("chiếu rạp") || gl == "ova" || gl == "movie"
                }
                val hasSingleText = lbl.contains("phim lẻ") || lbl.contains("full") || lbl.contains("movie") ||
                    titleLow.contains("movie") || slugLow.contains("movie") || slugLow.contains("ova")
                hasSingleGenre || hasSingleText || (movie.totalEp == 1 && movie.latestEp == 1)
            }
        }
    }

    fun matchesAudioFilter(movie: DonghuaMovie, audioFilter: CatalogAudioFilter): Boolean {
        return when (audioFilter) {
            CatalogAudioFilter.ALL -> true
            CatalogAudioFilter.DUBBED -> {
                val primaryDub = movie.audioModes.firstOrNull()?.let {
                    it.contains("thuyết", ignoreCase = true) || it.contains("lồng", ignoreCase = true)
                } == true
                val titleOrSlugDub = movie.title.contains("thuyết minh", ignoreCase = true) ||
                    movie.title.contains("lồng tiếng", ignoreCase = true) ||
                    (movie.slug?.contains("thuyet-minh", ignoreCase = true) == true)
                val serverDub = movie.serverGroups?.any { MovieRepository.isDubbedServerName(it.serverName) } == true
                primaryDub || titleOrSlugDub || serverDub
            }
            CatalogAudioFilter.SUB -> {
                val hasSubMode = movie.audioModes.any { it.contains("vietsub", ignoreCase = true) }
                val serverSub = movie.serverGroups?.any { !MovieRepository.isDubbedServerName(it.serverName) } == true
                hasSubMode || serverSub
            }
        }
    }

    fun matchesSearchSource(movie: DonghuaMovie, sourceFilter: String?): Boolean {
        val clean = sourceFilter?.trim().orEmpty()
        if (clean.isEmpty()) return true
        return movie.sources.any { it.equals(clean, ignoreCase = true) } ||
            movie.studio.equals(clean, ignoreCase = true)
    }

    fun countSearchHitsBySource(
        allMovies: List<DonghuaMovie>,
        remoteSearchResults: List<DonghuaMovie>,
        searchQuery: String,
        audioFilter: CatalogAudioFilter = CatalogAudioFilter.ALL,
        statusFilter: CatalogStatusFilter = CatalogStatusFilter.ALL
    ): List<Pair<String, Int>> {
        val cleanSearch = searchQuery.trim()
        if (cleanSearch.isEmpty()) return emptyList()
        val pooled = MovieRepository.mergeMovieLists(listOf(remoteSearchResults, allMovies))
        val counts = LinkedHashMap<String, Int>()
        pooled.forEach { movie ->
            if (matchesAudioFilter(movie, audioFilter) &&
                matchesStatusFilter(movie, statusFilter) &&
                VietnameseSearch.scoreMovieMatch(movie, cleanSearch) > 0
            ) {
                val srcNames = movie.sources.ifEmpty { listOf(movie.studio.ifBlank { "Kho phim" }) }
                srcNames.distinct().forEach { s ->
                    counts[s] = (counts[s] ?: 0) + 1
                }
            }
        }
        return counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    fun filterAndSort(
        allMovies: List<DonghuaMovie>,
        activeGenreMovies: List<DonghuaMovie>?,
        remoteSearchResults: List<DonghuaMovie>,
        selectedGenre: String,
        searchQuery: String,
        audioFilter: CatalogAudioFilter = CatalogAudioFilter.ALL,
        sortMode: CatalogSortMode = CatalogSortMode.DEFAULT,
        statusFilter: CatalogStatusFilter = CatalogStatusFilter.ALL,
        searchSourceFilter: String? = null
    ): List<DonghuaMovie> {
        val cleanSearch = searchQuery.trim()
        if (cleanSearch.isNotEmpty()) {
            val pooled = MovieRepository.mergeMovieLists(listOf(remoteSearchResults, allMovies))
            val scored = pooled
                .asSequence()
                .filter {
                    matchesAudioFilter(it, audioFilter) &&
                        matchesStatusFilter(it, statusFilter) &&
                        matchesSearchSource(it, searchSourceFilter)
                }
                .map { it to VietnameseSearch.scoreMovieMatch(it, cleanSearch) }
                .filter { it.second > 0 }
                .toList()

            val sortedSearch = when (sortMode) {
                CatalogSortMode.DEFAULT -> scored
                    .sortedWith(
                        Comparator { a, b ->
                            if (b.second != a.second) b.second - a.second
                            else b.first.viewsNum.compareTo(a.first.viewsNum)
                        }
                    )
                    .map { it.first }
                CatalogSortMode.MOST_EPISODES -> scored
                    .sortedWith(
                        Comparator { a, b ->
                            if (b.first.latestEp != a.first.latestEp) b.first.latestEp - a.first.latestEp
                            else if (b.first.totalEp != a.first.totalEp) b.first.totalEp - a.first.totalEp
                            else b.second - a.second
                        }
                    )
                    .map { it.first }
                CatalogSortMode.TOP_RATED -> scored
                    .sortedWith(
                        Comparator { a, b ->
                            val r = b.first.rating.compareTo(a.first.rating)
                            if (r != 0) r
                            else {
                                val v = b.first.viewsNum.compareTo(a.first.viewsNum)
                                if (v != 0) v else b.second - a.second
                            }
                        }
                    )
                    .map { it.first }
                CatalogSortMode.TITLE_AZ -> scored
                    .map { it.first }
                    .sortedBy { VietnameseSearch.removeVietnameseTones(it.title) }
            }
            return if (MovieRepository.hasExplicitSeasonHint(cleanSearch)) {
                sortedSearch
            } else {
                MovieRepository.collapseSeriesDuplicates(sortedSearch, onlyForSourceId = KKPhimSourceProvider.SOURCE_ID)
            }
        }

        val genreFiltered = if (selectedGenre != "Tất cả") {
            if (!activeGenreMovies.isNullOrEmpty()) {
                activeGenreMovies
            } else {
                val needle = selectedGenre.lowercase()
                allMovies.filter { movie ->
                    val matchesStatus = movie.statusLabel?.lowercase() == needle
                    val matchesAudio = (needle.contains("thuyết minh") || needle.contains("lồng tiếng")) &&
                        matchesAudioFilter(movie, CatalogAudioFilter.DUBBED)
                    val matchesGenre = movie.genres.any { it.lowercase().contains(needle) }
                    matchesStatus || matchesAudio || matchesGenre
                }
            }
        } else {
            allMovies
        }

        val dedupedGenreFiltered = MovieRepository.collapseSeriesDuplicates(
            MovieRepository.mergeMovieLists(listOf(genreFiltered)),
            onlyForSourceId = KKPhimSourceProvider.SOURCE_ID
        )

        val audioAndStatusFiltered = if (audioFilter == CatalogAudioFilter.ALL && statusFilter == CatalogStatusFilter.ALL) {
            dedupedGenreFiltered
        } else {
            dedupedGenreFiltered.filter {
                matchesAudioFilter(it, audioFilter) && matchesStatusFilter(it, statusFilter)
            }
        }

        return when (sortMode) {
            CatalogSortMode.DEFAULT -> audioAndStatusFiltered
            CatalogSortMode.MOST_EPISODES -> audioAndStatusFiltered.sortedWith(
                Comparator { a, b ->
                    if (b.latestEp != a.latestEp) b.latestEp - a.latestEp
                    else if (b.totalEp != a.totalEp) b.totalEp - a.totalEp
                    else b.viewsNum.compareTo(a.viewsNum)
                }
            )
            CatalogSortMode.TOP_RATED -> audioAndStatusFiltered.sortedWith(
                Comparator { a, b ->
                    val r = b.rating.compareTo(a.rating)
                    if (r != 0) r else b.viewsNum.compareTo(a.viewsNum)
                }
            )
            CatalogSortMode.TITLE_AZ -> audioAndStatusFiltered.sortedBy {
                VietnameseSearch.removeVietnameseTones(it.title)
            }
        }
    }
}
