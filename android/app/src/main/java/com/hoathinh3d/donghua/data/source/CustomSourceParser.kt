package com.hoathinh3d.donghua.data.source

import android.content.Context
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.core.HttpClientProvider
import com.hoathinh3d.donghua.data.model.CatalogPageResult
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.DonghuaSource
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.GenreItem
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.model.StreamResult
import com.hoathinh3d.donghua.player.HeadlessWebViewSniffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

object CustomSourceParser {

    private const val CUSTOM_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    data class ProbeResult(
        val ok: Boolean,
        val hostname: String,
        val pingMs: Int,
        val detectedType: String,
        val quality: String,
        val note: String,
        val resolvedUrl: String = "",
        val detectedMoviesCount: Int = 0
    )

    private fun customHttpHeaders(url: String, referer: String? = null): Map<String, String> {
        val origin = extractOrigin(referer ?: url)
        return mapOf(
            "User-Agent" to CUSTOM_MOBILE_UA,
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to (referer ?: "$origin/")
        )
    }

    internal data class CustomFetchResult(
        val finalUrl: String,
        val body: String,
        val contentType: String = ""
    )

    internal suspend fun fetchCustomResponse(
        url: String,
        timeoutMs: Long = 8000L,
        referer: String? = null
    ): CustomFetchResult {
        val resp = HttpClientProvider.getTextWithHeaders(
            url = url,
            headers = customHttpHeaders(url, referer),
            timeoutMs = timeoutMs
        )
        return CustomFetchResult(
            finalUrl = resp.finalUrl.ifBlank { url },
            body = resp.body,
            contentType = resp.headers["content-type"].orEmpty()
        )
    }

    internal suspend fun fetchCustomText(
        url: String,
        timeoutMs: Long = 8000L,
        referer: String? = null
    ): Pair<String, String> {
        val res = fetchCustomResponse(url, timeoutMs, referer)
        return res.finalUrl to res.body
    }

