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

    internal suspend fun fetchCustomText(
        url: String,
        timeoutMs: Long = 8000L,
        referer: String? = null
    ): Pair<String, String> {
        val resp = HttpClientProvider.getTextWithHeaders(
            url = url,
            headers = customHttpHeaders(url, referer),
            timeoutMs = timeoutMs
        )
        return (resp.finalUrl.ifBlank { url }) to resp.body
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

        // 1. JSON API thuần (KKPhim / Ophim / NguonC / WP-JSON / custom array)
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val apiMovies = extractMoviesFromJsonText(trimmed, origin, source, forcedGenre)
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

    private fun extractMoviesFromJsonText(
        jsonText: String,
        baseOrigin: String,
        source: DonghuaSource,
        forcedGenre: String?
    ): List<DonghuaMovie> {
        return try {
            val trimmed = jsonText.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                return extractMoviesFromJsonArray(arr, baseOrigin, source, forcedGenre, baseOrigin)
            }
            val obj = JSONObject(trimmed)
            val dataObj = obj.optJSONObject("data")
            val cdnDomain = dataObj?.optString("APP_DOMAIN_CDN_IMAGE")?.trimEnd('/').orEmpty()
            val items = obj.optJSONArray("items")
                ?: dataObj?.optJSONArray("items")
                ?: dataObj?.optJSONArray("movies")
                ?: obj.optJSONArray("movies")
                ?: obj.optJSONArray("results")
                ?: obj.optJSONArray("data")
            if (items != null && items.length() > 0) {
                val sample = items.optJSONObject(0)
                if (dataObj != null && sample?.has("thumb_url") == true) {
                    return NguonCApiClient.mapPhimApiItems(items, source.name, forcedGenre = forcedGenre)
                        .map { m -> m.copy(sources = (listOf(source.id, source.name) + m.sources).distinct()) }
                }
                if (sample?.has("thumb_url") == true && sample.has("casts")) {
                    return NguonCApiClient.mapNguonCItems(items, source.name, forcedGenre = forcedGenre)
                        .map { m -> m.copy(sources = (listOf(source.id, source.name) + m.sources).distinct()) }
                }
                return extractMoviesFromJsonArray(items, baseOrigin, source, forcedGenre, cdnDomain.ifBlank { baseOrigin })
            }
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractMoviesFromJsonArray(
        arr: JSONArray,
        baseOrigin: String,
        source: DonghuaSource,
        forcedGenre: String?,
        cdnBase: String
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
            val rawUrl = o.optString("url")
                .ifBlank { o.optString("link") }
                .ifBlank { if (slug.isNotBlank()) "$baseOrigin/phim/$slug" else "" }
            if (title.isBlank() || (slug.isBlank() && rawUrl.isBlank())) continue
            val key = (slug.ifBlank { rawUrl }).lowercase()
            if (!seen.add(key)) continue

            val wpFeatured = o.optJSONObject("_embedded")
                ?.optJSONArray("wp:featuredmedia")
                ?.optJSONObject(0)
                ?.optString("source_url")
                .orEmpty()
            val rawPoster = wpFeatured
                .ifBlank { o.optString("poster_url") }
                .ifBlank { o.optString("thumb_url") }
                .ifBlank { o.optString("poster") }
                .ifBlank { o.optString("thumb") }
                .ifBlank { o.optString("image") }
                .ifBlank { o.optString("thumbnail") }
                .trim()
            val poster = when {
                rawPoster.startsWith("http", true) -> rawPoster
                rawPoster.startsWith("//") -> "https:$rawPoster"
                rawPoster.isNotBlank() && cdnBase.startsWith("http", true) -> "${cdnBase.trimEnd('/')}/${rawPoster.trimStart('/')}"
                else -> ""
            }
            val epRaw = o.optString("episode_current").ifBlank { o.optString("latestEp") }
            val epNum = Regex("""(\d+)""").find(epRaw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val quality = o.optString("quality").ifBlank { source.quality }
            val orig = o.optString("origin_name").ifBlank { o.optString("originalTitle") }.ifBlank { "Nguồn: ${source.name}" }
            val genres = if (!forcedGenre.isNullOrBlank() && forcedGenre != "Tất cả") listOf(forcedGenre) else listOf("Phim Hot")

            out.add(
                DonghuaMovie(
                    id = "custom_${source.id}_${key.hashCode().toUInt()}",
                    slug = slug.ifBlank { null },
                    title = title,
                    originalTitle = orig,
                    studio = source.name,
                    latestEp = epNum,
                    totalEp = epNum,
                    rating = 9.5,
                    views = "Web",
                    viewsNum = 1.5,
                    quality = quality,
                    audioModes = listOf("Thuyết Minh", "Vietsub"),
                    sources = listOf(source.id, source.name).distinct(),
                    genres = genres,
                    scheduleDay = "Chủ Nhật",
                    scheduleTime = "10:00",
                    poster = poster,
                    thumb = poster.takeIf { it.isNotBlank() },
                    customWebUrl = rawUrl,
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
        try {
            val (finalUrl, body) = fetchCustomText(normalized, timeoutMs = 6500L)
            resolvedFinalUrl = finalUrl
            val trimmed = body.trim()
            fetchOk = trimmed.isNotEmpty()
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
                finalUrl.contains(".m3u8", ignoreCase = true) || trimmed.startsWith("#EXTM3U") -> {
                    hintCount = 1
                    "M3U8 Stream"
                }
                finalUrl.contains(".mp4", ignoreCase = true) -> {
                    hintCount = 1
                    "MP4 Direct"
                }
                trimmed.startsWith("{") || trimmed.startsWith("[") -> {
                    val apiItems = extractMoviesFromJsonText(trimmed, extractOrigin(finalUrl), probeStub, null)
                    hintCount = apiItems.size.coerceAtLeast(Regex("\"slug\"").findAll(trimmed).count())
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
                        val cmsRes = probeStandardCmsCatalog(extractOrigin(finalUrl), probeStub, null)
                        if (cmsRes != null && cmsRes.movies.isNotEmpty()) {
                            hintCount = cmsRes.movies.size
                            "JSON / CMS API"
                        } else {
                            selectedType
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
            val (finalUrl, body) = fetchCustomText(url, timeoutMs = 7000L)
            val finalOrigin = extractOrigin(finalUrl)
            if (finalUrl.contains("yanhh3d", ignoreCase = true) || body.contains("/wp-json/wp/v2/")) {
                val tax = YanHh3dScraper.fetchTaxonomies(finalOrigin, forceRefresh = forceRefresh)
                if (tax.genres.isNotEmpty()) return tax.genres
            }
            val parsed = parseCategoriesFromHtml(body, finalOrigin)
            if (parsed.size > 1) parsed else listOf(GenreItem("Tất cả", "Thể loại phim", "grid"))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            listOf(GenreItem("Tất cả", "Thể loại phim", "grid"))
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
        val targetUrl = if (rawSpec.startsWith("http", true)) {
            rawSpec
        } else {
            "$origin/${rawSpec.trimStart('/')}"
        }
        return fetchMoviesByUrl(targetUrl, source, page = page, forcedGenre = genre.id)
    }

    private suspend fun fetchMoviesByUrl(
        baseTargetUrl: String,
        source: DonghuaSource,
        page: Int,
        forcedGenre: String?
    ): CatalogPageResult {
        val pagedUrl = if (page <= 1) {
            baseTargetUrl
        } else {
            val sep = if (baseTargetUrl.contains("?")) "&" else "?"
            "${baseTargetUrl}${sep}page=$page"
        }
        return try {
            val (finalUrl, body) = fetchCustomText(pagedUrl, timeoutMs = 8000L)
            val trimmed = body.trim()
            val finalOrigin = extractOrigin(finalUrl)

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
                val hasNextPage = Regex("""[?&]page=${page + 1}\b|/page/${page + 1}\b""").containsMatchIn(body)
                return CatalogPageResult(parsedList, page, if (hasNextPage) page + 1 else page)
            }

            // Tự dò các endpoint CMS phổ biến khi trang chủ chỉ trả vỏ HTML/SPA (chỉ chạy ở trang 1 & khi chưa lọc thể loại)
            if (page == 1 && forcedGenre == null && !looksLikeCloudflareChallenge(trimmed)) {
                val probed = probeStandardCmsCatalog(finalOrigin, source, forcedGenre)
                if (probed != null && probed.movies.isNotEmpty()) {
                    return probed
                }
            }

            // Cuối cùng: nếu trang là link .m3u8/.mp4 hoặc có <video>/<iframe> phát thẳng
            if (page == 1 && forcedGenre == null) {
                val directSrv = extractPlayableGroupFromHtml(finalUrl, trimmed, source.name)
                if (directSrv != null && directSrv.episodes.any { it.linkM3u8.isNotBlank() || it.linkEmbed.isNotBlank() }) {
                    val directMovie = DonghuaMovie(
                        id = "custom_${source.id}_direct",
                        slug = source.id.lowercase(),
                        title = source.name,
                        originalTitle = "Luồng trực tiếp từ ${source.hostname ?: extractHost(finalUrl)}",
                        studio = source.name,
                        latestEp = 1,
                        totalEp = 1,
                        rating = 9.6,
                        views = "Direct",
                        viewsNum = 1.0,
                        quality = source.quality,
                        audioModes = listOf("Thuyết Minh", "Vietsub"),
                        sources = listOf(source.id, source.name).distinct(),
                        genres = listOf("Phim Hot"),
                        scheduleDay = "Hàng ngày",
                        scheduleTime = "10:00",
                        poster = "",
                        streamIndex = 0,
                        serverGroups = listOf(directSrv),
                        customWebUrl = finalUrl
                    )
                    return CatalogPageResult(listOf(directMovie), 1, 1)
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
        return try {
            when {
                url.contains("500phim.net", ignoreCase = true) -> Phim500SourceProvider.searchAsDonghuaMovies(query)
                url.contains("nguonc.com", ignoreCase = true) -> NguonCSourceProvider.searchAsDonghuaMovies(query)
                url.contains("kkphim", ignoreCase = true) || url.contains("phimapi.com", ignoreCase = true) ->
                    KKPhimSourceProvider.searchAsDonghuaMovies(query)
                YanHh3dNowScraper.isYanNowUrl(url) -> YanHh3dNowScraper.searchMovies(
                    query,
                    YanHh3dNowScraper.migrateLegacyDomainUrl(extractOrigin(url)),
                    source.name
                )
                url.contains("yanhh3d", ignoreCase = true) -> YanHh3dScraper.fetchMovies(
                    baseUrl = extractOrigin(url),
                    sourceName = source.name,
                    perPage = 20,
                    search = query
                ).movies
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

    private fun extractPlayableGroupFromHtml(pageUrl: String, html: String, sourceName: String): ServerGroup? {
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        val extracted = HtmlStreamExtractor.extractStreamFromEmbedHtml(unescaped, pageUrl, CUSTOM_MOBILE_UA)
        if (extracted != null && extracted.streamUrl.isNotBlank()) {
            return ServerGroup(
                serverName = "$sourceName • HLS/MP4",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = extracted.streamUrl))
            )
        }
        val videoSrc = Regex("""<(?:video|source)[^>]+src=["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.getOrNull(1).orEmpty()
        if (videoSrc.isNotBlank()) {
            val abs = if (videoSrc.startsWith("http", true)) videoSrc else runCatching { URI(pageUrl).resolve(videoSrc).toString() }.getOrDefault(videoSrc)
            return ServerGroup(
                serverName = "$sourceName • Video",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = abs))
            )
        }
        val iframe = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.groupValues[1].trim() }
            .firstOrNull { src ->
                src.isNotBlank() &&
                    !src.contains("googletagmanager", true) &&
                    !src.contains("facebook.com/tr", true) &&
                    !src.contains("doubleclick", true)
            }
            .orEmpty()
        if (iframe.isNotBlank()) {
            val absIframe = if (iframe.startsWith("http", true)) iframe else runCatching { URI(pageUrl).resolve(iframe).toString() }.getOrDefault(iframe)
            return ServerGroup(
                serverName = "$sourceName • Sniffer",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkEmbed = absIframe, wpPageUrl = pageUrl))
            )
        }
        return null
    }

    /**
     * Trích xuất trực tiếp stream/danh sách tập từ URL phim thuộc nguồn Web tùy chỉnh.
     */
    suspend fun fetchCustomDetailServers(movie: DonghuaMovie): List<ServerGroup> {
        val cwUrl = movie.customWebUrl?.trim().orEmpty()
        if (cwUrl.isBlank()) return emptyList()
        val sourceName = movie.studio.ifBlank { "Web" }
        val url = normalizeUrl(cwUrl)

        if (url.contains(".m3u8", true) || url.contains(".mp4", true)) {
            return listOf(
                ServerGroup(
                    serverName = "$sourceName • Direct",
                    episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = url))
                )
            )
        }

        return try {
            val (finalUrl, html) = fetchCustomText(url, timeoutMs = 7000L)
            val origin = extractOrigin(finalUrl)
            val doc = Jsoup.parse(html, finalUrl)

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
            val direct = extractPlayableGroupFromHtml(finalUrl, html, sourceName)
            if (direct != null) return listOf(direct)

            // 3. Nếu không tìm thấy iframe/m3u8 tĩnh, vẫn trả link trang web để HeadlessWebViewSniffer dò lúc Play
            listOf(
                ServerGroup(
                    serverName = "$sourceName • Web",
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
        if (url.contains(".m3u8", ignoreCase = true) || url.contains(".mp4", ignoreCase = true)) {
            return ServerGroup(
                serverName = "$sourceName • Direct Stream",
                episodes = listOf(EpisodeItem(name = "Tập 1", slug = "tap-1", linkM3u8 = url))
            )
        }
        return try {
            val (finalUrl, html) = fetchCustomText(url, timeoutMs = 7000L)
            extractPlayableGroupFromHtml(finalUrl, html, sourceName)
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
        if (url.contains(".m3u8", true) || url.contains(".mp4", true)) {
            return StreamResult(linkM3u8 = url, headers = headers)
        }

        // Bước 1: Quét HTML bằng YanHh3dNowScraper / HtmlStreamExtractor
        runCatching {
            val (finalUrl, html) = fetchCustomText(url, timeoutMs = 7000L, referer = refererBase ?: "$origin/")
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
            val nestedIframe = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (nestedIframe.isNotBlank()) {
                val absIframe = if (nestedIframe.startsWith("http", true)) nestedIframe
                else runCatching { URI(finalUrl).resolve(nestedIframe).toString() }.getOrDefault(nestedIframe)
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
