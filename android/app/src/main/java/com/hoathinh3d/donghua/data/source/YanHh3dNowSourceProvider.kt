package com.hoathinh3d.donghua.data.source

import android.content.Context
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.StreamResult
import com.hoathinh3d.donghua.player.HeadlessWebViewSniffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder

/**
 * Triển khai đầy đủ [MovieSourceProvider] cho https://yanhh3d.you/ (Laravel SSR + AJAX + StreamRPT1/FB/Embed).
 * - Khai thác Spotlight (`#trending-home`), Mới cập nhật, Top 10 BXH (`#top-viewed-day`),
 *   18+ danh mục/thể loại phân trang, Lịch chiếu AJAX CSRF (`/ajax/sever/load-lich-chieu`),
 *   Tìm kiếm HTML (`/search?keysearch=`) + AJAX JSON (`/ajax/search/suggest`),
 *   Bộ lọc nâng cao (Thể loại, Định dạng, Quốc gia, Năm, Sắp xếp),
 *   Chi tiết phim đầy đủ (`.anisc-info`) + Đa tab âm thanh (`Thuyết Minh`, `Vietsub`) & Đa server (`#list_sv .btn3dsv`),
 *   Giải mã luồng `data-obf -> pU` (`stream-plain`), `play-fb-v8 -> cccc`, `/embed/` & fallback [HeadlessWebViewSniffer].
 * - Chống chặn & tối ưu: Mobile Chrome UA, CookieJar phiên Laravel/Cloudflare, Timeout, Retry backoff trên [Dispatchers.IO].
 */
object YanHh3dNowSourceProvider : MovieSourceProvider {

    @Volatile
    var YAN_NOW_BASE: String = "https://yanhh3d.you"
    const val SOURCE_ID = "YanHH3DNow"
    const val SOURCE_NAME = "YanHH3D Now"

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private const val CACHE_TTL_MS = 20L * 60L * 1000L
    private const val STREAM_CACHE_TTL_MS = 6L * 60L * 1000L

    override val sourceId: String = SOURCE_ID
    override val sourceName: String = SOURCE_NAME
    override val baseUrl: String get() = YAN_NOW_BASE

    internal val httpHelper = BaseSourceHttpClient(
        tag = "YanHH3DNow",
        userAgent = MOBILE_UA,
        defaultReferer = "$YAN_NOW_BASE/",
        defaultTimeoutMs = 9500L,
        cacheCapacity = 64
    )

    fun updateBaseUrl(newBase: String) {
        val clean = newBase.trim().trimEnd('/')
        if (clean.isBlank() || clean.equals(YAN_NOW_BASE, ignoreCase = true)) return
        YAN_NOW_BASE = clean
        YanHh3dNowScraper.YAN_NOW_BASE = clean
        httpHelper.updateDefaultReferer("$clean/")
        httpHelper.cache.clear()
        YanHh3dNowScraper.clearDomainCache()
    }

    fun encodeUrlParam(raw: String): String =
        URLEncoder.encode(raw.trim(), "UTF-8")

    fun buildStreamHeaders(streamUrl: String, refererUrl: String = "$YAN_NOW_BASE/"): Map<String, String> {
        val safeReferer = if (refererUrl.startsWith("http", ignoreCase = true)) refererUrl else "$YAN_NOW_BASE/"
        val origin = runCatching {
            val u = URI(safeReferer)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else YAN_NOW_BASE
        }.getOrDefault(YAN_NOW_BASE)
        val streamOrigin = runCatching {
            val u = URI(streamUrl)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else origin
        }.getOrDefault(origin)
        // Các mirror streamrpt* ưu tiên origin/referer của chính iframe streamrpt khi phát segment/playlist
        val isStreamRpt = YanHh3dNowScraper.isStreamRptHost(streamUrl)
        val effectiveReferer = if (isStreamRpt) "$streamOrigin/" else safeReferer
        val effectiveOrigin = if (isStreamRpt) streamOrigin else origin
        return mapOf(
            "Referer" to effectiveReferer,
            "Origin" to effectiveOrigin,
            "User-Agent" to MOBILE_UA
        )
    }

