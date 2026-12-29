package com.hoathinh3d.donghua.data.source

import android.content.Context
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.GenreItem
import com.hoathinh3d.donghua.data.model.StreamResult
import com.hoathinh3d.donghua.player.HeadlessWebViewSniffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Request
import java.net.URI
import java.net.URLEncoder

/**
 * Triển khai đầy đủ [MovieSourceProvider] cho https://yanhh3d.ee/ (WordPress JSON REST API + HTML SSR + dox_ajax_player).
 * - Khai thác Spotlight (`#anime-trending .swiper-slide`), Mới cập nhật (`/wp-json/wp/v2/posts` + `/yanhh3d-moi-cap-nhat`),
 *   Top 10 BXH (`/top-yanhh3d-xem-nhieu`), Thể loại/Trạng thái/Lịch chiếu WP-JSON, Tìm kiếm WP-JSON + HTML `/?s=`,
 *   Bộ lọc nâng cao (Thể loại, Trạng thái, Năm, Quốc gia, Sắp xếp), Chi tiết đa Server (`tiktik`/`pro`/`vip4k`/`tiktm`/`vip4ktm`),
 *   và Giải mã luồng qua `player.php?action=dox_ajax_player` + [HtmlStreamExtractor] + [HeadlessWebViewSniffer].
 * - Chống chặn & tối ưu: Mobile Chrome UA, CookieJar phiên WP/Cloudflare, Timeout, Retry backoff trên [Dispatchers.IO].
 */
object YanHh3dEeSourceProvider : MovieSourceProvider {

    @Volatile
    var YAN_EE_BASE: String = "https://yanhh3d.ee"
    const val SOURCE_ID = "YanHH3D"
    const val SOURCE_NAME = "YanHH3D VIP"

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private const val CACHE_TTL_MS = 20L * 60L * 1000L
    private const val STREAM_CACHE_TTL_MS = 15L * 60L * 1000L

    override val sourceId: String = SOURCE_ID
    override val sourceName: String = SOURCE_NAME
    override val baseUrl: String get() = YAN_EE_BASE

    internal val httpHelper = BaseSourceHttpClient(
        tag = "YanHH3D",
        userAgent = MOBILE_UA,
        defaultReferer = "$YAN_EE_BASE/",
        defaultTimeoutMs = 9500L,
        cacheCapacity = 64
    )

    fun updateBaseUrl(newBase: String) {
        val clean = newBase.trim().trimEnd('/')
        if (clean.isBlank() || clean.equals(YAN_EE_BASE, ignoreCase = true)) return
        YAN_EE_BASE = clean
        YanHh3dScraper.YAN_BASE = clean
        httpHelper.updateDefaultReferer("$clean/")
        httpHelper.cache.clear()
        YanHh3dScraper.clearDomainCache()
    }

    fun encodeUrlParam(raw: String): String =
        URLEncoder.encode(raw.trim(), "UTF-8")

    fun buildStreamHeaders(streamUrl: String, refererUrl: String = "$YAN_EE_BASE/"): Map<String, String> {
        val safeReferer = if (refererUrl.startsWith("http", ignoreCase = true)) refererUrl else "$YAN_EE_BASE/"
        val origin = runCatching {
            val u = URI(safeReferer)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else YAN_EE_BASE
        }.getOrDefault(YAN_EE_BASE)
        val streamOrigin = runCatching {
            val u = URI(streamUrl)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else origin
        }.getOrDefault(origin)
        val useStreamOrigin = YanHh3dNowScraper.isStreamRptHost(streamUrl)
        return mapOf(
            "Referer" to if (useStreamOrigin) "$streamOrigin/" else safeReferer,
            "Origin" to if (useStreamOrigin) streamOrigin else origin,
            "User-Agent" to MOBILE_UA
        )
    }

    internal suspend fun fetchPageHtml(
        url: String,
        referer: String = "$YAN_EE_BASE/",
        bypassCache: Boolean = false,
        timeoutMs: Long = 9000L
    ): String {
        val extra = if (bypassCache) {
            mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
        } else {
            emptyMap()
        }
        return httpHelper.getWithRetry(
            url = url,
            referer = referer,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            extraHeaders = extra,
            timeoutMs = timeoutMs,
            maxAttempts = 3
        )
    }