    fun isM3u8Url(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        return Regex("""\.m3u8(?:[?#&]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
    }

    fun isDirectBinaryVideoUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        return Regex("""\.(?:mp4|mkv|webm|flv|mov|avi)(?:[?#&]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
    }

    fun isM3u8Payload(url: String, contentType: String = "", body: String = ""): Boolean {
        if (isM3u8Url(url)) return true
        if (contentType.contains("mpegurl", ignoreCase = true)) return true
        return body.trimStart().startsWith("#EXTM3U")
    }

    fun isDirectVideoPayload(url: String, contentType: String = ""): Boolean {
        if (isDirectBinaryVideoUrl(url)) return true
        return contentType.trim().lowercase().startsWith("video/")
    }

    fun looksLikeEmbedUrl(url: String): Boolean {
        val low = url.lowercase().trim()
        if (low.isEmpty()) return false
        if (isM3u8Url(low) || isDirectBinaryVideoUrl(low)) return false
        return low.contains("/embed") ||
            low.contains("embed.") ||
            low.contains("embed.php") ||
            low.contains("/player") ||
            low.contains("player.") ||
            low.contains("/iframe") ||
            low.contains("/e/") ||
            low.contains("?url=http") ||
            low.contains("&url=http") ||
            low.contains("ok.ru/videoembed") ||
            low.contains("streamtape.") ||
            low.contains("dood") ||
            low.contains("mixdrop.")
    }

    fun isLikelyDirectOrEmbedUrl(url: String): Boolean {
        return isM3u8Url(url) || isDirectBinaryVideoUrl(url) || looksLikeEmbedUrl(url)
    }

    private fun resolveCdnPosterUrl(rawPoster: String, cdnBase: String, pathImage: String = ""): String {
        val clean = rawPoster.trim()
        if (clean.isEmpty() || clean.equals("null", ignoreCase = true)) return ""
        return when {
            clean.startsWith("http://", true) || clean.startsWith("https://", true) -> clean
            clean.startsWith("//") -> "https:$clean"
            pathImage.startsWith("http", true) -> "${pathImage.trimEnd('/')}/${clean.trimStart('/')}"
            !clean.contains('/') && cdnBase.contains("ophim", ignoreCase = true) ->
                "${cdnBase.trimEnd('/')}/uploads/movies/${clean.trimStart('/')}"
            cdnBase.startsWith("http", true) -> "${cdnBase.trimEnd('/')}/${clean.trimStart('/')}"
            else -> ""
        }
    }

    private fun looksLikeCloudflareChallenge(body: String): Boolean {
        if (body.length > 35_000) return false
        val low = body.lowercase()
        return (low.contains("just a moment") && low.contains("cf-chl")) ||
            low.contains("enable javascript and cookies to continue") ||
            low.contains("challenge-platform/h/b")
    }

    private fun shouldSkipNavHref(rawHref: String, baseHost: String): Boolean {
        val low = rawHref.lowercase().trim()
        if (low.isEmpty() || low == "/" || low.startsWith("#") || low.startsWith("javascript:") || low.startsWith("mailto:") || low.startsWith("tel:")) {
            return true
        }
        val badTokens = listOf(
            "/login", "/dang-nhap", "/register", "/dang-ky", "/logout", "/user/",
            "/account", "/profile", "/lien-he", "/contact", "/chinh-sach", "/privacy",
            "/terms", "/dieu-khoan", "/dmca", "/tim-kiem", "/search", "/lich-chieu",
            "/the-loai", "/danh-sach", "/quoc-gia", "/nam-phat-hanh", "/tag/", "/author/",
            "facebook.com", "t.me/", "telegram.me", "youtube.com", "tiktok.com", "zalo.me"
        )
        if (badTokens.any { low.contains(it) }) return true
        val path = low.substringAfter("://", low).substringAfter('/', "").substringBefore('?').trimEnd('/')
        if (path.isBlank()) return true
        val host = extractHost(rawHref)
        if (host.isNotBlank() && baseHost.isNotBlank() && !host.equals(baseHost, true) && !low.contains("/phim") && !low.contains("/movie")) {
            return false
        }
        return false
    }

    private fun movieLinkPriorityScore(href: String, text: String, poster: String): Int {
        var score = 0
        val low = href.lowercase()
        if (low.contains("/phim/") || low.contains("/movie/") || low.contains("/anime/") ||
            low.contains("/watch/") || low.contains("/xem-phim/") || low.contains("/detail/") ||
            low.contains("/series/")
        ) {
            score += 40
        }
        if (poster.isNotBlank() && !poster.contains("logo", true) && !poster.contains("avatar", true) && !poster.contains("icon", true)) {
            score += 20
        }
        if (text.length in 3..90) score += 10
        if (low.contains("logo") || low.contains("favicon")) score -= 50
        return score
    }

    internal fun extractMoviesFromHtmlOrScripts(
        body: String,
        pageUrl: String,
        source: DonghuaSource,
        forcedGenre: String? = null
    ): List<DonghuaMovie> {
        val origin = extractOrigin(pageUrl)
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()

        // 1. JSON API thuần (KKPhim / Ophim / NguonC / WP-JSON / custom array / detail JSON)
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val apiMovies = extractMoviesFromJsonText(trimmed, origin, source, forcedGenre, pageUrl)
            if (apiMovies.isNotEmpty()) return apiMovies
        }

        val doc = Jsoup.parse(body, pageUrl)
        val baseHost = extractHost(pageUrl)
        val found = mutableListOf<DonghuaMovie>()
        val seen = HashSet<String>()

        fun appendMovie(href: String, titleRaw: String, posterRaw: String, epLabel: String = "", qualityHint: String = "") {
            val cleanHref = href.trim()
            val cleanTitle = titleRaw.replace(Regex("\\s+"), " ").trim()
            if (cleanHref.isBlank() || cleanTitle.length < 2 || cleanTitle.length > 140) return
            if (shouldSkipNavHref(cleanHref, baseHost)) return
            if (!seen.add(cleanHref.substringBefore('#').trimEnd('/'))) return

            val slug = cleanHref.trimEnd('/').substringAfterLast('/').substringBefore('?').ifBlank {
                VietnameseSearch.removeVietnameseTones(cleanTitle).replace(Regex("[^a-z0-9]+"), "-").trim('-')
            }
            val parsedEp = Regex("""(\d+)""").find(epLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val genres = if (!forcedGenre.isNullOrBlank() && forcedGenre != "Tất cả") {
                listOf(forcedGenre)
            } else {
                listOf("Phim Hot")
            }
            found.add(
                DonghuaMovie(
                    id = "custom_${source.id}_${cleanHref.hashCode().toUInt()}",
                    slug = slug,
                    title = cleanTitle,
                    originalTitle = "Nguồn: ${source.name}",
                    studio = source.name,
                    latestEp = parsedEp,
                    totalEp = parsedEp.coerceAtLeast(1),
                    rating = 9.5,
                    views = "Web",
                    viewsNum = 1.5,
                    quality = qualityHint.ifBlank { source.quality },
                    audioModes = listOf("Thuyết Minh", "Vietsub"),
                    sources = listOf(source.id, source.name).distinct(),
                    genres = genres,
                    scheduleDay = "Chủ Nhật",
                    scheduleTime = "11:00",
                    poster = posterRaw,
                    thumb = posterRaw.takeIf { it.isNotBlank() },
                    customWebUrl = cleanHref,
                    streamIndex = found.size % 4
                )
            )
        }

        // 2. HTML CSS Selectors đa giao diện (Laravel, Halim WP, Ophim, Tailwind, Bootstrap...)
        val cardSelectors = listOf(
            ".flw-item, .film-item, .movie-item, .halim-item, .box-film, .movie-card, .film-card, .card-movie, .item-movie, article",
            ".grid > div:has(a[href]):has(img), .list-film li:has(a[href]):has(img), ul li:has(a[href]):has(img), div[class*=movie]:has(a[href]):has(img), div[class*=film]:has(a[href]):has(img), div[class*=card]:has(a[href]):has(img)"
        )
        for (selector in cardSelectors) {
            val cards = runCatching { doc.select(selector) }.getOrNull() ?: continue
            for (card in cards.take(48)) {
                val anchor = card.selectFirst("a[href*='/phim/'], a[href*='/movie/'], a[href*='/anime/'], a[href*='/watch/'], a[href*='/xem-phim/'], a[href]:has(img), a[href]")
                    ?: continue
                val href = anchor.absUrl("href").ifEmpty {
                    val raw = anchor.attr("href")
                    if (raw.startsWith("http", true)) raw else runCatching { URI(origin).resolve(raw).toString() }.getOrDefault(raw)
                }
                val img = card.selectFirst("img:not([src*=logo]):not([class*=logo])") ?: card.selectFirst("img")
                val poster = MovieRepository.extractPosterUrl(img, origin)
                val title = anchor.attr("title")
                    .ifEmpty { card.selectFirst("h2, h3, h4, .film-name, .movie-name, .title, .name, .entry-title")?.text().orEmpty() }
                    .ifEmpty { img?.attr("alt").orEmpty() }
                    .ifEmpty { anchor.text() }
                val epLabel = card.selectFirst(".episode, .ep, .tick-rate, .status, .badge, span[class*=ep]")?.text().orEmpty()
                if (movieLinkPriorityScore(href, title, poster) >= 10) {
                    appendMovie(href, title, poster, epLabel)
                }
            }
            if (found.isNotEmpty()) return found.take(30)
        }

        // 3. Fallback link bọc ảnh (a[href]:has(img)) có chấm điểm chống logo/rác
        val imgLinks = doc.select("a[href]:has(img)")
            .mapNotNull { a ->
                val href = a.absUrl("href").ifEmpty { a.attr("href") }
                val img = a.selectFirst("img")
                val poster = MovieRepository.extractPosterUrl(img, origin)
                val title = a.attr("title").ifEmpty { img?.attr("alt").orEmpty() }.ifEmpty { a.text() }.trim()
                val score = movieLinkPriorityScore(href, title, poster)
                if (score >= 15) Triple(score, a, Triple(href, title, poster)) else null
            }
            .sortedByDescending { it.first }
        for ((_, _, item) in imgLinks.take(36)) {
            appendMovie(item.first, item.second, item.third)
        }
        if (found.isNotEmpty()) return found.take(30)

        // 4. Embedded JSON trong SSR HTML: __NEXT_DATA__, self.__next_f.push, JSON-LD
        val nextDataJson = doc.selectFirst("script#__NEXT_DATA__")?.data().orEmpty()
        if (nextDataJson.isNotBlank()) {
            val parsedNext = extractMoviesFromEmbeddedJson(nextDataJson, origin, source, forcedGenre)
            if (parsedNext.isNotEmpty()) return parsedNext
        }

        if (body.contains("__next_f.push")) {
            val decodedFlight = decodeNextFlightText(body)
            val parsedFlight = extractMoviesFromEmbeddedJson(decodedFlight, origin, source, forcedGenre)
            if (parsedFlight.isNotEmpty()) return parsedFlight
        }

        val ldScripts = doc.select("script[type=application/ld+json]")
        for (sc in ldScripts) {
            val rawLd = sc.data().trim()
            if (rawLd.isBlank()) continue
            val parsedLd = extractMoviesFromJsonLd(rawLd, origin, source, forcedGenre)
            if (parsedLd.isNotEmpty()) return parsedLd
        }

        return emptyList()
    }

    internal fun extractMoviesFromJsonText(
        jsonText: String,
        baseOrigin: String,
        source: DonghuaSource,
        forcedGenre: String?,
        pageUrl: String = baseOrigin
    ): List<DonghuaMovie> {
        return try {
            val trimmed = jsonText.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                return extractMoviesFromJsonArray(arr, baseOrigin, source, forcedGenre, baseOrigin, pageUrl)
            }
            val obj = JSONObject(trimmed)
            val dataObj = obj.optJSONObject("data")
            val cdnDomain = dataObj?.optString("APP_DOMAIN_CDN_IMAGE")?.trimEnd('/').orEmpty()
            val pathImage = obj.optString("pathImage").trimEnd('/')
            val items = obj.optJSONArray("items")
                ?: dataObj?.optJSONArray("items")
                ?: dataObj?.optJSONArray("movies")
                ?: obj.optJSONArray("movies")
                ?: obj.optJSONArray("results")
                ?: obj.optJSONArray("data")
            if (items != null && items.length() > 0) {
                val resolvedCdn = when {
                    cdnDomain.startsWith("http", true) -> cdnDomain
                    pathImage.startsWith("http", true) -> pathImage
                    baseOrigin.contains("kkphim", true) || baseOrigin.contains("phimapi", true) -> "https://phimimg.com"
                    baseOrigin.contains("ophim", true) -> "https://img.ophim.live"
                    else -> baseOrigin
                }
                return extractMoviesFromJsonArray(items, baseOrigin, source, forcedGenre, resolvedCdn, pageUrl, pathImage)
            }
            parseSingleMovieFromDetailJson(obj, pageUrl, baseOrigin, source, forcedGenre)?.let { listOf(it) } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseSingleMovieFromDetailJson(
        obj: JSONObject,
        pageUrl: String,
        baseOrigin: String,
        source: DonghuaSource,
        forcedGenre: String?
    ): DonghuaMovie? {
        val dataObj = obj.optJSONObject("data")
        val itemObj = dataObj?.optJSONObject("item")
            ?: obj.optJSONObject("movie")
            ?: dataObj?.optJSONObject("movie")
            ?: obj
        val title = itemObj.optString("name")
            .ifBlank { itemObj.optString("title") }
            .ifBlank { itemObj.optJSONObject("title")?.optString("rendered").orEmpty() }
            .trim()
        val servers = parseJsonDetailServersFromObj(obj, baseOrigin, source.name)
        if (title.isBlank() && servers.isEmpty()) return null
        val effectiveTitle = title.ifBlank { source.name }
        val slug = itemObj.optString("slug").trim()
            .ifBlank { pageUrl.trimEnd('/').substringAfterLast('/').substringBefore('?') }
        val cdnBase = dataObj?.optString("APP_DOMAIN_CDN_IMAGE")?.trimEnd('/').orEmpty()
            .ifBlank {
                when {
                    baseOrigin.contains("kkphim", true) || baseOrigin.contains("phimapi", true) -> "https://phimimg.com"
                    baseOrigin.contains("ophim", true) -> "https://img.ophim.live"
                    else -> baseOrigin
                }
            }
        val rawPoster = itemObj.optString("poster_url")
            .ifBlank { itemObj.optString("thumb_url") }
            .ifBlank { itemObj.optString("poster") }
            .ifBlank { itemObj.optString("thumb") }
            .ifBlank { itemObj.optString("image") }
        val poster = resolveCdnPosterUrl(rawPoster, cdnBase, obj.optString("pathImage").trimEnd('/'))
        val maxEps = servers.maxOfOrNull { it.episodes.size } ?: 1
        val epRaw = itemObj.optString("episode_current").ifBlank { itemObj.optString("current_episode") }
        val epNum = maxOf(
            maxEps,
            Regex("""(\d+)""").find(epRaw)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        )
        val lang = itemObj.optString("lang")
        val isDub = lang.contains("Thuyết Minh", true) || lang.contains("Lồng Tiếng", true)
        val rawDesc = itemObj.optString("content")
            .ifBlank { itemObj.optString("description") }
            .replace(Regex("<[^>]+>"), "")
            .trim()
        val genres = if (!forcedGenre.isNullOrBlank() && forcedGenre != "Tất cả") listOf(forcedGenre) else listOf("Phim Hot")

        return DonghuaMovie(
            id = "custom_${source.id}_${(slug.ifBlank { pageUrl }).hashCode().toUInt()}",
            slug = slug.ifBlank { null },
            title = effectiveTitle,
            originalTitle = itemObj.optString("origin_name").ifBlank { itemObj.optString("original_name") }.ifBlank { "JSON API • ${source.name}" },
            studio = source.name,
            latestEp = epNum,
            totalEp = epNum,
            rating = 9.5,
            views = "JSON",
            viewsNum = 1.6,
            quality = itemObj.optString("quality").ifBlank { source.quality },
            audioModes = if (isDub) listOf("Thuyết Minh", "Vietsub") else listOf("Vietsub", "Thuyết Minh"),
            sources = listOf(source.id, source.name).distinct(),
            genres = genres,
            scheduleDay = "Chủ Nhật",
            scheduleTime = "10:00",
            poster = poster,
            thumb = poster.takeIf { it.isNotBlank() },
            description = rawDesc.takeIf { it.isNotBlank() },
            serverGroups = servers,
            customWebUrl = pageUrl,
            streamIndex = 0
        )
    }

    private fun extractMoviesFromJsonArray(
        arr: JSONArray,
        baseOrigin: String,
        source: DonghuaSource,
        forcedGenre: String?,
        cdnBase: String,
        pageUrl: String = baseOrigin,
        pathImage: String = ""
    ): List<DonghuaMovie> {
        val out = mutableListOf<DonghuaMovie>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length().coerceAtMost(40)) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("name")
                .ifBlank { o.optString("title") }
                .ifBlank { o.optJSONObject("title")?.optString("rendered").orEmpty() }
                .trim()
            val slug = o.optString("slug").trim()
            val explicitUrl = o.optString("url").ifBlank { o.optString("link") }.trim()
            val resolvedExplicit = when {
                explicitUrl.startsWith("http", true) -> explicitUrl
                explicitUrl.startsWith("/") -> "$baseOrigin$explicitUrl"
                else -> ""
            }
            val detailUrl = when {
                resolvedExplicit.isNotBlank() -> resolvedExplicit
                slug.isNotBlank() && pageUrl.contains("/v1/api", true) -> "$baseOrigin/v1/api/phim/$slug"
                slug.isNotBlank() && pageUrl.contains("/api/films", true) -> "$baseOrigin/api/film/$slug"
                slug.isNotBlank() -> "$baseOrigin/phim/$slug"
                else -> ""
            }
            val inlineM3u8 = o.optString("link_m3u8")
                .ifBlank { o.optString("m3u8") }
                .ifBlank { o.optString("stream_url") }
                .ifBlank { o.optString("video_url") }
                .trim()
            val inlineEmbed = o.optString("link_embed")
                .ifBlank { o.optString("embed") }
                .ifBlank { o.optString("embed_url") }
                .trim()
            if (title.isBlank() || (slug.isBlank() && detailUrl.isBlank() && inlineM3u8.isBlank() && inlineEmbed.isBlank())) continue
            val key = (slug.ifBlank { detailUrl.ifBlank { inlineM3u8.ifBlank { title } } }).lowercase()
            if (!seen.add(key)) continue

            val wpFeatured = o.optJSONObject("_embedded")
                ?.optJSONArray("wp:featuredmedia")
                ?.optJSONObject(0)
                ?.optString("source_url")
                .orEmpty()
            val rawPoster = wpFeatured
                .ifBlank { o.optString("poster_url_webp") }
                .ifBlank { o.optString("poster_url") }
                .ifBlank { o.optString("thumb_url") }
                .ifBlank { o.optString("poster") }
                .ifBlank { o.optString("thumb") }
                .ifBlank { o.optString("image") }
                .ifBlank { o.optString("thumbnail") }
                .trim()
            val poster = resolveCdnPosterUrl(rawPoster, cdnBase, pathImage)
            val epRaw = o.optString("episode_current")
                .ifBlank { o.optString("current_episode") }
                .ifBlank { o.optString("latestEp") }
            val epNum = Regex("""(\d+)""").find(epRaw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val totalEpRaw = o.optString("episode_total").ifBlank { o.optString("total_episodes") }
            val totalEp = Regex("""(\d+)""").find(totalEpRaw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(epNum) ?: epNum
            val quality = o.optString("quality").ifBlank { source.quality }
            val lang = o.optString("lang")
            val isDub = lang.contains("Thuyết Minh", true) || lang.contains("Lồng Tiếng", true)
            val orig = o.optString("origin_name")
                .ifBlank { o.optString("original_name") }
                .ifBlank { o.optString("originalTitle") }
                .ifBlank { "Nguồn: ${source.name}" }
            val rawDesc = o.optString("description")
                .ifBlank { o.optString("content") }
                .takeIf { it.isNotBlank() && it != "null" }
                ?.replace(Regex("<[^>]+>"), "")
                ?.trim()

            val genres = mutableListOf<String>()
            if (!forcedGenre.isNullOrBlank() && forcedGenre != "Tất cả") genres.add(forcedGenre)
            val cats = o.optJSONArray("category")
            if (cats != null) {
                for (cIdx in 0 until cats.length()) {
                    val catName = cats.optJSONObject(cIdx)?.optString("name")?.trim().orEmpty()
                    if (catName.isNotBlank() && !genres.contains(catName)) genres.add(catName)
                }
            }
            if (genres.isEmpty()) genres.add("Phim Hot")

            val inlineServers = parseJsonDetailServersFromObj(o, baseOrigin, source.name)

            out.add(
                DonghuaMovie(
                    id = "custom_${source.id}_${key.hashCode().toUInt()}",
                    slug = slug.ifBlank { null },
                    title = title,
                    originalTitle = orig,
                    studio = source.name,
                    latestEp = epNum,
                    totalEp = totalEp,
                    rating = 9.5,
                    views = "JSON",
                    viewsNum = 1.5,
                    quality = quality,
                    audioModes = if (isDub) listOf("Thuyết Minh", "Vietsub") else listOf("Vietsub", "Thuyết Minh"),
                    sources = listOf(source.id, source.name).distinct(),
                    genres = genres,
                    scheduleDay = "Chủ Nhật",
                    scheduleTime = "10:00",
                    poster = poster,
                    thumb = poster.takeIf { it.isNotBlank() },
                    description = rawDesc,
                    serverGroups = inlineServers.takeIf { it.isNotEmpty() },
                    customWebUrl = detailUrl.ifBlank { inlineM3u8.ifBlank { inlineEmbed } },
                    streamIndex = out.size % 4
                )
            )
        }
        return out
    }

    private fun decodeNextFlightText(html: String): String {
        val sb = StringBuilder(minOf(html.length, 260_000))
        val pushRegex = Regex("""self\.__next_f\.push\(\[1,"((?:\\.|[^"\\])*)"\]\)""")
        for (m in pushRegex.findAll(html)) {
            val chunk = m.groupValues[1]
                .replace("\\\"", "\"")
                .replace("\\/", "/")
                .replace("\\\\", "\\")
            sb.append(chunk).append('\n')
            if (sb.length > 260_000) break
        }
        return sb.toString()
    }

    private fun extractMoviesFromEmbeddedJson(
        payload: String,
        baseOrigin: String,
        source: DonghuaSource,
        forcedGenre: String?
    ): List<DonghuaMovie> {
        if (payload.isBlank()) return emptyList()
        val out = mutableListOf<DonghuaMovie>()
        val seen = HashSet<String>()
        val itemRegex = Regex(
            """"slug"\s*:\s*"([a-zA-Z0-9_-]{3,120})"[^\{\}]{0,500}"(?:name|title)"\s*:\s*"([^"]{2,120})"""",
            RegexOption.IGNORE_CASE
        )
        val reverseRegex = Regex(
            """"(?:name|title)"\s*:\s*"([^"]{2,120})"[^\{\}]{0,500}"slug"\s*:\s*"([a-zA-Z0-9_-]{3,120})"""",
            RegexOption.IGNORE_CASE
        )
        fun addMatch(slug: String, rawTitle: String, contextSnippet: String) {
            if (slug.equals("the-loai", true) || slug.equals("quoc-gia", true)) return
            if (!seen.add(slug.lowercase())) return
            val posterMatch = Regex(
                """"(?:poster_url|thumb_url|poster|thumb|image|thumbnail|cover)"\s*:\s*"((?:https?:)?//[^"]+|/[^"]+\.(?:jpg|jpeg|png|webp))"""",
                RegexOption.IGNORE_CASE
            ).find(contextSnippet)?.groupValues?.getOrNull(1).orEmpty()
            val poster = when {
                posterMatch.startsWith("http", true) -> posterMatch
                posterMatch.startsWith("//") -> "https:$posterMatch"
                posterMatch.startsWith("/") -> "$baseOrigin$posterMatch"
                else -> ""
            }
            val genres = if (!forcedGenre.isNullOrBlank() && forcedGenre != "Tất cả") listOf(forcedGenre) else listOf("Phim Hot")
            out.add(
                DonghuaMovie(
                    id = "custom_${source.id}_${slug.hashCode().toUInt()}",
                    slug = slug,
                    title = rawTitle.replace("\\u0026", "&").trim(),
                    originalTitle = "Nguồn: ${source.name}",
                    studio = source.name,
                    latestEp = 1,
                    totalEp = 1,
                    rating = 9.5,
                    views = "Web",
                    viewsNum = 1.5,
                    quality = source.quality,
                    audioModes = listOf("Thuyết Minh", "Vietsub"),
                    sources = listOf(source.id, source.name).distinct(),
                    genres = genres,
                    scheduleDay = "Chủ Nhật",
                    scheduleTime = "10:00",
                    poster = poster,
                    thumb = poster.takeIf { it.isNotBlank() },
                    customWebUrl = "$baseOrigin/phim/$slug",
                    streamIndex = out.size % 4
                )
            )
        }

        for (m in itemRegex.findAll(payload)) {
            val end = minOf(payload.length, m.range.last + 300)
            val start = maxOf(0, m.range.first - 120)
            addMatch(m.groupValues[1], m.groupValues[2], payload.substring(start, end))
            if (out.size >= 30) return out
        }
        for (m in reverseRegex.findAll(payload)) {
            val end = minOf(payload.length, m.range.last + 300)
            val start = maxOf(0, m.range.first - 120)
            addMatch(m.groupValues[2], m.groupValues[1], payload.substring(start, end))
            if (out.size >= 30) return out
        }
        return out
    }

    private fun extractMoviesFromJsonLd(
        jsonLd: String,
        baseOrigin: String,
        source: DonghuaSource,
        forcedGenre: String?
    ): List<DonghuaMovie> {
        return runCatching {
            val out = mutableListOf<DonghuaMovie>()
            val obj = JSONObject(jsonLd)
            val listArr = obj.optJSONArray("itemListElement") ?: return emptyList()
            for (i in 0 until listArr.length().coerceAtMost(30)) {
                val entry = listArr.optJSONObject(i) ?: continue
                val item = entry.optJSONObject("item") ?: entry
                val name = item.optString("name").trim()
                val url = item.optString("url").trim()
                if (name.length < 2 || !url.startsWith("http", true)) continue
                val img = item.optString("image").trim()
                val genres = if (!forcedGenre.isNullOrBlank() && forcedGenre != "Tất cả") listOf(forcedGenre) else listOf("Phim Hot")
                out.add(
                    DonghuaMovie(
                        id = "custom_${source.id}_${url.hashCode().toUInt()}",
                        slug = url.trimEnd('/').substringAfterLast('/'),
                        title = name,
                        originalTitle = "Nguồn: ${source.name}",
                        studio = source.name,
                        latestEp = 1,
                        totalEp = 1,
                        rating = 9.5,
                        views = "Web",
                        viewsNum = 1.5,
                        quality = source.quality,
                        audioModes = listOf("Thuyết Minh", "Vietsub"),
                        sources = listOf(source.id, source.name).distinct(),
                        genres = genres,
                        scheduleDay = "Chủ Nhật",
                        scheduleTime = "10:00",
                        poster = img,
                        thumb = img.takeIf { it.isNotBlank() },
                        customWebUrl = url,
                        streamIndex = i % 4
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private suspend fun probeStandardCmsCatalog(
        origin: String,
        source: DonghuaSource,
        forcedGenre: String?
    ): CatalogPageResult? = coroutineScope {
        val candidatePaths = listOf(
            "/v1/api/danh-sach/phim-moi-cap-nhat",
            "/api/films/phim-moi-cap-nhat",
            "/danh-sach/phim-moi-cap-nhat",
            "/wp-json/wp/v2/posts?per_page=20&_embed=wp:featuredmedia"
        )
        val checks = candidatePaths.map { path ->
            async {
                withTimeoutOrNull(4000L) {
                    runCatching {
                        val target = "$origin$path"
                        val (finalUrl, text) = fetchCustomText(target, timeoutMs = 3800L)
                        val movies = extractMoviesFromHtmlOrScripts(text, finalUrl, source, forcedGenre)
                        if (movies.isNotEmpty()) {
                            CatalogPageResult(movies, 1, 2)
                        } else null
                    }.getOrNull()
                }
            }
        }
        checks.firstNotNullOfOrNull { it.await() }
    }

    suspend fun probeCustomSource(rawUrl: String, selectedType: String, selectedQuality: String): ProbeResult {
        val normalized = normalizeUrl(rawUrl)
        val host = extractHost(normalized)
        if (host.isBlank()) {
            return ProbeResult(false, "", 0, selectedType, selectedQuality, "URL không hợp lệ")
        }
        val pingMs = HttpClientProvider.measureLatencyMs(normalized)

        var fetchOk = false
        var autoDetected = selectedType
        var hintCount = 0
        var resolvedFinalUrl = normalized
        var challengeBlocked = false
        var isDirectOrEmbedDetected = false
        try {
            val resp = if (isDirectBinaryVideoUrl(normalized)) {
                val headRes = HttpClientProvider.probeEndpoint(normalized, customHttpHeaders(normalized), timeoutMs = 5000L)
                CustomFetchResult(
                    finalUrl = headRes.finalUrl.ifBlank { normalized },
                    body = headRes.body,
                    contentType = headRes.headers["content-type"].orEmpty()
                )
            } else {
                fetchCustomResponse(normalized, timeoutMs = 6500L)
            }
            val finalUrl = resp.finalUrl
            val body = resp.body
            val contentType = resp.contentType
            resolvedFinalUrl = finalUrl
            val trimmed = body.trim()
            fetchOk = trimmed.isNotEmpty() || isDirectVideoPayload(finalUrl, contentType) || isM3u8Payload(finalUrl, contentType, trimmed)
            challengeBlocked = looksLikeCloudflareChallenge(trimmed)

            val probeStub = DonghuaSource(
                id = "probe_${host.hashCode()}",
                name = host.substringBefore('.').uppercase(),
                url = finalUrl,
                hostname = host,
                type = selectedType,
                ping = "${pingMs}ms",
                quality = selectedQuality,
                desc = "",
                enabled = true,
                isCustom = true
            )

            autoDetected = when {
                isM3u8Payload(finalUrl, contentType, trimmed) -> {
                    hintCount = 1
                    isDirectOrEmbedDetected = true
                    "M3U8 Stream"
                }
                isDirectVideoPayload(finalUrl, contentType) -> {
                    hintCount = 1
                    isDirectOrEmbedDetected = true
                    "MP4 Direct"
                }
                trimmed.startsWith("{") || trimmed.startsWith("[") -> {
                    val apiItems = extractMoviesFromJsonText(trimmed, extractOrigin(finalUrl), probeStub, null, finalUrl)
                    hintCount = apiItems.size.coerceAtLeast(Regex("\"slug\"|\"link_m3u8\"|\"m3u8\"").findAll(trimmed).count())
                    "JSON / CMS API"
                }
                finalUrl.contains("500phim.net", ignoreCase = true) -> {
                    hintCount = Regex("\"slug\"").findAll(trimmed).count().coerceAtLeast(10)
                    "Next.js RSC + HLS/Sniffer"
                }
                finalUrl.contains("nguonc.com", ignoreCase = true) -> {
                    hintCount = Regex("\"slug\"").findAll(trimmed).count().coerceAtLeast(10)
                    "JSON API + StreamC/Sniffer"
                }
                finalUrl.contains("kkphim", ignoreCase = true) || finalUrl.contains("phimapi.com", ignoreCase = true) -> {
                    hintCount = Regex("\"slug\"").findAll(trimmed).count().coerceAtLeast(10)
                    "KKPhim API + HLS"
                }
                YanHh3dNowScraper.isYanNowUrl(finalUrl) -> {
                    hintCount = Jsoup.parse(body, finalUrl).select(".flw-item").size
                    "Laravel Scraper + StreamRPT"
                }
                body.contains("wp-content", ignoreCase = true) -> {
                    hintCount = extractMoviesFromHtmlOrScripts(body, finalUrl, probeStub).size
                    "WP Scraper + AJAX"
                }
                trimmed.contains("__NEXT_DATA__", ignoreCase = true) || trimmed.contains("__next_f.push", ignoreCase = true) -> {
                    hintCount = extractMoviesFromHtmlOrScripts(body, finalUrl, probeStub).size
                    "Next.js RSC + HLS/Sniffer"
                }
                else -> {
                    val parsedCount = extractMoviesFromHtmlOrScripts(body, finalUrl, probeStub).size
                    hintCount = parsedCount
                    if (hintCount == 0 && !challengeBlocked) {
                        val playable = extractPlayableGroupFromHtml(finalUrl, trimmed, probeStub.name)
                        if (playable != null) {
                            hintCount = playable.episodes.size.coerceAtLeast(1)
                            isDirectOrEmbedDetected = true
                            if (playable.episodes.any { it.linkM3u8.isNotBlank() }) "M3U8 Stream" else "Iframe Embed"
                        } else if (looksLikeEmbedUrl(finalUrl) || selectedType == "Iframe Embed") {
                            hintCount = 1
                            isDirectOrEmbedDetected = true
                            "Iframe Embed"
                        } else {
                            val cmsRes = probeStandardCmsCatalog(extractOrigin(finalUrl), probeStub, null)
                            if (cmsRes != null && cmsRes.movies.isNotEmpty()) {
                                hintCount = cmsRes.movies.size
                                "JSON / CMS API"
                            } else {
                                selectedType
                            }
                        }
                    } else {
                        selectedType
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            AppDiagnostics.log("CustomWeb", "Probe error ($host): ${e.message}")
            fetchOk = false
        }

        val finalHost = extractHost(resolvedFinalUrl).ifBlank { host }
        val redirectNote = if (finalHost != host) " (chuyển sang $finalHost)" else ""
        val note = when {
            !fetchOk -> "Không thể kết nối hoặc bị chặn truy cập ($host)"
            challengeBlocked -> "$finalHost đang bật Cloudflare JS Challenge — chỉ xem được khi trình phát sniffer hỗ trợ"
            isDirectOrEmbedDetected -> "Phát hiện luồng $autoDetected$redirectNote • Sẵn sàng nạp & phát ngay"
            hintCount > 0 -> "Phát hiện ~$hintCount phim/luồng$redirectNote • Sẵn sàng nạp lên Trang chủ"
            pingMs > 0 -> "Kết nối OK (${pingMs}ms)$redirectNote • Trang có thể dùng JS/SPA động (chưa lộ sẵn thẻ phim trong HTML)"
            else -> "Kết nối OK$redirectNote"
        }

        return ProbeResult(
            ok = fetchOk && !challengeBlocked,
            hostname = finalHost,
            pingMs = pingMs,
            detectedType = if (selectedType == "Smart Scraper") autoDetected else selectedType,
            quality = selectedQuality,
            note = note,
            resolvedUrl = resolvedFinalUrl,
            detectedMoviesCount = hintCount
        )
    }

    fun parseCategoriesFromHtml(html: String, baseUrl: String): List<GenreItem> {
        val origin = extractOrigin(baseUrl)
        val merged = LinkedHashMap<String, GenreItem>()
        merged["__all__"] = GenreItem(id = "Tất cả", label = "Thể loại phim", icon = "grid")

        val doc = Jsoup.parse(html, origin)
        val anchors = doc.select(
            "nav a[href], header a[href], .menu a[href], .navbar-nav a[href], .sub-menu a[href], .dropdown-menu a[href], a[href]"
        )
        val skipPaths = setOf("", "/", "home", "index", "login", "dang-nhap", "register", "dang-ky", "lien-he", "contact", "tim-kiem", "search", "lich-chieu")
        val catKeywords = listOf(
            "phim-hot", "phim-chieu-rap", "chieu-rap", "phim-le", "phim-bo", "hoat-hinh",
            "hanh-dong", "tinh-cam", "co-trang", "vien-tuong", "kinh-di", "hai-huoc",
            "vo-thuat", "than-thoai", "tam-ly", "phieu-luu", "bi-an", "hoc-duong",
            "tu-tien", "tien-hiep", "huyen-huyen", "kiem-hiep", "phim-moi"
        )
        for (a in anchors) {
            val rawHref = a.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:", true)) continue
            if (rawHref.contains("page=", true)) continue
            val absUrl = runCatching { a.absUrl("href").ifBlank { URI(origin).resolve(rawHref).toString() } }
                .getOrDefault(rawHref)
            val path = absUrl.replace(Regex("^https?://[^/]+"), "").trim('/')
            val lowPath = path.lowercase()
            if (lowPath in skipPaths || lowPath.endsWith(".jpg") || lowPath.endsWith(".png")) continue

            val matchesStructure = lowPath.startsWith("the-loai/") ||
                lowPath.startsWith("danh-sach/") ||
                lowPath.startsWith("loai-phim/") ||
                lowPath.startsWith("quoc-gia/") ||
                lowPath.startsWith("category/") ||
                lowPath.startsWith("genre/") ||
                lowPath.startsWith("phim-") ||
                lowPath.contains("?cat=") ||
                lowPath.contains("?genre=") ||
                catKeywords.any { lowPath == it || lowPath.endsWith("/$it") }
            if (!matchesStructure) continue

            val label = a.attr("title").ifBlank { a.text() }.replace(Regex("\\s+"), " ").trim()
            if (label.length < 2 || label.length > 36) continue
            val normKey = label.lowercase()
            if (!merged.containsKey(normKey) && merged.values.none { it.sourceSlug == absUrl }) {
                merged[normKey] = GenreItem(
                    id = label,
                    label = label,
                    icon = "tag",
                    sourceSlug = absUrl
                )
            }
        }
        return merged.values.toList()
    }

    fun parseCategoriesFromApiJson(jsonText: String, baseOrigin: String, isPhimApi: Boolean): List<GenreItem> {
        val merged = LinkedHashMap<String, GenreItem>()
        merged["__all__"] = GenreItem(id = "Tất cả", label = "Thể loại phim", icon = "grid")

        val fixedList = if (isPhimApi) {
            listOf(
                GenreItem("Phim Hot", "Phim Hot", "flame", sourceSlug = "$baseOrigin/v1/api/danh-sach/phim-moi-cap-nhat"),
                GenreItem("Phim Chiếu Rạp", "Phim Chiếu Rạp", "sparkles", sourceSlug = "$baseOrigin/v1/api/danh-sach/phim-chieu-rap"),
                GenreItem("Phim Lẻ", "Phim Lẻ", "film", sourceSlug = "$baseOrigin/v1/api/danh-sach/phim-le"),
                GenreItem("Phim Bộ", "Phim Bộ", "grid", sourceSlug = "$baseOrigin/v1/api/danh-sach/phim-bo"),
                GenreItem("Phim Hoạt Hình", "Phim Hoạt Hình", "dragon", sourceSlug = "$baseOrigin/v1/api/danh-sach/hoat-hinh")
            )
        } else {
            listOf(
                GenreItem("Phim Hot", "Phim Hot", "flame", sourceSlug = "$baseOrigin/api/films/phim-dang-chieu"),
                GenreItem("Phim Lẻ", "Phim Lẻ", "film", sourceSlug = "$baseOrigin/api/films/danh-sach/phim-le"),
                GenreItem("Phim Bộ", "Phim Bộ", "grid", sourceSlug = "$baseOrigin/api/films/danh-sach/phim-bo"),
                GenreItem("Phim Hoạt Hình", "Phim Hoạt Hình", "dragon", sourceSlug = "$baseOrigin/api/films/the-loai/hoat-hinh")
            )
        }
        fixedList.forEach { merged[it.id.lowercase()] = it }

        runCatching {
            val trimmed = jsonText.trim()
            val arr: JSONArray? = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("items") ?: obj.optJSONObject("data")?.optJSONArray("items")
                }
                else -> null
            }
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name").trim()
                    val slug = o.optString("slug").trim()
                    if (name.isBlank() || slug.isBlank()) continue
                    val ep = if (isPhimApi) {
                        "$baseOrigin/v1/api/the-loai/$slug"
                    } else {
                        "$baseOrigin/api/films/the-loai/$slug"
                    }
                    val catKey = name.lowercase()
                    if (!merged.containsKey(catKey)) {
                        merged[catKey] = GenreItem(id = name, label = name, icon = "tag", sourceSlug = ep)
                    }
                }
            }
        }
        return merged.values.toList()
    }

    suspend fun fetchCategories(source: DonghuaSource, forceRefresh: Boolean = false): List<GenreItem> {
        val url = normalizeUrl(source.url)
        val origin = extractOrigin(url)
        val defaultOnly = listOf(GenreItem("Tất cả", "Thể loại phim", "grid"))
        if (source.type in listOf("M3U8 Stream", "MP4 Direct", "Iframe Embed") || isLikelyDirectOrEmbedUrl(url)) {
            return defaultOnly
        }
        return try {
            if (url.contains("500phim.net", ignoreCase = true)) {
                return Phim500SourceProvider.fetchCategoriesForApp(forceRefresh = forceRefresh)
            }
            if (url.contains("nguonc.com", ignoreCase = true)) {
                return NguonCSourceProvider.fetchCategoriesForApp(forceRefresh = forceRefresh)
            }
            if (url.contains("kkphim", ignoreCase = true) || url.contains("phimapi.com", ignoreCase = true)) {
                return KKPhimSourceProvider.fetchCategoriesForApp(forceRefresh = forceRefresh)
            }
            if (YanHh3dNowScraper.isYanNowUrl(url)) {
                return YanHh3dNowScraper.fetchCategories(
                    YanHh3dNowScraper.migrateLegacyDomainUrl(origin),
                    source.name,
                    forceRefresh = forceRefresh
                )
            }
            if (url.contains("/v1/api", ignoreCase = true)) {
                val catJson = runCatching { fetchCustomText("$origin/v1/api/the-loai", timeoutMs = 5000L).second }.getOrDefault("")
                val apiCats = parseCategoriesFromApiJson(catJson, origin, isPhimApi = true)
                if (apiCats.size > 1) return apiCats
            }
            if (url.contains("/api/films", ignoreCase = true)) {
                val apiCats = parseCategoriesFromApiJson("", origin, isPhimApi = false)
                if (apiCats.size > 1) return apiCats
            }
            val (finalUrl, body) = fetchCustomText(url, timeoutMs = 7000L)
            val finalOrigin = extractOrigin(finalUrl)
            val trimmed = body.trim()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                if (trimmed.contains("APP_DOMAIN_CDN_IMAGE", ignoreCase = true) || finalUrl.contains("/v1/api", ignoreCase = true)) {
                    val catJson = runCatching { fetchCustomText("$finalOrigin/v1/api/the-loai", timeoutMs = 5000L).second }.getOrDefault("")
                    val apiCats = parseCategoriesFromApiJson(catJson, finalOrigin, isPhimApi = true)
                    if (apiCats.size > 1) return apiCats
                }
                return defaultOnly
            }
            if (finalUrl.contains("yanhh3d", ignoreCase = true) || body.contains("/wp-json/wp/v2/")) {
                val tax = YanHh3dScraper.fetchTaxonomies(finalOrigin, forceRefresh = forceRefresh)
                if (tax.genres.isNotEmpty()) return tax.genres
            }
            val parsed = parseCategoriesFromHtml(body, finalOrigin)
            if (parsed.size > 1) parsed else defaultOnly
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            defaultOnly
        }
    }

    suspend fun fetchFromCustomSource(source: DonghuaSource): List<DonghuaMovie> {
        return fetchMoviesByUrl(normalizeUrl(source.url), source, page = 1, forcedGenre = null).movies
    }

    suspend fun fetchMoviesByCategory(
        source: DonghuaSource,
        genre: GenreItem,
        page: Int = 1
    ): CatalogPageResult {
        val origin = extractOrigin(source.url)
        val rawSpec = genre.sourceSlug?.trim().orEmpty()
        if (origin.contains("500phim.net", ignoreCase = true)) {
            if (rawSpec.isBlank() || genre.id == "Tất cả") {
                return Phim500SourceProvider.fetchHomeCatalogForApp(page)
            }
            return Phim500SourceProvider.fetchGenreCatalogForApp(genre, page)
        }
        if (origin.contains("nguonc.com", ignoreCase = true)) {
            if (rawSpec.isBlank() || genre.id == "Tất cả") {
                return NguonCSourceProvider.fetchHomeCatalogForApp(page)
            }
            return NguonCSourceProvider.fetchGenreCatalogForApp(genre, page)
        }
        if (origin.contains("kkphim", ignoreCase = true) || origin.contains("phimapi.com", ignoreCase = true)) {
            if (rawSpec.isBlank() || genre.id == "Tất cả") {
                return KKPhimSourceProvider.fetchHomeCatalogForApp(page)
            }
            return KKPhimSourceProvider.fetchGenreCatalogForApp(genre, page)
        }
        if (rawSpec.isBlank() || genre.id == "Tất cả") {
            return fetchMoviesByUrl(normalizeUrl(source.url), source, page = page, forcedGenre = null)
        }
        if (YanHh3dNowScraper.isYanNowUrl(origin) && !rawSpec.startsWith("http", true)) {
            val res = YanHh3dNowScraper.fetchMoviesByPath(
                path = rawSpec,
                page = page,
                baseUrl = YanHh3dNowScraper.migrateLegacyDomainUrl(origin),
                sourceName = source.name,
                forcedGenre = genre.id
            )
            return CatalogPageResult(res.movies, page, res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1))
        }
        if (genre.wpCategoryId != null || genre.wpStatusId != null) {
            val res = YanHh3dScraper.fetchMovies(
                baseUrl = origin,
                sourceName = source.name,
                page = page,
                perPage = 24,
                categoryId = genre.wpCategoryId,
                statusId = genre.wpStatusId
            )
            return CatalogPageResult(res.movies, page, res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1))
        }
        val targetUrl = when {
            rawSpec.startsWith("http", true) -> rawSpec
            source.url.contains("/v1/api", true) && !rawSpec.startsWith("/v1/api", true) ->
                "$origin/v1/api/${rawSpec.trimStart('/')}"
            source.url.contains("/api/films", true) && !rawSpec.startsWith("/api/", true) ->
                "$origin/api/films/${rawSpec.trimStart('/')}"
            else -> "$origin/${rawSpec.trimStart('/')}"
        }
        return fetchMoviesByUrl(targetUrl, source, page = page, forcedGenre = genre.id)
    }

    private fun buildDirectOrEmbedMovie(
        source: DonghuaSource,
        finalUrl: String,
        serverGroup: ServerGroup,
        isEmbed: Boolean
    ): DonghuaMovie {
        val hostLabel = source.hostname?.ifBlank { extractHost(finalUrl) } ?: extractHost(finalUrl)
        return DonghuaMovie(
            id = "custom_${source.id}_direct",
            slug = source.id.lowercase(),
            title = source.name,
            originalTitle = if (isEmbed) "Trang nhúng Embed từ $hostLabel" else "Luồng trực tiếp từ $hostLabel",
            studio = source.name,
            latestEp = serverGroup.episodes.size.coerceAtLeast(1),
            totalEp = serverGroup.episodes.size.coerceAtLeast(1),
            rating = 9.6,
            views = if (isEmbed) "Embed" else "Direct",
            viewsNum = 1.0,
            quality = source.quality,
            audioModes = listOf("Thuyết Minh", "Vietsub"),
            sources = listOf(source.id, source.name).distinct(),
            genres = listOf("Phim Hot"),
            scheduleDay = "Hàng ngày",
            scheduleTime = "10:00",
            poster = "",
            streamIndex = 0,
            serverGroups = listOf(serverGroup),
            customWebUrl = finalUrl
        )
    }

    private suspend fun fetchMoviesByUrl(
        baseTargetUrl: String,
        source: DonghuaSource,
        page: Int,
        forcedGenre: String?
    ): CatalogPageResult {
        val normalizedTarget = normalizeUrl(baseTargetUrl)
        val origin = extractOrigin(normalizedTarget)
        if (isM3u8Url(normalizedTarget) || isDirectBinaryVideoUrl(normalizedTarget)) {
            if (page > 1) return CatalogPageResult(emptyList(), page, 1)
            val srv = ServerGroup(
                serverName = "${source.name} • Direct Stream",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = normalizedTarget, wpBaseUrl = origin))
            )
            return CatalogPageResult(listOf(buildDirectOrEmbedMovie(source, normalizedTarget, srv, isEmbed = false)), 1, 1)
        }

        val pagedUrl = if (page <= 1) {
            normalizedTarget
        } else {
            val sep = if (normalizedTarget.contains("?")) "&" else "?"
            "${normalizedTarget}${sep}page=$page"
        }
        return try {
            val resp = fetchCustomResponse(pagedUrl, timeoutMs = 8000L)
            val finalUrl = resp.finalUrl
            val body = resp.body
            val contentType = resp.contentType
            val trimmed = body.trim()
            val finalOrigin = extractOrigin(finalUrl)

            if (isM3u8Payload(finalUrl, contentType, trimmed) || isDirectVideoPayload(finalUrl, contentType)) {
                if (page > 1) return CatalogPageResult(emptyList(), page, 1)
                val srv = ServerGroup(
                    serverName = "${source.name} • Direct Stream",
                    episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = finalUrl, wpBaseUrl = finalOrigin))
                )
                return CatalogPageResult(listOf(buildDirectOrEmbedMovie(source, finalUrl, srv, isEmbed = false)), 1, 1)
            }

            if (YanHh3dNowScraper.isYanNowUrl(finalUrl) && forcedGenre == null) {
                val res = YanHh3dNowScraper.fetchMoviesByPath(
                    path = "moi-cap-nhat",
                    page = page,
                    baseUrl = YanHh3dNowScraper.migrateLegacyDomainUrl(finalOrigin),
                    sourceName = source.name
                )
                return CatalogPageResult(res.movies, page, res.totalPages.coerceAtLeast(if (res.movies.isNotEmpty()) page else 1))
            }
            if ((finalUrl.contains("yanhh3d", ignoreCase = true) || body.contains("/wp-json/wp/v2/")) && !trimmed.startsWith("{")) {
                val wpRes = YanHh3dScraper.fetchMovies(
                    baseUrl = finalOrigin,
                    sourceName = source.name,
                    page = page,
                    perPage = 24
                )
                if (wpRes.movies.isNotEmpty()) {
                    return CatalogPageResult(wpRes.movies, page, wpRes.totalPages.coerceAtLeast(page))
                }
            }

            val parsedList = extractMoviesFromHtmlOrScripts(body, finalUrl, source, forcedGenre)
            if (parsedList.isNotEmpty()) {
                val hasNextPage = if (trimmed.startsWith("{")) {
                    trimmed.contains("\"totalPages\"", true) || trimmed.contains("\"totalItems\"", true)
                } else {
                    Regex("""[?&]page=${page + 1}\b|/page/${page + 1}\b""").containsMatchIn(body)
                }
                return CatalogPageResult(parsedList, page, if (hasNextPage) page + 1 else page)
            }

            // Nếu là link Embed / Player hoặc HTML có thẻ <video>/<iframe>: nạp thẳng thành phim phát ngay
            if (page == 1 && forcedGenre == null) {
                val directSrv = extractPlayableGroupFromHtml(finalUrl, trimmed, source.name)
                if (directSrv != null && directSrv.episodes.any { it.linkM3u8.isNotBlank() || it.linkEmbed.isNotBlank() }) {
                    val isEmb = directSrv.episodes.all { it.linkM3u8.isBlank() }
                    return CatalogPageResult(listOf(buildDirectOrEmbedMovie(source, finalUrl, directSrv, isEmbed = isEmb)), 1, 1)
                }
                if (source.type == "Iframe Embed" || looksLikeEmbedUrl(finalUrl)) {
                    val embedSrv = ServerGroup(
                        serverName = "${source.name} • Embed/Sniffer",
                        episodes = listOf(
                            EpisodeItem(
                                name = "Tập 1",
                                slug = "tap-1",
                                linkEmbed = finalUrl,
                                wpBaseUrl = finalOrigin,
                                wpPageUrl = finalUrl
                            )
                        )
                    )
                    return CatalogPageResult(listOf(buildDirectOrEmbedMovie(source, finalUrl, embedSrv, isEmbed = true)), 1, 1)
                }
            }

            // Tự dò các endpoint CMS phổ biến khi trang chủ chỉ trả vỏ HTML/SPA (chỉ chạy ở trang 1 & khi chưa lọc thể loại)
            if (page == 1 && forcedGenre == null && !looksLikeCloudflareChallenge(trimmed)) {
                val probed = probeStandardCmsCatalog(finalOrigin, source, forcedGenre)
                if (probed != null && probed.movies.isNotEmpty()) {
                    return probed
                }
            }

            CatalogPageResult(emptyList(), page, 1)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            AppDiagnostics.log("CustomWeb", "Lỗi tải ${source.name} ($pagedUrl): ${e.message}")
            CatalogPageResult(emptyList(), page, 1)
        }
    }

    suspend fun searchCustomSource(source: DonghuaSource, query: String): List<DonghuaMovie> {
        val url = normalizeUrl(source.url)
        val origin = extractOrigin(url)
        return try {
            when {
                url.contains("500phim.net", ignoreCase = true) -> Phim500SourceProvider.searchAsDonghuaMovies(query)
                url.contains("nguonc.com", ignoreCase = true) -> NguonCSourceProvider.searchAsDonghuaMovies(query)
                url.contains("kkphim", ignoreCase = true) || url.contains("phimapi.com", ignoreCase = true) ->
                    KKPhimSourceProvider.searchAsDonghuaMovies(query)
                YanHh3dNowScraper.isYanNowUrl(url) -> YanHh3dNowScraper.searchMovies(
                    query,
                    YanHh3dNowScraper.migrateLegacyDomainUrl(origin),
                    source.name
                )
                url.contains("yanhh3d", ignoreCase = true) -> YanHh3dScraper.fetchMovies(
                    baseUrl = origin,
                    sourceName = source.name,
                    perPage = 20,
                    search = query
                ).movies
                url.contains("/v1/api", ignoreCase = true) -> {
                    val encoded = URLEncoder.encode(query.trim(), "UTF-8")
                    val (finalUrl, json) = fetchCustomText("$origin/v1/api/tim-kiem?keyword=$encoded&limit=20", timeoutMs = 6500L)
                    extractMoviesFromJsonText(json, extractOrigin(finalUrl), source, null, finalUrl)
                }
                url.contains("/api/films", ignoreCase = true) -> {
                    val encoded = URLEncoder.encode(query.trim(), "UTF-8")
                    val (finalUrl, json) = fetchCustomText("$origin/api/films/search?keyword=$encoded", timeoutMs = 6500L)
                    extractMoviesFromJsonText(json, extractOrigin(finalUrl), source, null, finalUrl)
                }
                else -> fetchFromCustomSource(source).filter {
                    VietnameseSearch.scoreMovieMatch(it, query) > 0
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun parseJsonDetailServersFromObj(
        obj: JSONObject,
        baseOrigin: String,
        sourceName: String
    ): List<ServerGroup> {
        val groups = mutableListOf<ServerGroup>()
        val dataObj = obj.optJSONObject("data")
        val itemObj = dataObj?.optJSONObject("item")
        val movieObj = obj.optJSONObject("movie") ?: dataObj?.optJSONObject("movie")
        val rawEpisodes = obj.optJSONArray("episodes")
            ?: itemObj?.optJSONArray("episodes")
            ?: movieObj?.optJSONArray("episodes")
            ?: dataObj?.optJSONArray("episodes")

        if (rawEpisodes != null && rawEpisodes.length() > 0) {
            for (i in 0 until rawEpisodes.length()) {
                val srv = rawEpisodes.optJSONObject(i) ?: continue
                val epArr = srv.optJSONArray("server_data")
                    ?: srv.optJSONArray("items")
                    ?: srv.optJSONArray("episodes")
                val serverLabel = srv.optString("server_name").ifBlank { "Server ${i + 1}" }
                if (epArr != null && epArr.length() > 0) {
                    val eps = ArrayList<EpisodeItem>(epArr.length())
                    for (j in 0 until epArr.length()) {
                        val ep = epArr.optJSONObject(j) ?: continue
                        val rawName = ep.optString("name").ifBlank { ep.optString("title") }.ifBlank { "${j + 1}" }.trim()
                        val epName = if (rawName.startsWith("Tập", true) || rawName.equals("Full", true)) rawName else "Tập $rawName"
                        val rawUrlField = ep.optString("url").trim()
                        val m3u8 = ep.optString("link_m3u8")
                            .ifBlank { ep.optString("m3u8") }
                            .ifBlank { ep.optString("stream_url") }
                            .ifBlank { if (isM3u8Url(rawUrlField) || isDirectBinaryVideoUrl(rawUrlField)) rawUrlField else "" }
                            .trim()
                        val embed = ep.optString("link_embed")
                            .ifBlank { ep.optString("embed") }
                            .ifBlank { ep.optString("embed_url") }
                            .ifBlank { if (m3u8.isBlank() && rawUrlField.isNotBlank()) rawUrlField else "" }
                            .trim()
                        if (m3u8.isBlank() && embed.isBlank()) continue
                        eps.add(
                            EpisodeItem(
                                name = epName,
                                slug = ep.optString("slug").ifBlank { "tap-${j + 1}" },
                                linkM3u8 = m3u8,
                                linkEmbed = embed,
                                wpBaseUrl = baseOrigin,
                                wpPageUrl = embed.ifBlank { m3u8 }
                            )
                        )
                    }
                    if (eps.isNotEmpty()) {
                        groups.add(ServerGroup(serverName = "$sourceName • $serverLabel", episodes = eps))
                    }
                } else {
                    val m3u8 = srv.optString("link_m3u8").ifBlank { srv.optString("m3u8") }.ifBlank { srv.optString("stream_url") }.trim()
                    val embed = srv.optString("link_embed").ifBlank { srv.optString("embed") }.trim()
                    if (m3u8.isNotBlank() || embed.isNotBlank()) {
                        val rawName = srv.optString("name").ifBlank { "${i + 1}" }.trim()
                        val epName = if (rawName.startsWith("Tập", true) || rawName.equals("Full", true)) rawName else "Tập $rawName"
                        groups.add(
                            ServerGroup(
                                serverName = "$sourceName • JSON",
                                episodes = listOf(EpisodeItem(name = epName, slug = srv.optString("slug").ifBlank { "tap-${i + 1}" }, linkM3u8 = m3u8, linkEmbed = embed, wpBaseUrl = baseOrigin))
                            )
                        )
                    }
                }
            }
        }
        if (groups.isNotEmpty()) return groups

        val candidateObjs = listOfNotNull(obj, dataObj, itemObj, movieObj)
        for (c in candidateObjs) {
            val rawUrlField = c.optString("url").trim()
            val m3u8 = c.optString("link_m3u8")
                .ifBlank { c.optString("m3u8") }
                .ifBlank { c.optString("streamUrl") }
                .ifBlank { c.optString("stream_url") }
                .ifBlank { c.optString("videoUrl") }
                .ifBlank { c.optString("video_url") }
                .ifBlank { if (isM3u8Url(rawUrlField) || isDirectBinaryVideoUrl(rawUrlField)) rawUrlField else "" }
                .trim()
            val embed = c.optString("link_embed")
                .ifBlank { c.optString("embed") }
                .ifBlank { c.optString("embedUrl") }
                .ifBlank { c.optString("embed_url") }
                .ifBlank { if (m3u8.isBlank() && rawUrlField.isNotBlank()) rawUrlField else "" }
                .trim()
            if (m3u8.isNotBlank() || embed.isNotBlank()) {
                return listOf(
                    ServerGroup(
                        serverName = if (m3u8.isNotBlank()) "$sourceName • HLS/MP4" else "$sourceName • Embed",
                        episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = m3u8, linkEmbed = embed, wpBaseUrl = baseOrigin))
                    )
                )
            }
        }
        return emptyList()
    }

    internal fun parseJsonDetailServers(jsonText: String, baseOrigin: String, sourceName: String): List<ServerGroup> {
        val trimmed = jsonText.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return emptyList()
        return runCatching {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                val wrapper = JSONObject().put("episodes", arr)
                parseJsonDetailServersFromObj(wrapper, baseOrigin, sourceName)
            } else {
                parseJsonDetailServersFromObj(JSONObject(trimmed), baseOrigin, sourceName)
            }
        }.getOrDefault(emptyList())
    }

    internal fun extractPlayableGroupFromHtml(pageUrl: String, html: String, sourceName: String): ServerGroup? {
        val trimmed = html.trim()
        val baseOrigin = extractOrigin(pageUrl)
        if (isM3u8Payload(pageUrl, body = trimmed) || isDirectBinaryVideoUrl(pageUrl)) {
            return ServerGroup(
                serverName = "$sourceName • Direct Stream",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = pageUrl, wpBaseUrl = baseOrigin))
            )
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val jsonGroups = parseJsonDetailServers(trimmed, baseOrigin, sourceName)
            if (jsonGroups.isNotEmpty()) return jsonGroups.first()
        }
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        val extracted = HtmlStreamExtractor.extractStreamFromEmbedHtml(unescaped, pageUrl, CUSTOM_MOBILE_UA)
        if (extracted != null && extracted.streamUrl.isNotBlank()) {
            return ServerGroup(
                serverName = "$sourceName • HLS/MP4",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = extracted.streamUrl, wpBaseUrl = baseOrigin))
            )
        }
        val videoSrc = Regex("""<(?:video|source)[^>]+(?:src|data-src)=["']([^"']+\.(?:m3u8|mp4|mkv|webm)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.getOrNull(1).orEmpty()
        if (videoSrc.isNotBlank()) {
            val abs = if (videoSrc.startsWith("http", true)) videoSrc else runCatching { URI(pageUrl).resolve(videoSrc).toString() }.getOrDefault(videoSrc)
            return ServerGroup(
                serverName = "$sourceName • Video",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = abs, wpBaseUrl = baseOrigin))
            )
        }
        val iframe = Regex("""<iframe[^>]+(?:src|data-src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.groupValues[1].trim() }
            .firstOrNull { src ->
                src.isNotBlank() &&
                    !src.startsWith("about:", true) &&
                    !src.contains("googletagmanager", true) &&
                    !src.contains("facebook.com/tr", true) &&
                    !src.contains("doubleclick", true)
            }
            .orEmpty()
        if (iframe.isNotBlank()) {
            val absIframe = if (iframe.startsWith("http", true)) iframe else runCatching { URI(pageUrl).resolve(iframe).toString() }.getOrDefault(iframe)
            return ServerGroup(
                serverName = "$sourceName • Embed",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkEmbed = absIframe, wpBaseUrl = baseOrigin, wpPageUrl = pageUrl))
            )
        }
        return null
    }

    /**
     * Trích xuất trực tiếp stream/danh sách tập từ URL phim thuộc nguồn Web / JSON API / M3U8 / Embed tùy chỉnh.
     */
    suspend fun fetchCustomDetailServers(movie: DonghuaMovie): List<ServerGroup> {
        val cwUrl = movie.customWebUrl?.trim().orEmpty()
        if (cwUrl.isBlank()) return emptyList()
        val sourceName = movie.studio.ifBlank { "Web" }
        val url = normalizeUrl(cwUrl)
        val initialOrigin = extractOrigin(url)

        if (isM3u8Url(url) || isDirectBinaryVideoUrl(url)) {
            return listOf(
                ServerGroup(
                    serverName = "$sourceName • Direct",
                    episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = url, wpBaseUrl = initialOrigin))
                )
            )
        }

        return try {
            var resp = fetchCustomResponse(url, timeoutMs = 7000L)
            if ((resp.body.isBlank() || resp.body.trim().startsWith("{")) && url.contains("/v1/api/phim/", true)) {
                val parsedPrimary = parseJsonDetailServers(resp.body, extractOrigin(resp.finalUrl), sourceName)
                if (parsedPrimary.isNotEmpty()) return parsedPrimary
                val altUrl = url.replace("/v1/api/phim/", "/phim/", ignoreCase = true)
                runCatching { resp = fetchCustomResponse(altUrl, timeoutMs = 6000L) }
            }

            val finalUrl = resp.finalUrl
            val body = resp.body
            val origin = extractOrigin(finalUrl)
            if (isM3u8Payload(finalUrl, resp.contentType, body) || isDirectVideoPayload(finalUrl, resp.contentType)) {
                return listOf(
                    ServerGroup(
                        serverName = "$sourceName • Direct",
                        episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = finalUrl, wpBaseUrl = origin))
                    )
                )
            }

            val trimmed = body.trim()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                val jsonGroups = parseJsonDetailServers(trimmed, origin, sourceName)
                if (jsonGroups.isNotEmpty()) return jsonGroups
            }

            val doc = Jsoup.parse(body, finalUrl)

            // 1. Dò danh sách tập trên trang chi tiết web (tap-X, ep-item, episode links)
            val epAnchors = doc.select(
                "a.ep-item[href], a[href*='/tap-'], a[href*='/xem-phim/'], a[href*='/watch/'], .list-episode a[href], #episodes-content a[href]"
            )
            if (epAnchors.isNotEmpty()) {
                val seen = HashSet<String>()
                val eps = mutableListOf<EpisodeItem>()
                for ((idx, a) in epAnchors.withIndex()) {
                    val href = a.absUrl("href").ifBlank {
                        val rel = a.attr("href")
                        if (rel.startsWith("http", true)) rel else runCatching { URI(origin).resolve(rel).toString() }.getOrDefault(rel)
                    }
                    if (href.isBlank() || href.startsWith("javascript", true) || !seen.add(href)) continue
                    val rawTxt = a.attr("title").ifBlank { a.text() }.trim()
                    val epLabel = if (rawTxt.startsWith("Tập", true) || rawTxt.equals("Full", true)) rawTxt
                    else if (rawTxt.all { it.isDigit() } && rawTxt.isNotEmpty()) "Tập $rawTxt"
                    else rawTxt.ifBlank { "Tập ${idx + 1}" }
                    eps.add(
                        EpisodeItem(
                            name = epLabel,
                            slug = href.trimEnd('/').substringAfterLast('/').ifBlank { "tap-${idx + 1}" },
                            linkEmbed = href,
                            wpBaseUrl = origin,
                            wpPageUrl = href
                        )
                    )
                }
                if (eps.isNotEmpty()) {
                    return listOf(ServerGroup(serverName = "$sourceName • Web", episodes = eps))
                }
            }

            // 2. Fallback: bóc tách trực tiếp luồng/iframe trên trang hiện tại
            val direct = extractPlayableGroupFromHtml(finalUrl, body, sourceName)
            if (direct != null) return listOf(direct)

            // 3. Nếu không tìm thấy iframe/m3u8 tĩnh, vẫn trả link trang web để HeadlessWebViewSniffer dò lúc Play
            listOf(
                ServerGroup(
                    serverName = "$sourceName • Embed/Sniffer",
                    episodes = listOf(
                        EpisodeItem(
                            name = "Tập 1",
                            slug = "tap-1",
                            linkEmbed = finalUrl,
                            wpBaseUrl = origin,
                            wpPageUrl = finalUrl
                        )
                    )
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun extractDirectStreamsFromWebUrl(webUrl: String, sourceName: String): ServerGroup? {
        val url = normalizeUrl(webUrl)
        val origin = extractOrigin(url)
        if (isM3u8Url(url) || isDirectBinaryVideoUrl(url)) {
            return ServerGroup(
                serverName = "$sourceName • Direct Stream",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = url, wpBaseUrl = origin))
            )
        }
        return try {
            val resp = fetchCustomResponse(url, timeoutMs = 7000L)
            val finalUrl = resp.finalUrl
            if (isM3u8Payload(finalUrl, resp.contentType, resp.body) || isDirectVideoPayload(finalUrl, resp.contentType)) {
                return ServerGroup(
                    serverName = "$sourceName • Direct Stream",
                    episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = finalUrl, wpBaseUrl = extractOrigin(finalUrl)))
                )
            }
            extractPlayableGroupFromHtml(finalUrl, resp.body, sourceName) ?: if (looksLikeEmbedUrl(finalUrl)) {
                ServerGroup(
                    serverName = "$sourceName • Embed/Sniffer",
                    episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkEmbed = finalUrl, wpBaseUrl = extractOrigin(finalUrl), wpPageUrl = finalUrl))
                )
            } else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    suspend fun resolvePlayableStreamResult(
        targetUrl: String,
        refererBase: String? = null,
        context: Context? = null
    ): StreamResult {
        val url = normalizeUrl(targetUrl)
        if (url.isBlank()) return StreamResult()
        val origin = extractOrigin(refererBase ?: url)
        val headers = mapOf(
            "Referer" to (refererBase ?: "$origin/"),
            "Origin" to origin,
            "User-Agent" to CUSTOM_MOBILE_UA
        )
        if (isM3u8Url(url) || isDirectBinaryVideoUrl(url)) {
            return StreamResult(linkM3u8 = url, headers = headers)
        }

        // Bước 1: Quét phản hồi HTTP (M3U8 ẩn đuôi / JSON detail / HTML / Nested Iframe)
        runCatching {
            val resp = fetchCustomResponse(url, timeoutMs = 7000L, referer = refererBase ?: "$origin/")
            val finalUrl = resp.finalUrl
            val html = resp.body
            if (isM3u8Payload(finalUrl, resp.contentType, html) || isDirectVideoPayload(finalUrl, resp.contentType)) {
                return StreamResult(linkM3u8 = finalUrl, headers = headers)
            }
            val trimmed = html.trim()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                val jsonGroups = parseJsonDetailServers(trimmed, extractOrigin(finalUrl), "JSON")
                val firstEp = jsonGroups.firstOrNull()?.episodes?.firstOrNull()
                if (firstEp != null) {
                    if (firstEp.linkM3u8.isNotBlank()) {
                        return StreamResult(linkEmbed = finalUrl, linkM3u8 = firstEp.linkM3u8, headers = headers)
                    }
                    if (firstEp.linkEmbed.isNotBlank() && firstEp.linkEmbed != url && firstEp.linkEmbed != finalUrl) {
                        val resolvedNested = resolvePlayableStreamResult(firstEp.linkEmbed, finalUrl, context)
                        if (resolvedNested.linkM3u8.isNotBlank()) return resolvedNested
                    }
                }
            }
            if (html.contains("list_sv", true) && html.contains("btn3dsv", true)) {
                val nowBtns = YanHh3dNowScraper.parseWatchButtons(html)
                for (btn in nowBtns) {
                    val res = YanHh3dNowScraper.resolveDataSrc(btn.dataSrc, finalUrl, context = context)
                    if (res.linkM3u8.isNotBlank()) return res
                }
            }
            val direct = HtmlStreamExtractor.extractStreamFromEmbedHtml(html, finalUrl, CUSTOM_MOBILE_UA)
            if (direct != null && direct.streamUrl.isNotBlank()) {
                return StreamResult(
                    linkEmbed = finalUrl,
                    linkM3u8 = direct.streamUrl,
                    headers = direct.headers,
                    subtitleUrl = direct.subtitleUrl,
                    storyboardUrl = direct.storyboardUrl
                )
            }
            val nestedIframe = Regex("""<iframe[^>]+(?:src|data-src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(html)
                .map { it.groupValues[1].trim() }
                .firstOrNull { src ->
                    src.isNotBlank() && !src.startsWith("about:", true) && !src.contains("googletagmanager", true)
                }
                .orEmpty()
            if (nestedIframe.isNotBlank()) {
                val absIframe = if (nestedIframe.startsWith("http", true)) nestedIframe
                else runCatching { URI(finalUrl).resolve(nestedIframe).toString() }.getOrDefault(nestedIframe)
                if (isM3u8Url(absIframe) || isDirectBinaryVideoUrl(absIframe)) {
                    return StreamResult(linkEmbed = finalUrl, linkM3u8 = absIframe, headers = headers)
                }
                val (_, iframeHtml) = runCatching { fetchCustomText(absIframe, timeoutMs = 6000L, referer = finalUrl) }
                    .getOrDefault(absIframe to "")
                val subExtracted = HtmlStreamExtractor.extractStreamFromEmbedHtml(iframeHtml, absIframe, CUSTOM_MOBILE_UA)
                if (subExtracted != null && subExtracted.streamUrl.isNotBlank()) {
                    return StreamResult(
                        linkEmbed = absIframe,
                        linkM3u8 = subExtracted.streamUrl,
                        headers = subExtracted.headers,
                        subtitleUrl = subExtracted.subtitleUrl,
                        storyboardUrl = subExtracted.storyboardUrl
                    )
                }
                if (context != null) {
                    val sniffed = HeadlessWebViewSniffer.sniffVideoStream(
                        context = context,
                        embedUrl = absIframe,
                        refererUrl = finalUrl,
                        adBlock = true,
                        timeoutMs = 7500L
                    )
                    if (sniffed != null && sniffed.streamUrl.isNotBlank()) {
                        return StreamResult(
                            linkEmbed = absIframe,
                            linkM3u8 = sniffed.streamUrl,
                            headers = sniffed.headers,
                            subtitleUrl = sniffed.subtitleUrl,
                            storyboardUrl = sniffed.storyboardUrl
                        )
                    }
                }
            }
        }

        // Bước 2: Fallback HeadlessWebViewSniffer trực tiếp trên URL trang xem/nhúng
        if (context != null) {
            val sniffed = runCatching {
                HeadlessWebViewSniffer.sniffVideoStream(
                    context = context,
                    embedUrl = url,
                    refererUrl = refererBase ?: "$origin/",
                    adBlock = true,
                    timeoutMs = 8000L
                )
            }.getOrNull()
            if (sniffed != null && sniffed.streamUrl.isNotBlank()) {
                return StreamResult(
                    linkEmbed = url,
                    linkM3u8 = sniffed.streamUrl,
                    headers = sniffed.headers,
                    subtitleUrl = sniffed.subtitleUrl,
                    storyboardUrl = sniffed.storyboardUrl
                )
            }
        }

        return StreamResult(linkEmbed = url, headers = headers)
    }

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    fun extractHost(url: String): String {
        return try {
            URI(normalizeUrl(url)).host.orEmpty().removePrefix("www.")
        } catch (_: Exception) {
            ""
        }
    }

    fun extractOrigin(url: String): String {
        return try {
            val u = URI(normalizeUrl(url))
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else url
        } catch (_: Exception) {
            url
        }
    }
}