    internal suspend fun fetchPageHtml(
        url: String,
        referer: String = "$YAN_NOW_BASE/",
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

    internal suspend fun fetchJsonAjax(
        url: String,
        referer: String = "$YAN_NOW_BASE/",
        timeoutMs: Long = 7500L
    ): String = httpHelper.getWithRetry(
        url = url,
        referer = referer,
        accept = "application/json, text/javascript, */*; q=0.01",
        extraHeaders = mapOf("X-Requested-With" to "XMLHttpRequest"),
        timeoutMs = timeoutMs,
        maxAttempts = 2
    )

    internal suspend fun postAjaxForm(
        url: String,
        formParams: Map<String, String>,
        csrfToken: String,
        referer: String = "$YAN_NOW_BASE/"
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val fb = FormBody.Builder()
        for ((k, v) in formParams) fb.add(k, v)
        val req = Request.Builder()
            .url(url)
            .post(fb.build())
            .header("User-Agent", MOBILE_UA)
            .header("Referer", referer)
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
            .header("X-CSRF-TOKEN", csrfToken)
            .header("X-Requested-With", "XMLHttpRequest")
            .build()
        httpHelper.client.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    fun toMovieItem(m: DonghuaMovie, yearHint: Int = 0): MovieItem {
        val slug = m.slug?.takeIf { it.isNotBlank() } ?: m.id
        val parsedYear = if (yearHint > 1900) {
            yearHint
        } else {
            Regex("""\b(19\d{2}|20\d{2})\b""").find("${m.studio} ${m.originalTitle}")
                ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        }
        val viewsNumLong = (m.viewsNum * 1000.0).toLong().coerceAtLeast(0L)
        return MovieItem(
            id = slug,
            title = m.title,
            originTitle = m.originalTitle.ifBlank { m.title },
            posterUrl = m.poster,
            thumbUrl = m.thumb.orEmpty().ifBlank { m.poster },
            latestEpisode = m.latestEp.coerceAtLeast(1),
            quality = m.quality.ifBlank { "1080p" },
            year = parsedYear,
            sourceId = SOURCE_ID,
            slug = slug,
            rating = m.rating,
            audioModes = m.audioModes.ifEmpty { listOf("Thuyết Minh", "Vietsub") },
            genres = m.genres,
            totalEpisodes = m.totalEp,
            viewCount = viewsNumLong,
            statusLabel = m.statusLabel
        )
    }

    private fun resolveCategoryPath(rawSlug: String): String {
        val clean = rawSlug.trim().trim('/')
        if (clean.isBlank() || clean.equals("Tất cả", true) || clean == "__all__") {
            return "moi-cap-nhat"
        }
        if (clean.startsWith("topic:", ignoreCase = true)) {
            return when (clean.lowercase()) {
                "topic:phim-hot" -> "moi-cap-nhat"
                "topic:phim-chieu-rap" -> "phim-le"
                "topic:phim-bo" -> "dang-chieu"
                "topic:phim-hanh-dong" -> "the-loai/hhkungfu"
                "topic:tinh-cam" -> "the-loai/co-trang"
                else -> "moi-cap-nhat"
            }
        }
        val topRoutes = setOf(
            "moi-cap-nhat", "hoat-hinh-3d", "hoat-hinh-2d", "hoat-hinh-4k",
            "hoat-hinh-ai", "hoan-thanh", "dang-chieu", "phim-le"
        )
        return when {
            clean.contains("/") -> clean
            clean.lowercase() in topRoutes -> clean.lowercase()
            else -> "the-loai/$clean"
        }
    }

    override suspend fun getHome(page: Int): ProviderHomeFeed = coroutineScope {
        val safePage = page.coerceAtLeast(1)
        val cacheKey = "now_provider_home_$safePage"
        httpHelper.getCached<ProviderHomeFeed>(cacheKey)?.let { return@coroutineScope it }

        if (safePage > 1) {
            val paged = YanHh3dNowScraper.fetchMoviesByPath("moi-cap-nhat", safePage, YAN_NOW_BASE, SOURCE_NAME)
            val items = paged.movies.map { toMovieItem(it) }
            val feed = ProviderHomeFeed(
                latestUpdated = items,
                animations = items,
                page = safePage,
                totalPages = paged.totalPages.coerceAtLeast(safePage)
            )
            if (items.isNotEmpty()) httpHelper.setCached(cacheKey, feed, CACHE_TTL_MS)
            return@coroutineScope feed
        }

        val homeHtmlTask = async { runCatching { fetchPageHtml("$YAN_NOW_BASE/", bypassCache = false) }.getOrDefault("") }
        val latestPageTask = async { YanHh3dNowScraper.fetchMoviesByPath("moi-cap-nhat", 1, YAN_NOW_BASE, SOURCE_NAME) }
        val ongoingTask = async { YanHh3dNowScraper.fetchMoviesByPath("dang-chieu", 1, YAN_NOW_BASE, SOURCE_NAME) }
        val singleTask = async { YanHh3dNowScraper.fetchMoviesByPath("phim-le", 1, YAN_NOW_BASE, SOURCE_NAME) }
        val anim3dTask = async { YanHh3dNowScraper.fetchMoviesByPath("hoat-hinh-3d", 1, YAN_NOW_BASE, SOURCE_NAME) }

        val homeHtml = homeHtmlTask.await()
        val latestPaged = latestPageTask.await()
        val ongoingPaged = ongoingTask.await()
        val singlePaged = singleTask.await()
        val anim3dPaged = anim3dTask.await()

        val spotlight = if (homeHtml.isNotBlank()) {
            YanHh3dNowScraper.parseSpotlightHtml(homeHtml, YAN_NOW_BASE, SOURCE_NAME).map { toMovieItem(it) }
        } else emptyList()

        val homeLatest = if (latestPaged.movies.isNotEmpty()) {
            latestPaged.movies
        } else if (homeHtml.isNotBlank()) {
            YanHh3dNowScraper.parseMoviesListHtml(homeHtml, YAN_NOW_BASE, SOURCE_NAME).movies
        } else emptyList()

        val feed = ProviderHomeFeed(
            spotlight = spotlight.ifEmpty { homeLatest.take(10).map { toMovieItem(it) } },
            latestUpdated = homeLatest.map { toMovieItem(it) },
            series = ongoingPaged.movies.map { toMovieItem(it) },
            singleMovies = singlePaged.movies.map { toMovieItem(it) },
            animations = anim3dPaged.movies.map { toMovieItem(it) }.ifEmpty { homeLatest.map { toMovieItem(it) } },
            page = 1,
            totalPages = maxOf(latestPaged.totalPages, anim3dPaged.totalPages, 1)
        )
        if (feed.latestUpdated.isNotEmpty()) {
            httpHelper.setCached(cacheKey, feed, CACHE_TTL_MS)
        }
        feed
    }

    override suspend fun getByCategory(categorySlug: String, page: Int): List<MovieItem> {
        val safePage = page.coerceAtLeast(1)
        val clean = categorySlug.trim().trim('/')
        if (clean.startsWith("topic:", ignoreCase = true)) {
            return when (clean.lowercase()) {
                "topic:phim-hot" -> {
                    val top = if (safePage == 1) {
                        runCatching { YanHh3dNowScraper.fetchRealtimeTrendingTop10(YAN_NOW_BASE, SOURCE_NAME) }.getOrDefault(emptyList())
                    } else emptyList()
                    val latest = YanHh3dNowScraper.fetchMoviesByPath("moi-cap-nhat", safePage, YAN_NOW_BASE, SOURCE_NAME).movies
                    MovieRepository.mergeCatalogPages(top, latest).map { toMovieItem(it) }
                }
                "topic:phim-hanh-dong" -> coroutineScope {
                    val kf = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/hhkungfu", safePage, YAN_NOW_BASE, SOURCE_NAME).movies }
                    val kh = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/kiem-hiep", safePage, YAN_NOW_BASE, SOURCE_NAME).movies }
                    MovieRepository.mergeCatalogPages(kf.await(), kh.await()).map { toMovieItem(it) }
                }
                "topic:tinh-cam" -> coroutineScope {
                    val hd = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/hien-dai", safePage, YAN_NOW_BASE, SOURCE_NAME).movies }
                    val ct = async { YanHh3dNowScraper.fetchMoviesByPath("the-loai/co-trang", safePage, YAN_NOW_BASE, SOURCE_NAME).movies }
                    MovieRepository.mergeCatalogPages(hd.await(), ct.await()).map { toMovieItem(it) }
                }
                else -> {
                    val path = resolveCategoryPath(clean)
                    YanHh3dNowScraper.fetchMoviesByPath(path, safePage, YAN_NOW_BASE, SOURCE_NAME).movies.map { toMovieItem(it) }
                }
            }
        }
        val path = resolveCategoryPath(categorySlug)
        val res = YanHh3dNowScraper.fetchMoviesByPath(
            path = path,
            page = safePage,
            baseUrl = YAN_NOW_BASE,
            sourceName = SOURCE_NAME
        )
        return res.movies.map { toMovieItem(it) }
    }

    override suspend fun search(keyword: String, limit: Int): List<MovieItem> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val cacheKey = "now_provider_search_${q.lowercase()}_$limit"
        httpHelper.getCached<List<MovieItem>>(cacheKey)?.let { return it }

        val encoded = encodeUrlParam(q)
        val htmlMovies = runCatching {
            val html = fetchPageHtml("$YAN_NOW_BASE/search?keysearch=$encoded", referer = "$YAN_NOW_BASE/")
            YanHh3dNowScraper.parseMoviesListHtml(html, YAN_NOW_BASE, SOURCE_NAME).movies
        }.getOrDefault(emptyList())

        val combined = if (htmlMovies.isNotEmpty()) {
            htmlMovies
        } else {
            runCatching {
                val json = fetchJsonAjax("$YAN_NOW_BASE/ajax/search/suggest?ajaxSearch=1&keysearch=$encoded")
                YanHh3dNowScraper.parseAjaxSearchSuggestJson(json, YAN_NOW_BASE, SOURCE_NAME)
            }.getOrDefault(emptyList())
        }
        val mapped = combined.take(limit.coerceAtLeast(1)).map { toMovieItem(it) }
        if (mapped.isNotEmpty()) {
            httpHelper.setCached(cacheKey, mapped, CACHE_TTL_MS)
        }
        return mapped
    }

    override suspend fun filter(filter: MovieFilter): List<MovieItem> {
        val safePage = filter.page.coerceAtLeast(1)
        val primarySlug = filter.categorySlug?.takeIf { it.isNotBlank() }
            ?: filter.typeSlug?.takeIf { it.isNotBlank() }
            ?: "moi-cap-nhat"
        val path = resolveCategoryPath(primarySlug)
        var items = YanHh3dNowScraper.fetchMoviesByPath(
            path = path,
            page = safePage,
            baseUrl = YAN_NOW_BASE,
            sourceName = SOURCE_NAME
        ).movies.map { toMovieItem(it) }

        val country = filter.countrySlug?.trim()?.lowercase().orEmpty()
        if (country.isNotBlank() && country != "all" && country != "tat-ca") {
            val filteredCountry = items.filter { item ->
                val text = "${item.title} ${item.originTitle} ${item.genres.joinToString(" ")}".lowercase()
                when {
                    country.contains("nhat") || country == "jp" ->
                        text.contains("nhật") || text.contains("anime")
                    country.contains("trung") || country == "cn" ->
                        !text.contains("anime nhật")
                    else -> true
                }
            }
            if (filteredCountry.isNotEmpty()) items = filteredCountry
        }

        val targetYear = filter.year
        if (targetYear != null && targetYear > 1900) {
            val matchedYear = items.filter { it.year == targetYear || it.year == 0 }
            if (matchedYear.any { it.year == targetYear }) {
                items = matchedYear.filter { it.year == targetYear }
            }
        }

        return when (filter.sortField?.lowercase()) {
            "view", "views", "popular" -> {
                val topSlugs = runCatching {
                    YanHh3dNowScraper.fetchRealtimeTrendingTop10(YAN_NOW_BASE, SOURCE_NAME, bypassCache = false)
                }.getOrDefault(emptyList()).mapIndexed { idx, m -> m.slug.orEmpty() to (1000 - idx) }.toMap()
                items.sortedByDescending { item ->
                    maxOf(item.viewCount, (topSlugs[item.slug] ?: 0).toLong() * 1000L)
                }
            }
            "year" -> items.sortedByDescending { it.year }
            "latest", "episode" -> items.sortedByDescending { it.latestEpisode }
            "name", "title" -> items.sortedBy { VietnameseSearch.removeVietnameseTones(it.title) }
            else -> items
        }
    }

    override suspend fun getGenres(): List<TaxonomyOption> {
        httpHelper.getCached<List<TaxonomyOption>>("now_provider_genres")?.let { return it }
        val cats = YanHh3dNowScraper.fetchCategories(YAN_NOW_BASE, SOURCE_NAME)
        val seen = HashSet<String>()
        val opts = cats.mapNotNull { g ->
            val slug = g.sourceSlug?.trim().orEmpty()
            if (slug.isBlank() || g.id == "Tất cả" || !seen.add(slug)) null
            else TaxonomyOption(name = g.label, slug = slug)
        }
        if (opts.isNotEmpty()) httpHelper.setCached("now_provider_genres", opts, 60L * 60L * 1000L)
        return opts
    }

    override suspend fun getCountries(): List<TaxonomyOption> = listOf(
        TaxonomyOption(name = "Trung Quốc", slug = "trung-quoc"),
        TaxonomyOption(name = "Nhật Bản", slug = "nhat-ban")
    )

    override suspend fun getDetail(slugOrId: String): MovieDetail? {
        val cleanSlug = slugOrId.trim().trimEnd('/').substringAfterLast('/').substringBefore('?')
        if (cleanSlug.isBlank()) return null
        val cacheKey = "now_provider_detail_$cleanSlug"
        httpHelper.getCached<MovieDetail>(cacheKey)?.let { return it }

        val resolvedPair = if (slugOrId.startsWith("http", ignoreCase = true)) {
            val u = slugOrId.trim()
            val h = runCatching { fetchPageHtml(u, referer = "$YAN_NOW_BASE/") }.getOrNull().orEmpty()
            u to h
        } else {
            YanHh3dNowScraper.resolveDetailPageWithHtml(cleanSlug, baseUrl = YAN_NOW_BASE)
                ?: ("$YAN_NOW_BASE/$cleanSlug" to "")
        }
        val targetUrl = resolvedPair.first
        val detailHtml = resolvedPair.second.ifBlank {
            runCatching { fetchPageHtml(targetUrl, referer = "$YAN_NOW_BASE/") }.getOrNull().orEmpty()
        }
        if (detailHtml.isBlank()) return null

        val doc = Jsoup.parse(detailHtml, YAN_NOW_BASE)
        val meta = YanHh3dNowScraper.parseDetailMetadata(detailHtml, YAN_NOW_BASE, preParsedDoc = doc)
        val resolvedSlug = targetUrl.trimEnd('/').substringAfterLast('/')
        val watchHref = doc.select("a[href]").mapNotNull { a ->
            val h = a.absUrl("href")
            val isWatch = h.contains("/$resolvedSlug/tap-", ignoreCase = true) ||
                h.contains("/sever2/$resolvedSlug/", ignoreCase = true) ||
                (h.contains("/$resolvedSlug/") && !h.endsWith("/$resolvedSlug") && !h.endsWith("/$resolvedSlug/"))
            if (!isWatch) null else (h to a.text().trim())
        }.let { cands ->
            cands.firstOrNull { (h, text) -> !YanHh3dNowScraper.isTrailerLabelOrSlug(text, h.substringAfterLast('/')) }?.first
                ?: cands.firstOrNull()?.first
        }

        val servers = mutableListOf<ServerData>()
        if (!watchHref.isNullOrBlank()) {
            val detailResult = YanHh3dNowScraper.fetchMovieDetail(
                slug = resolvedSlug,
                movieUrl = targetUrl,
                movieTitle = meta.title.ifBlank { null },
                baseUrl = YAN_NOW_BASE,
                sourceName = SOURCE_NAME,
                fallbackDesc = meta.description,
                preloadedHtml = detailHtml
            )
            for (grp in detailResult.serverGroups) {
                val cleanServerName = grp.serverName.removePrefix("$SOURCE_NAME • ").trim()
                val eps = grp.episodes.mapNotNull { ep ->
                    val pageUrl = ep.wpPageUrl.orEmpty()
                    val srvType = ep.wpServerType.orEmpty()
                    val playSpec = when {
                        ep.linkM3u8.isNotBlank() -> ep.linkM3u8
                        pageUrl.isNotBlank() && srvType.startsWith("now:") -> "$pageUrl#$srvType"
                        pageUrl.isNotBlank() -> pageUrl
                        ep.linkEmbed.isNotBlank() -> ep.linkEmbed
                        else -> ""
                    }
                    if (playSpec.isBlank()) null
                    else Episode(
                        name = ep.name,
                        slug = ep.slug,
                        playUrl = playSpec,
                        isDirectStream = ep.linkM3u8.isNotBlank()
                    )
                }
                if (eps.isNotEmpty()) {
                    servers.add(ServerData(serverName = cleanServerName, episodes = eps))
                }
            }
        }

        val maxEpCount = servers.maxOfOrNull { it.episodes.size } ?: 0
        val detail = MovieDetail(
            id = resolvedSlug,
            title = meta.title.ifBlank { resolvedSlug.replace('-', ' ') },
            originTitle = meta.originTitle.ifBlank { meta.title },
            description = meta.description,
            status = meta.status,
            genres = meta.genres,
            countries = meta.countries.ifEmpty { listOf("Trung Quốc") },
            year = meta.year,
            posterUrl = meta.posterUrl,
            thumbUrl = meta.posterUrl,
            latestEpisode = maxOf(meta.latestEp, maxEpCount, 1),
            totalEpisodes = maxOf(meta.totalEp, meta.latestEp, maxEpCount, 1),
            quality = meta.quality.ifBlank { "4K HDR" },
            servers = servers
        )
        if (detail.title.isNotBlank()) {
            httpHelper.setCached(cacheKey, detail, CACHE_TTL_MS)
        }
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
            return VideoStream(streamUrl = raw, headers = buildStreamHeaders(raw, "$YAN_NOW_BASE/"))
        }

        val hasServerFragment = raw.contains("#now:")
        val watchPageUrl = YanHh3dNowScraper.migrateLegacyDomainUrl(raw.substringBefore("#now:").trim())
        val serverKey = if (hasServerFragment) "now:${raw.substringAfter("#now:").trim()}" else "now:AUTO"

        val sr = if (YanHh3dNowScraper.isYanNowUrl(watchPageUrl) || hasServerFragment) {
            YanHh3dNowScraper.resolveStream(
                watchPageUrl = watchPageUrl,
                serverKey = serverKey,
                refererBase = YAN_NOW_BASE,
                context = context
            )
        } else {
            resolveEmbedWithFallback(raw, "$YAN_NOW_BASE/", context)
        }

        if (sr.linkM3u8.isBlank()) return null
        val hdrs = sr.headers.ifEmpty { buildStreamHeaders(sr.linkM3u8, watchPageUrl) }
        return VideoStream(
            streamUrl = sr.linkM3u8,
            headers = hdrs,
            subtitleUrl = sr.subtitleUrl,
            storyboardUrl = sr.storyboardUrl
        )
    }