    internal suspend fun fetchJsonApi(
        url: String,
        referer: String = "$YAN_EE_BASE/",
        timeoutMs: Long = 9000L
    ): String = httpHelper.getWithRetry(
        url = url,
        referer = referer,
        accept = "application/json, text/plain, */*",
        timeoutMs = timeoutMs,
        maxAttempts = 3
    )

    internal suspend fun fetchJsonApiWithHeaders(
        url: String,
        referer: String = "$YAN_EE_BASE/",
        timeoutMs: Long = 9000L
    ): com.hoathinh3d.donghua.core.HttpClientProvider.HttpResponseData = httpHelper.getWithHeadersAndRetry(
        url = url,
        referer = referer,
        accept = "application/json, text/plain, */*",
        timeoutMs = timeoutMs,
        maxAttempts = 3
    )

    internal suspend fun fetchAjaxText(
        url: String,
        referer: String = "$YAN_EE_BASE/",
        timeoutMs: Long = 8000L
    ): String = httpHelper.getWithRetry(
        url = url,
        referer = referer,
        accept = "text/html, */*; q=0.01",
        extraHeaders = mapOf("X-Requested-With" to "XMLHttpRequest"),
        timeoutMs = timeoutMs,
        maxAttempts = 2
    )

    fun toMovieItem(m: DonghuaMovie, yearHint: Int = 0): MovieItem {
        val slug = m.slug?.takeIf { it.isNotBlank() } ?: m.id
        val parsedYear = if (yearHint > 1900) {
            yearHint
        } else {
            Regex("""\b(19\d{2}|20\d{2})\b""").find("${m.studio} ${m.originalTitle} ${m.description.orEmpty()}")
                ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        }
        val viewsNumLong = (m.viewsNum * 1_000_000.0).toLong().coerceAtLeast(0L)
        return MovieItem(
            id = slug,
            title = m.title,
            originTitle = m.originalTitle.ifBlank { m.title },
            posterUrl = m.poster,
            thumbUrl = m.thumb.orEmpty().ifBlank { m.poster },
            latestEpisode = m.latestEp.coerceAtLeast(1),
            quality = m.quality.ifBlank { "4K / 1080p" },
            year = parsedYear,
            sourceId = SOURCE_ID,
            slug = slug,
            rating = m.rating,
            audioModes = m.audioModes.ifEmpty { listOf("Vietsub", "Thuyết Minh") },
            genres = m.genres,
            totalEpisodes = m.totalEp,
            viewCount = viewsNumLong,
            statusLabel = m.statusLabel
        )
    }

    override suspend fun getHome(page: Int): ProviderHomeFeed = coroutineScope {
        val safePage = page.coerceAtLeast(1)
        val cacheKey = "yan_ee_home_$safePage"
        httpHelper.getCached<ProviderHomeFeed>(cacheKey)?.let { return@coroutineScope it }

        if (safePage > 1) {
            val wpPage = YanHh3dScraper.fetchMovies(YAN_EE_BASE, SOURCE_NAME, page = safePage, perPage = 24)
            val items = wpPage.movies.map { toMovieItem(it) }
            val feed = ProviderHomeFeed(
                latestUpdated = items,
                animations = items,
                page = safePage,
                totalPages = wpPage.totalPages.coerceAtLeast(safePage)
            )
            if (items.isNotEmpty()) httpHelper.setCached(cacheKey, feed, CACHE_TTL_MS)
            return@coroutineScope feed
        }

        val homeHtmlTask = async { YanHh3dScraper.fetchHomePageHtmlCached(YAN_EE_BASE) }
        val latestTask = async { YanHh3dScraper.fetchMovies(YAN_EE_BASE, SOURCE_NAME, page = 1, perPage = 24) }
        val completedTask = async { YanHh3dScraper.fetchMovies(YAN_EE_BASE, SOURCE_NAME, page = 1, perPage = 18, statusId = 12) }

        val homeHtml = homeHtmlTask.await()
        val latestRes = latestTask.await()
        val completedRes = completedTask.await()

        val spotlight = if (homeHtml.isNotBlank()) {
            YanHh3dScraper.parseSpotlightHtml(homeHtml, YAN_EE_BASE, SOURCE_NAME).map { toMovieItem(it) }
        } else emptyList()

        val latestItems = if (latestRes.movies.isNotEmpty()) {
            latestRes.movies.map { toMovieItem(it) }
        } else if (homeHtml.isNotBlank()) {
            YanHh3dScraper.parseArchiveHtmlCards(homeHtml, YAN_EE_BASE, SOURCE_NAME).map { toMovieItem(it) }
        } else emptyList()

        val seriesItems = latestItems.filter { it.totalEpisodes > 2 || it.latestEpisode > 1 }.ifEmpty { latestItems }
        val singleItems = completedRes.movies
            .filter { it.totalEp <= 2 || it.genres.any { g -> g.contains("OVA", true) || g.contains("Chiếu Rạp", true) } }
            .ifEmpty { completedRes.movies.take(12) }
            .map { toMovieItem(it) }

        val feed = ProviderHomeFeed(
            spotlight = spotlight.ifEmpty { latestItems.take(10) },
            latestUpdated = latestItems,
            series = seriesItems,
            singleMovies = singleItems,
            animations = latestItems,
            page = 1,
            totalPages = maxOf(latestRes.totalPages, 1)
        )
        if (feed.latestUpdated.isNotEmpty()) {
            httpHelper.setCached(cacheKey, feed, CACHE_TTL_MS)
        }
        feed
    }

    override suspend fun getByCategory(categorySlug: String, page: Int): List<MovieItem> {
        val safePage = page.coerceAtLeast(1)
        val clean = categorySlug.trim().trim('/')
        if (clean.isBlank() || clean.equals("Tất cả", true) || clean == "__all__") {
            return getHome(safePage).latestUpdated
        }
        if (clean == "yanhh3d-moi-cap-nhat" || clean == "top-yanhh3d-xem-nhieu") {
            return YanHh3dScraper.fetchArchiveHtmlPage(
                baseUrl = YAN_EE_BASE,
                path = clean,
                sourceName = SOURCE_NAME,
                page = safePage
            ).movies.map { toMovieItem(it) }
        }
        if (clean.startsWith("status:", true)) {
            val statusId = clean.substringAfter(':').toIntOrNull()
            return YanHh3dScraper.fetchMovies(YAN_EE_BASE, SOURCE_NAME, page = safePage, perPage = 24, statusId = statusId)
                .movies.map { toMovieItem(it) }
        }
        if (clean.startsWith("cat:", true)) {
            val catId = clean.substringAfter(':').toIntOrNull()
            return YanHh3dScraper.fetchMovies(YAN_EE_BASE, SOURCE_NAME, page = safePage, perPage = 24, categoryId = catId)
                .movies.map { toMovieItem(it) }
        }
        if (clean.startsWith("post_options:", true)) {
            val postOptsId = clean.substringAfter(':').toIntOrNull()
            return YanHh3dScraper.fetchMovies(YAN_EE_BASE, SOURCE_NAME, page = safePage, perPage = 24, postOptionsId = postOptsId)
                .movies.map { toMovieItem(it) }
        }
        if (clean.startsWith("topic:", true)) {
            return when (clean.lowercase()) {
                "topic:phim-hot" -> YanHh3dScraper.fetchArchiveHtmlPage(
                    baseUrl = YAN_EE_BASE,
                    path = "top-yanhh3d-xem-nhieu",
                    sourceName = SOURCE_NAME,
                    page = safePage
                ).movies.map { toMovieItem(it) }
                "topic:phim-chieu-rap", "topic:phim-le" -> YanHh3dScraper.fetchArchiveHtmlPage(
                    baseUrl = YAN_EE_BASE,
                    path = "yanhh3d-moi-cap-nhat",
                    sourceName = SOURCE_NAME,
                    page = safePage
                ).movies.filter { it.totalEp <= 2 }.map { toMovieItem(it) }
                "topic:phim-hanh-dong" -> YanHh3dScraper.fetchMovies(
                    YAN_EE_BASE, SOURCE_NAME, page = safePage, perPage = 24, categoryId = 23
                ).movies.map { toMovieItem(it) }
                "topic:tinh-cam" -> YanHh3dScraper.fetchMovies(
                    YAN_EE_BASE, SOURCE_NAME, page = safePage, perPage = 24, categoryId = 15
                ).movies.map { toMovieItem(it) }
                else -> getHome(safePage).latestUpdated
            }
        }

        val normTarget = clean.substringAfterLast('/').lowercase()
        val tax = YanHh3dScraper.fetchTaxonomies(YAN_EE_BASE)
        val matched = tax.genres.firstOrNull { g ->
            g.sourceSlug?.lowercase() == normTarget ||
                g.id.equals(clean, ignoreCase = true)
        }
        if (matched?.wpCategoryId != null || matched?.wpStatusId != null) {
            return YanHh3dScraper.fetchMovies(
                baseUrl = YAN_EE_BASE,
                sourceName = SOURCE_NAME,
                page = safePage,
                perPage = 24,
                categoryId = matched.wpCategoryId,
                statusId = matched.wpStatusId
            ).movies.map { toMovieItem(it) }
        }

        val archivePath = if (clean.contains('/')) clean else "the-loai/$clean"
        val htmlMovies = YanHh3dScraper.fetchArchiveHtmlPage(
            baseUrl = YAN_EE_BASE,
            path = archivePath,
            sourceName = SOURCE_NAME,
            page = safePage
        ).movies
        return htmlMovies.map { toMovieItem(it) }
    }