    internal suspend fun resolveEmbedWithFallback(
        embedUrl: String,
        refererUrl: String,
        context: Context?,
        preloadedHtml: String? = null
    ): StreamResult {
        val cacheKey = "now_embed_stream_${embedUrl}_$refererUrl"
        httpHelper.getCached<StreamResult>(cacheKey)?.let { if (it.linkM3u8.isNotBlank()) return it }

        val html = preloadedHtml?.takeIf { it.isNotBlank() } ?: runCatching {
            fetchPageHtml(embedUrl, referer = refererUrl, timeoutMs = 7000L)
        }.getOrNull().orEmpty()

        val extracted = HtmlStreamExtractor.extractStreamFromEmbedHtml(html, embedUrl, MOBILE_UA)
        if (extracted != null && extracted.streamUrl.isNotBlank()) {
            val sr = StreamResult(
                linkEmbed = embedUrl,
                linkM3u8 = extracted.streamUrl,
                headers = extracted.headers,
                subtitleUrl = extracted.subtitleUrl,
                storyboardUrl = extracted.storyboardUrl
            )
            httpHelper.setCached(cacheKey, sr, STREAM_CACHE_TTL_MS)
            return sr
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
                val sr = StreamResult(
                    linkEmbed = embedUrl,
                    linkM3u8 = sniffed.streamUrl,
                    headers = sniffed.headers,
                    subtitleUrl = sniffed.subtitleUrl,
                    storyboardUrl = sniffed.storyboardUrl
                )
                httpHelper.setCached(cacheKey, sr, STREAM_CACHE_TTL_MS)
                return sr
            }
        }
        AppDiagnostics.log("YanHH3DNow", "Không bắt được stream trực tiếp từ $embedUrl")
        return StreamResult(linkEmbed = embedUrl, linkM3u8 = "")
    }
}