    override suspend fun search(keyword: String, limit: Int): List<MovieItem> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val cacheKey = "yan_ee_search_${q.lowercase()}_$limit"
        httpHelper.getCached<List<MovieItem>>(cacheKey)?.let { return it }

        val wpMovies = runCatching {
            YanHh3dScraper.fetchMovies(
                baseUrl = YAN_EE_BASE,
                sourceName = SOURCE_NAME,
                page = 1,
                perPage = limit.coerceIn(1, 30),
                search = q
            ).movies
        }.getOrDefault(emptyList())

        val finalMovies = if (wpMovies.isNotEmpty()) {
            wpMovies
        } else {
            runCatching {
                val encoded = encodeUrlParam(q)
                val html = fetchPageHtml("$YAN_EE_BASE/?s=$encoded")
                YanHh3dScraper.parseArchiveHtmlCards(html, YAN_EE_BASE, SOURCE_NAME)
            }.getOrDefault(emptyList())
        }
        val mapped = finalMovies.take(limit.coerceAtLeast(1)).map { toMovieItem(it) }
        if (mapped.isNotEmpty()) httpHelper.setCached(cacheKey, mapped, CACHE_TTL_MS)
        return mapped
    }

    override suspend fun filter(filter: MovieFilter): List<MovieItem> {
        val safePage = filter.page.coerceAtLeast(1)
        val sortLow = filter.sortField?.trim()?.lowercase().orEmpty()
        var items: List<MovieItem> = when {
            sortLow == "view" || sortLow == "views" || sortLow == "popular" -> {
                YanHh3dScraper.fetchArchiveHtmlPage(
                    baseUrl = YAN_EE_BASE,
                    path = "top-yanhh3d-xem-nhieu",
                    sourceName = SOURCE_NAME,
                    page = safePage
                ).movies.map { toMovieItem(it) }
            }
            !filter.categorySlug.isNullOrBlank() -> getByCategory(filter.categorySlug, safePage)
            !filter.typeSlug.isNullOrBlank() -> {
                when (filter.typeSlug.lowercase()) {
                    "hoan-thanh", "completed" -> getByCategory("status:12", safePage)
                    "phim-le", "ova" -> getByCategory("ova", safePage)
                    else -> getHome(safePage).latestUpdated
                }
            }
            else -> getHome(safePage).latestUpdated
        }

        val country = filter.countrySlug?.trim()?.lowercase().orEmpty()
        if (country.isNotBlank() && country != "all" && country != "tat-ca") {
            val matched = items.filter { item ->
                val text = "${item.title} ${item.originTitle} ${item.genres.joinToString(" ")}".lowercase()
                when {
                    country.contains("nhat") || country == "jp" -> text.contains("nhật") || text.contains("anime")
                    country.contains("trung") || country == "cn" -> !text.contains("anime nhật")
                    else -> true
                }
            }
            if (matched.isNotEmpty()) items = matched
        }

        val targetYear = filter.year
        if (targetYear != null && targetYear > 1900) {
            val matchedYear = items.filter { it.year == targetYear }
            if (matchedYear.isNotEmpty()) items = matchedYear
        }

        return when (sortLow) {
            "view", "views", "popular" -> items.sortedByDescending { it.viewCount }
            "year" -> items.sortedByDescending { it.year }
            "latest", "episode" -> items.sortedByDescending { it.latestEpisode }
            "name", "title" -> items.sortedBy { VietnameseSearch.removeVietnameseTones(it.title) }
            else -> items
        }
    }

    override suspend fun getGenres(): List<TaxonomyOption> {
        httpHelper.getCached<List<TaxonomyOption>>("yan_ee_genres")?.let { return it }
        val tax = YanHh3dScraper.fetchTaxonomies(YAN_EE_BASE)
        val seen = HashSet<String>()
        val opts = tax.genres.mapNotNull { g ->
            val slug = g.sourceSlug?.trim().orEmpty()
            if (slug.isBlank() || g.id == "Tất cả" || !seen.add(slug)) null
            else TaxonomyOption(name = g.label, slug = slug)
        }
        if (opts.isNotEmpty()) httpHelper.setCached("yan_ee_genres", opts, 60L * 60L * 1000L)
        return opts
    }

    override suspend fun getCountries(): List<TaxonomyOption> = listOf(
        TaxonomyOption(name = "Trung Quốc", slug = "trung-quoc"),
        TaxonomyOption(name = "Nhật Bản", slug = "nhat-ban")
    )

    override suspend fun getDetail(slugOrId: String): MovieDetail? {
        val raw = slugOrId.trim()
        if (raw.isBlank()) return null
        val slug = raw.trimEnd('/').substringAfterLast('/').substringBefore('?').removeSuffix(".html")
        val cacheKey = "yan_ee_detail_$slug"
        httpHelper.getCached<MovieDetail>(cacheKey)?.let { return it }

        val exactPost = if (raw.startsWith("http", ignoreCase = true)) {
            null
        } else {
            YanHh3dScraper.findByExactSlug(YAN_EE_BASE, SOURCE_NAME, slug)
        }
        val targetUrl = raw.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: exactPost?.yanUrl
            ?: "$YAN_EE_BASE/$slug"
        val postId = exactPost?.yanPostId ?: 0

        val detailRes = YanHh3dScraper.fetchMovieDetail(
            baseUrl = YAN_EE_BASE,
            sourceName = SOURCE_NAME,
            targetUrl = targetUrl,
            fallbackPostId = postId,
            fallbackDesc = exactPost?.description.orEmpty()
        )
        if (detailRes.serverGroups.isEmpty() && detailRes.description.isNullOrBlank()) return null

        val servers = detailRes.serverGroups.map { grp ->
            val cleanSrv = grp.serverName.removePrefix("$SOURCE_NAME • ").trim()
            ServerData(
                serverName = cleanSrv,
                episodes = grp.episodes.map { ep ->
                    val pid = ep.wpPostId ?: postId
                    val svType = ep.wpServerType ?: "tiktik"
                    val svNum = ep.wpServerSv ?: "1"
                    val refUrl = ep.wpPageUrl ?: targetUrl
                    val playSpec = if (ep.linkM3u8.isNotBlank()) {
                        ep.linkM3u8
                    } else if (pid > 0) {
                        "$YAN_EE_BASE/player/player.php?action=dox_ajax_player" +
                            "&post_id=$pid&chapter_st=${encodeUrlParam(ep.slug)}" +
                            "&type=${encodeUrlParam(svType)}&sv=${encodeUrlParam(svNum)}|ref=$refUrl"
                    } else {
                        refUrl
                    }
                    Episode(
                        name = ep.name,
                        slug = ep.slug,
                        playUrl = playSpec,
                        isDirectStream = ep.linkM3u8.isNotBlank()
                    )
                }
            )
        }
        val maxEps = servers.maxOfOrNull { it.episodes.size } ?: 1
        val title = exactPost?.title?.takeIf { it.isNotBlank() } ?: slug.replace('-', ' ')
        val detail = MovieDetail(
            id = slug,
            title = title,
            originTitle = exactPost?.originalTitle?.takeIf { it.isNotBlank() } ?: title,
            description = detailRes.description.orEmpty(),
            status = exactPost?.statusLabel ?: "Đang chiếu",
            genres = exactPost?.genres ?: listOf("Hoạt Hình 3D"),
            countries = listOf("Trung Quốc"),
            year = 0,
            posterUrl = detailRes.poster.orEmpty().ifBlank { exactPost?.poster.orEmpty() },
            thumbUrl = detailRes.poster.orEmpty().ifBlank { exactPost?.poster.orEmpty() },
            latestEpisode = detailRes.latestEp ?: maxEps,
            totalEpisodes = detailRes.totalEp ?: maxEps,
            quality = exactPost?.quality ?: "4K / 1080p",
            servers = servers
        )
        httpHelper.setCached(cacheKey, detail, CACHE_TTL_MS)
        return detail
    }

    override suspend fun resolveVideoStream(episode: Episode): VideoStream? {
        return resolveVideoStream(episode, context = null)
    }

    suspend fun resolveVideoStream(episode: Episode, context: Context?): VideoStream? {
        val raw = episode.playUrl.trim()
        if (raw.isBlank()) return null
        val pathLow = raw.substringBefore('?').substringBefore('#').lowercase()
        if (episode.isDirectStream || pathLow.endsWith(".m3u8") || pathLow.endsWith(".mp4")) {
            return VideoStream(streamUrl = raw, headers = buildStreamHeaders(raw, "$YAN_EE_BASE/"))
        }

        val ajaxUrl = raw.substringBefore("|ref=").trim()
        val refUrl = raw.substringAfter("|ref=", "$YAN_EE_BASE/").trim().ifBlank { "$YAN_EE_BASE/" }
        val cacheKey = "yan_ee_stream_${ajaxUrl}_$refUrl"
        httpHelper.getCached<VideoStream>(cacheKey)?.let { return it }

        val ajaxHtml = runCatching {
            fetchAjaxText(ajaxUrl, referer = refUrl)
        }.getOrNull().orEmpty()
        val parsed = YanHh3dScraper.parseResolveStreamHtml(ajaxHtml, YAN_EE_BASE)
        if (parsed.linkM3u8.isNotBlank()) {
            val vs = VideoStream(
                streamUrl = parsed.linkM3u8,
                headers = buildStreamHeaders(parsed.linkM3u8, parsed.linkEmbed.ifBlank { refUrl })
            )
            httpHelper.setCached(cacheKey, vs, STREAM_CACHE_TTL_MS)
            return vs
        }

        val embedUrl = parsed.linkEmbed.ifBlank { if (ajaxUrl.contains("dox_ajax_player")) "" else ajaxUrl }
        if (embedUrl.isNotBlank() && !HtmlStreamExtractor.isEncryptedEmbedHost(embedUrl)) {
            val fromEmbed = resolveEmbedStreamWithFallback(embedUrl, refUrl, context)
            if (fromEmbed != null && fromEmbed.streamUrl.isNotBlank()) {
                httpHelper.setCached(cacheKey, fromEmbed, STREAM_CACHE_TTL_MS)
                return fromEmbed
            }
        }
        return null
    }

    internal suspend fun resolveEmbedStreamWithFallback(
        embedUrl: String,
        refererUrl: String,
        context: Context?
    ): VideoStream? {
        if (embedUrl.isBlank() || HtmlStreamExtractor.isEncryptedEmbedHost(embedUrl)) return null
        val html = runCatching {
            fetchPageHtml(embedUrl, referer = refererUrl, timeoutMs = 7000L)
        }.getOrNull().orEmpty()

        val streamrpt = YanHh3dNowScraper.decodeStreamrptObf(html)
            ?: YanHh3dNowScraper.extractFbCcccMp4(html)
            ?: YanHh3dNowScraper.extractEmbedMasterM3u8(html)
        if (!streamrpt.isNullOrBlank()) {
            return VideoStream(
                streamUrl = streamrpt,
                headers = buildStreamHeaders(streamrpt, embedUrl)
            )
        }

        val extracted = HtmlStreamExtractor.extractStreamFromEmbedHtml(html, embedUrl, MOBILE_UA)
        if (extracted != null && extracted.streamUrl.isNotBlank()) {
            return extracted
        }

        if (context != null && embedUrl.startsWith("http", ignoreCase = true)) {
            val sniffed = runCatching {
                HeadlessWebViewSniffer.sniffVideoStream(
                    context = context,
                    embedUrl = embedUrl,
                    refererUrl = refererUrl,
                    adBlock = true,
                    timeoutMs = 6000L
                )
            }.getOrNull()
            if (sniffed != null && sniffed.streamUrl.isNotBlank()) {
                return sniffed
            }
        }
        AppDiagnostics.log("YanHH3D", "Không trích xuất được stream trực tiếp từ $embedUrl")
        return null
    }
}
