package com.hoathinh3d.donghua.data.source

import android.content.Context
import android.util.Base64
import com.hoathinh3d.donghua.core.AppCacheRegistry
import com.hoathinh3d.donghua.core.BoundedLruCache
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.GenreItem
import com.hoathinh3d.donghua.data.model.MovieDetailResult
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.model.StreamResult
import com.hoathinh3d.donghua.data.model.WpSourceRef
import com.hoathinh3d.donghua.player.HeadlessWebViewSniffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.text.Normalizer
import kotlin.math.floor

/**
 * Scraper & Stream Resolver chuyên sâu cho https://yanhh3d.you (Laravel + StreamRPT1/FB/StreamC).
 * Hỗ trợ:
 * - Lấy toàn bộ 18+ phân loại, lọc trang chủ, tìm kiếm và phân trang
 * - Lấy lịch chiếu 7 ngày qua CSRF + AJAX `/ajax/sever/load-lich-chieu`
 * - Lấy đầy đủ audio tabs (Thuyết Minh / Vietsub), toàn bộ các tập và toàn bộ máy chủ (#list_sv .btn3dsv)
 * - Giải mã trực tiếp streamrpt1 `data-obf -> pU (stream-plain)` (#EXTM3U) và `play-fb-v8 -> cccc` (.mp4)
 */
object YanHh3dNowScraper {
    @Volatile
    var YAN_NOW_BASE: String = "https://yanhh3d.you"

    fun isYanNowUrl(url: String?): Boolean =
        com.hoathinh3d.donghua.core.RemoteSourceConfig.isYanNowUrl(url)

    fun migrateLegacyDomainUrl(url: String): String =
        com.hoathinh3d.donghua.core.RemoteSourceConfig.rewriteUrl(url)

    fun clearDomainCache() {
        cache.clear()
        watchButtonsCache.clear()
        homeHtmlCache.clear()
        cachedCsrfToken = ""
    }

    fun invalidateStreamCache(watchPageUrl: String, serverKey: String) {
        if (watchPageUrl.isBlank()) return
        val normalizedWatchUrl = migrateLegacyDomainUrl(watchPageUrl)
        val btnName = serverKey.removePrefix("now:")
        cache.remove("now_stream_${normalizedWatchUrl}_$btnName")
    }
    private const val CACHE_TTL_MS = 60L * 60L * 1000L
    private const val STREAM_CACHE_TTL_MS = 6L * 60L * 1000L
    private const val WATCH_BTNS_CACHE_TTL_MS = 15L * 60L * 1000L

    private val cache = BoundedLruCache<String, Any>(48)
    private val watchButtonsCache = BoundedLruCache<String, List<WatchServerBtn>>(32)
    private val homeHtmlMutex = Mutex()
    private val homeHtmlCache = BoundedLruCache<String, String>(4)
    private const val HOME_HTML_SHARED_TTL_MS = 15_000L

    @Volatile
    private var cachedCsrfToken: String = ""
    private val csrfTokenCache = BoundedLruCache<String, String>(8)

    private val EP_SLUG_PRIORITY_REGEX = Regex("""(?:tap|ep|episode)[-_]?(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val GENERIC_NUM_REGEX = Regex("""(\d+(?:\.\d+)?)""")

    private fun extractNumericEpisode(epSlug: String, rawTitle: String, fallbackIdx: Int): Double {
        val candidate = epSlug.ifEmpty { rawTitle }
        val match = EP_SLUG_PRIORITY_REGEX.find(candidate)
            ?: GENERIC_NUM_REGEX.find(rawTitle.ifEmpty { epSlug })
            ?: GENERIC_NUM_REGEX.find(candidate)
        return match?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: (fallbackIdx + 1).toDouble()
    }

    init {
        AppCacheRegistry.register { clearAll ->
            if (clearAll) {
                cache.clear()
                watchButtonsCache.clear()
                homeHtmlCache.clear()
            } else {
                cache.trimToFraction(0.5f)
                watchButtonsCache.trimToFraction(0.5f)
                homeHtmlCache.clear()
            }
        }
    }

    private fun <T> getCache(key: String): T? {
        @Suppress("UNCHECKED_CAST")
        return cache.get(key) as? T
    }

    private fun setCache(key: String, value: Any, ttlMs: Long = CACHE_TTL_MS) {
        cache.put(key, value, ttlMs)
    }

    private fun normalizeNfcLower(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFC).trim().lowercase()

    val DAY_TO_NOW_PARAM = mapOf(
        "Thứ 2" to "mon",
        "Thứ 3" to "tue",
        "Thứ 4" to "wed",
        "Thứ 5" to "thu",
        "Thứ 6" to "fri",
        "Thứ 7" to "sat",
        "Chủ Nhật" to "sun"
    )

    val STATIC_CATEGORIES = listOf(
        GenreItem(id = "Tất cả", label = "Thể loại phim", icon = "grid", sourceSlug = "moi-cap-nhat"),
        GenreItem(id = "Phim Hot", label = "Phim Hot", icon = "flame", sourceSlug = "topic:phim-hot"),
        GenreItem(id = "Phim Chiếu Rạp", label = "Phim Chiếu Rạp", icon = "sparkles", sourceSlug = "topic:phim-chieu-rap"),
        GenreItem(id = "Phim Lẻ", label = "Phim Lẻ", icon = "film", sourceSlug = "phim-le"),
        GenreItem(id = "Phim Bộ", label = "Phim Bộ", icon = "grid", sourceSlug = "topic:phim-bo"),
        GenreItem(id = "Phim Hoạt Hình", label = "Phim Hoạt Hình", icon = "dragon", sourceSlug = "hoat-hinh-3d"),
        GenreItem(id = "Phim Hành Động", label = "Phim Hành Động", icon = "sword", sourceSlug = "topic:phim-hanh-dong"),
        GenreItem(id = "Tình Cảm", label = "Tình Cảm", icon = "tag", sourceSlug = "topic:tinh-cam"),
        GenreItem(id = "Đang chiếu", label = "Đang chiếu", icon = "broadcast", sourceSlug = "dang-chieu"),
        GenreItem(id = "Hoàn thành", label = "Đã hoàn thành", icon = "check", sourceSlug = "hoan-thanh"),
        GenreItem(id = "Hoạt Hình 4K", label = "Hoạt Hình 4K", icon = "sparkles", sourceSlug = "hoat-hinh-4k"),
        GenreItem(id = "Hoạt Hình 2D", label = "Hoạt Hình 2D", icon = "film", sourceSlug = "hoat-hinh-2d"),
        GenreItem(id = "Hoạt Hình AI", label = "Hoạt Hình AI", icon = "bolt", sourceSlug = "hoat-hinh-ai"),
        GenreItem(id = "Tiên Hiệp", label = "Tiên Hiệp", icon = "yinyang", sourceSlug = "the-loai/tien-hiep"),
        GenreItem(id = "Huyền Huyễn", label = "Huyền Huyễn", icon = "dragon", sourceSlug = "the-loai/huyen-huyen"),
        GenreItem(id = "Kiếm Hiệp", label = "Kiếm Hiệp", icon = "sword", sourceSlug = "the-loai/kiem-hiep"),
        GenreItem(id = "Cổ Trang", label = "Cổ Trang", icon = "crown", sourceSlug = "the-loai/co-trang"),
        GenreItem(id = "Trùng Sinh", label = "Trùng Sinh", icon = "flame", sourceSlug = "the-loai/trung-sinh"),
        GenreItem(id = "Xuyên Không", label = "Xuyên Không", icon = "hurricane", sourceSlug = "the-loai/xuyen-khong"),
        GenreItem(id = "Hài Hước", label = "Hài Hước", icon = "laugh", sourceSlug = "the-loai/hai-huoc"),
        GenreItem(id = "Hiện Đại", label = "Hiện Đại", icon = "city", sourceSlug = "the-loai/hien-dai"),
        GenreItem(id = "HHKungFu", label = "HHKungFu", icon = "sword", sourceSlug = "the-loai/hhkungfu"),
        GenreItem(id = "CN Animation", label = "CN Animation", icon = "tag", sourceSlug = "the-loai/cn-animation")
    )

    data class WatchServerBtn(
        val id: String,
        val name: String,
        val label: String,
        val dataSrc: String
    )

    data class NowMoviesPage(
        val movies: List<DonghuaMovie>,
        val totalPages: Int
    )

    data class NowTabEpisodes(
        val audioLabel: String,
        val episodes: List<EpisodeItem>
    )

    data class DetailMetadata(
        val title: String = "",
        val originTitle: String = "",
        val description: String = "",
        val posterUrl: String = "",
        val status: String = "",
        val genres: List<String> = emptyList(),
        val countries: List<String> = emptyList(),
        val year: Int = 0,
        val latestEp: Int = 0,
        val totalEp: Int = 0,
        val quality: String = "4K HDR"
    )

    fun parseDetailMetadata(
        html: String,
        baseUrl: String = YAN_NOW_BASE,
        fallbackDesc: String = "",
        preParsedDoc: Document? = null
    ): DetailMetadata {
        if (html.isBlank() && preParsedDoc == null) return DetailMetadata(description = fallbackDesc)
        val cleanBase = baseUrl.trimEnd('/')
        val doc = preParsedDoc ?: Jsoup.parse(html, cleanBase)

        val h1 = doc.selectFirst("h1.film-name, .anisc-detail .film-name")
        val title = h1?.text()?.trim().orEmpty()
        val dataJName = h1?.attr("data-jname")?.trim().orEmpty()
            .ifBlank { doc.selectFirst(".breadcrumb-item.active")?.attr("data-jname")?.trim().orEmpty() }
        val originTitle = if (dataJName.isNotBlank() && !dataJName.equals(title, ignoreCase = true)) {
            dataJName
        } else {
            title
        }

        val description = doc.selectFirst(".film-description .text, .film-description")?.text()?.trim()
            ?.ifBlank { doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim().orEmpty() }
            ?.ifBlank { fallbackDesc }
            .orEmpty()

        val rawPoster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.ifBlank { MovieRepository.extractPosterUrl(doc.selectFirst(".film-poster-img"), cleanBase) }
            .orEmpty()
        val poster = MovieRepository.normalizePosterUrl(rawPoster, cleanBase)

        var status = ""
        var year = 0
        var latestEp = 0
        var totalEp = 0
        val genres = mutableListOf<String>()
        val countries = mutableListOf<String>()

        for (item in doc.select(".anisc-info .item, .film-infor .item")) {
            val headText = item.selectFirst(".item-head")?.text()?.trim().orEmpty()
            val fullText = item.text().trim()
            val valueText = if (headText.isNotBlank() && fullText.startsWith(headText)) {
                fullText.removePrefix(headText).trim()
            } else {
                fullText.substringAfter(':', fullText).trim()
            }
            val lowHead = headText.ifBlank { fullText.substringBefore(':') }.lowercase()

            when {
                lowHead.contains("thời lượng") -> {
                    val ratio = Regex("""(\d+)\s*/\s*(\d+)""").find(valueText)
                    if (ratio != null) {
                        latestEp = maxOf(latestEp, ratio.groupValues[1].toIntOrNull() ?: 0)
                        totalEp = maxOf(totalEp, ratio.groupValues[2].toIntOrNull() ?: 0)
                    } else {
                        YanHh3dScraper.parseTickRateBadge(valueText)?.let { tm ->
                            latestEp = maxOf(latestEp, tm.latestEp)
                            totalEp = maxOf(totalEp, tm.totalEp)
                        }
                    }
                }
                lowHead.contains("trạng thái") -> {
                    status = valueText
                }
                lowHead.contains("tập mới nhất") -> {
                    val epNum = Regex("""(\d+)""").find(valueText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    latestEp = maxOf(latestEp, epNum)
                }
                lowHead.contains("thể loại") -> {
                    val links = item.select("a")
                    if (links.isNotEmpty()) {
                        links.mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }.forEach { genres.add(it) }
                    } else if (valueText.isNotBlank()) {
                        genres.add(valueText)
                    }
                }
                lowHead.contains("quốc gia") -> {
                    val links = item.select("a")
                    if (links.isNotEmpty()) {
                        links.mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }.forEach { countries.add(it) }
                    } else if (valueText.isNotBlank()) {
                        countries.add(valueText)
                    }
                }
                lowHead.contains("năm") -> {
                    year = Regex("""\b(19\d{2}|20\d{2})\b""").find(valueText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                }
            }
        }

        if (countries.isEmpty() && genres.any { it.contains("CN", true) || it.contains("Trung", true) }) {
            countries.add("Trung Quốc")
        }

        val badgeText = doc.selectFirst(".tick-rate, .tick-quality")?.text().orEmpty()
        val quality = YanHh3dScraper.parseTickRateBadge(badgeText)?.quality?.takeIf { it.isNotBlank() } ?: "4K HDR"

        return DetailMetadata(
            title = title,
            originTitle = originTitle,
            description = description,
            posterUrl = poster,
            status = status,
            genres = genres.distinct(),
            countries = countries.distinct(),
            year = year,
            latestEp = latestEp,
            totalEp = totalEp,
            quality = quality
        )
    }

    fun parseSpotlightHtml(
        html: String,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now"
    ): List<DonghuaMovie> {
        if (html.isBlank()) return emptyList()
        val cleanBase = baseUrl.trimEnd('/')
        val doc = Jsoup.parse(html, cleanBase)
        val slides = doc.select("#trending-home .flw-item.swiper-slide, .block_area_trending .flw-item")
        if (slides.isEmpty()) return emptyList()
        val wrapperHtml = slides.joinToString("\n") { it.outerHtml() }
        return parseMoviesListHtml(wrapperHtml, cleanBase, sourceName, forcedGenre = "Phim Hot").movies
    }

    fun parseAjaxSearchSuggestJson(
        jsonText: String,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now"
    ): List<DonghuaMovie> {
        val trimmed = jsonText.trim()
        if (!trimmed.startsWith("{")) return emptyList()
        return try {
            val obj = JSONObject(trimmed)
            val dataHtml = obj.optString("data")
            if (dataHtml.isBlank()) return emptyList()
            val cleanBase = baseUrl.trimEnd('/')
            val doc = Jsoup.parse(dataHtml, cleanBase)
            val out = mutableListOf<DonghuaMovie>()
            val seen = HashSet<String>()
            for ((idx, a) in doc.select("li a[href], a[href]").withIndex()) {
                val rawHref = a.absUrl("href").ifBlank {
                    val rel = a.attr("href")
                    if (rel.startsWith("http")) rel else "$cleanBase/${rel.trimStart('/')}"
                }
                val slug = rawHref.trimEnd('/').substringAfterLast('/').substringBefore('?')
                if (slug.isBlank() || !seen.add(slug.lowercase())) continue
                val imgEl = a.selectFirst("img")
                val poster = MovieRepository.extractPosterUrl(imgEl, cleanBase)
                val title = a.attr("title").trim()
                    .ifBlank { imgEl?.attr("alt")?.trim().orEmpty() }
                    .ifBlank { a.text().trim() }
                if (title.isBlank()) continue
                out.add(
                    DonghuaMovie(
                        id = "yannow_$slug",
                        slug = slug,
                        title = title,
                        originalTitle = "$sourceName • $title",
                        yanUrl = rawHref,
                        wpSources = listOf(WpSourceRef(cleanBase, 0, rawHref, sourceName)),
                        studio = "$sourceName • 4K HDR",
                        latestEp = 1,
                        totalEp = 0,
                        rating = 9.7,
                        views = "4K VIP",
                        viewsNum = (50 - idx).coerceAtLeast(1).toDouble(),
                        quality = "4K HDR",
                        audioModes = listOf("Thuyết Minh", "Vietsub"),
                        sources = listOf(sourceName),
                        genres = listOf("Hoạt Hình 3D"),
                        scheduleDay = "Hàng ngày",
                        scheduleTime = "10:00",
                        poster = poster,
                        thumb = poster,
                        streamIndex = idx % 4
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun parseCategoriesFromHtml(html: String): List<GenreItem> {
        val merged = LinkedHashMap<String, GenreItem>()
        val usedIds = HashSet<String>()
        merged["moi-cap-nhat"] = STATIC_CATEGORIES.first()
        usedIds.add("tất cả")

        // Ưu tiên đưa 7 chủ đề phổ biến lên đầu ngay sau nút "Thể loại phim"
        val doc = Jsoup.parse(html)
        val links = doc.select("nav a[href], header a[href], .menu a[href], a[href]")
        val exactSlugs = setOf(
            "moi-cap-nhat", "hoat-hinh-3d", "hoat-hinh-2d", "hoat-hinh-4k",
            "hoat-hinh-ai", "hoan-thanh", "dang-chieu", "phim-le", "phim-bo",
            "phim-chieu-rap", "phim-hot", "hoat-hinh", "hanh-dong", "tinh-cam"
        )
        val liveLinks = LinkedHashMap<String, GenreItem>()
        for (a in links) {
            val href = a.attr("href").trim()
            if (href.contains("page=") || href.contains("#")) continue
            val cleanPath = href
                .replace(Regex("^https?://[^/]+"), "")
                .trim('/')
            val lowPath = cleanPath.lowercase()
            val isCategoryPath = lowPath.startsWith("the-loai/") ||
                lowPath.startsWith("danh-sach/") ||
                lowPath.startsWith("loai-phim/") ||
                lowPath.startsWith("quoc-gia/") ||
                lowPath.startsWith("phim-") ||
                lowPath.startsWith("top-") ||
                lowPath in exactSlugs
            if (isCategoryPath) {
                val rawLabel = a.attr("title").ifBlank { a.text() }.trim()
                val label = Normalizer.normalize(rawLabel, Normalizer.Form.NFC)
                val lowLabel = label.lowercase()
                if (label.isNotBlank() &&
                    label.length <= 42 &&
                    lowLabel != "xem thêm" &&
                    !liveLinks.containsKey(cleanPath)
                ) {
                    liveLinks[cleanPath] = GenreItem(
                        id = label,
                        label = label,
                        icon = "tag",
                        sourceSlug = cleanPath
                    )
                }
            }
        }

        for (cat in STATIC_CATEGORIES.drop(1)) {
            val liveMatch = liveLinks.values.firstOrNull { g ->
                val l = normalizeNfcLower(g.label)
                val s = (g.sourceSlug ?: "").lowercase()
                when (cat.id) {
                    "Phim Hot" -> l.contains("phim hot") || s.contains("phim-hot")
                    "Phim Chiếu Rạp" -> l.contains("chiếu rạp") || s.contains("chieu-rap")
                    "Phim Lẻ" -> s == "phim-le" || l.contains("phim lẻ")
                    "Phim Bộ" -> s == "phim-bo" || l.contains("phim bộ")
                    "Phim Hoạt Hình" -> s == "hoat-hinh-3d" || s == "hoat-hinh" || l == "hoạt hình 3d"
                    "Phim Hành Động" -> l.contains("hành động") || s.contains("hanh-dong")
                    "Tình Cảm" -> l.contains("tình cảm") || s.contains("tinh-cam")
                    else -> s == cat.sourceSlug
                }
            }
            val chosen = if (liveMatch != null) {
                cat.copy(sourceSlug = liveMatch.sourceSlug)
            } else cat
            val key = chosen.sourceSlug ?: chosen.id
            if (usedIds.add(normalizeNfcLower(chosen.id))) {
                merged[key] = chosen
            }
        }

        for ((path, g) in liveLinks) {
            val normLabel = normalizeNfcLower(g.id)
            if (normLabel == "xem thêm" || normLabel == "mới cập nhật") continue
            if (usedIds.add(normLabel) && !merged.containsKey(path)) {
                merged[path] = g
            }
        }
        return merged.values.toList()
    }

    suspend fun fetchCategories(
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now",
        forceRefresh: Boolean = false
    ): List<GenreItem> {
        val cacheKey = "now_cats_$baseUrl"
        if (!forceRefresh) {
            getCache<List<GenreItem>>(cacheKey)?.let { return it }
        }
        return try {
            val html = fetchHtmlAndCaptureSession(baseUrl)
            val parsed = parseCategoriesFromHtml(html)
            if (parsed.isNotEmpty()) setCache(cacheKey, parsed)
            parsed.ifEmpty { STATIC_CATEGORIES }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            STATIC_CATEGORIES
        }
    }

    fun parseMoviesListHtml(
        html: String,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now",
        forcedGenre: String? = null
    ): NowMoviesPage {
        val cleanBase = baseUrl.trimEnd('/')
        val doc = Jsoup.parse(html, cleanBase)
        val items = doc.select(".film_list-wrap .flw-item, .tab-content .flw-item")
            .ifEmpty { doc.select(".flw-item") }
        val seen = HashSet<String>()
        val list = ArrayList<DonghuaMovie>(items.size)

        for ((idx, item) in items.withIndex()) {
            val linkEl = item.selectFirst("a.film-poster-ahref[href], a[href]") ?: continue
            val rawHref = linkEl.absUrl("href").ifBlank {
                val rel = linkEl.attr("href")
                if (rel.startsWith("http")) rel else "$cleanBase/${rel.trimStart('/')}"
            }
            val slug = rawHref.trimEnd('/').substringAfterLast('/').substringBefore('?')
            val normSlug = slug.lowercase()
            if (slug.isBlank() || !seen.add(normSlug)) continue

            val imgEl = item.selectFirst("img")
            val poster = MovieRepository.extractPosterUrl(imgEl, cleanBase)

            val title = item.selectFirst("h4, .film-name a, .film-name")?.text()?.trim()
                ?.ifBlank { linkEl.attr("title").trim() }
                ?.ifBlank { imgEl?.attr("alt")?.trim().orEmpty() }
                .orEmpty()
            if (title.isBlank()) continue

            val tickRate = item.selectFirst(".tick-rate")?.text().orEmpty()
            val tickMeta = YanHh3dScraper.parseTickRateBadge(tickRate)
            val tickDub = item.selectFirst(".tick-dub")?.text().orEmpty()
            val isTm = tickDub.contains("TM", ignoreCase = true) ||
                title.contains("thuyết minh", ignoreCase = true) ||
                slug.contains("thuyet-minh", ignoreCase = true)

            val audioModes = if (isTm) listOf("Thuyết Minh", "Vietsub") else listOf("Vietsub", "Thuyết Minh")
            val quality = tickMeta?.quality?.takeIf { it.isNotBlank() }
                ?: if (tickDub.contains("4K", ignoreCase = true)) "4K UHD" else "1080p"

            val genres = mutableListOf("Hoạt Hình 3D")
            if (!forcedGenre.isNullOrBlank() &&
                forcedGenre != "Tất cả" &&
                forcedGenre != "Đang chiếu" &&
                forcedGenre != "Hoàn thành"
            ) {
                genres.add(0, forcedGenre)
            }

            list.add(
                DonghuaMovie(
                    id = "yannow_$slug",
                    slug = slug,
                    title = title,
                    originalTitle = "$sourceName • $title",
                    yanUrl = rawHref,
                    wpSources = listOf(WpSourceRef(cleanBase, 0, rawHref, sourceName)),
                    statusLabel = when {
                        forcedGenre == "Đang chiếu" -> "Đang chiếu"
                        forcedGenre == "Hoàn thành" -> "Hoàn thành"
                        tickMeta?.isCompletedHint == true -> "Hoàn thành"
                        tickMeta?.isOngoingHint == true -> "Đang chiếu"
                        else -> null
                    },
                    studio = "$sourceName • $quality",
                    latestEp = tickMeta?.latestEp ?: 1,
                    totalEp = tickMeta?.totalEp ?: 0,
                    rating = 9.8,
                    views = "4K VIP",
                    viewsNum = (100 - idx).coerceAtLeast(1).toDouble(),
                    quality = quality,
                    audioModes = audioModes,
                    sources = listOf(sourceName),
                    genres = genres.distinct(),
                    scheduleDay = "Hàng ngày",
                    scheduleTime = "10:00",
                    poster = poster,
                    thumb = poster,
                    streamIndex = idx % 4
                )
            )
        }

        val maxPage = doc.select("a[href*='page=']").mapNotNull { el ->
            Regex("""page=(\d+)""").find(el.attr("href"))?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 1

        return NowMoviesPage(list, maxPage)
    }

    /**
     * Trích xuất BXH Top 10 thịnh hành trực tiếp từ khối `.block_area-realtime` (#top-viewed-day)
     * trên trang chủ nguồn chính yanhh3d.now theo thứ tự #1..#10.
     */
    fun parseRealtimeRankingHtml(
        html: String,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now"
    ): List<DonghuaMovie> {
        val cleanBase = baseUrl.trimEnd('/')
        val doc = Jsoup.parse(html, cleanBase)
        val chartItems = doc.select(".block_area-realtime #top-viewed-day li.item-top")
            .ifEmpty { doc.select(".block_area-realtime li.item-top") }
        if (chartItems.isEmpty()) return emptyList()

        val seen = HashSet<String>()
        val result = ArrayList<DonghuaMovie>(10)
        for ((idx, item) in chartItems.withIndex()) {
            if (result.size >= 10) break
            val linkEl = item.selectFirst(".film-name a[href], .film-poster a[href], a[href]") ?: continue
            val rawHref = linkEl.absUrl("href").ifBlank {
                val rel = linkEl.attr("href")
                if (rel.startsWith("http")) rel else "$cleanBase/${rel.trimStart('/')}"
            }
            val slug = rawHref.trimEnd('/').substringAfterLast('/').substringBefore('?')
            val normSlug = slug.lowercase()
            if (slug.isBlank() || !seen.add(normSlug)) continue

            val imgEl = item.selectFirst("img")
            val poster = MovieRepository.extractPosterUrl(imgEl, cleanBase)

            val title = item.selectFirst(".film-name a, .film-name")?.text()?.trim()
                ?.ifBlank { linkEl.attr("title").trim() }
                ?.ifBlank { imgEl?.attr("alt")?.trim().orEmpty() }
                .orEmpty()
            if (title.isBlank()) continue

            val rank = item.selectFirst(".film-number span")?.text()?.trim()?.toIntOrNull() ?: (idx + 1)
            val infoRaw = item.selectFirst(".fd-infor .fdi-item, .fdi-item")?.text().orEmpty()
            val tickMeta = YanHh3dScraper.parseTickRateBadge(infoRaw)
            val quality = tickMeta?.quality?.takeIf { it.isNotBlank() }
                ?: if (infoRaw.contains("4K", ignoreCase = true)) "4K UHD" else "1080p"

            result.add(
                DonghuaMovie(
                    id = "yannow_$slug",
                    slug = slug,
                    title = title,
                    originalTitle = "$sourceName • BXH #$rank",
                    yanUrl = rawHref,
                    wpSources = listOf(WpSourceRef(cleanBase, 0, rawHref, sourceName)),
                    studio = "$sourceName • $quality",
                    latestEp = tickMeta?.latestEp ?: 1,
                    totalEp = tickMeta?.totalEp ?: 0,
                    rating = 9.9,
                    views = "BXH #$rank",
                    viewsNum = (1000 - (rank - 1)).toDouble(),
                    quality = quality,
                    audioModes = listOf("Thuyết Minh", "Vietsub"),
                    sources = listOf(sourceName),
                    genres = listOf("Hoạt Hình 3D"),
                    scheduleDay = "Hàng ngày",
                    scheduleTime = "10:00",
                    poster = poster,
                    thumb = poster,
                    streamIndex = idx % 4
                )
            )
        }
        return result
    }

    /**
     * Đồng bộ hóa thời gian thực Top 10 BXH thịnh hành từ trang chủ nguồn chính (không dùng cache cũ).
     */
    suspend fun fetchRealtimeTrendingTop10(
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now",
        bypassCache: Boolean = true
    ): List<DonghuaMovie> {
        val cleanBase = baseUrl.trimEnd('/')
        return try {
            val html = fetchHtmlAndCaptureSession(cleanBase, bypassCache = bypassCache)
            parseRealtimeRankingHtml(html, cleanBase, sourceName)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            com.hoathinh3d.donghua.core.AppDiagnostics.log("YanNow", "Top10 err: ${t.message}")
            emptyList()
        }
    }

    suspend fun fetchMoviesByPath(
        path: String = "moi-cap-nhat",
        page: Int = 1,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now",
        forcedGenre: String? = null,
        bypassCache: Boolean = false
    ): NowMoviesPage {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = path.trim().trim('/')
        val cacheKey = "now_list_${cleanBase}_${cleanPath}_${page}_${forcedGenre.orEmpty()}"
        if (!bypassCache) {
            getCache<NowMoviesPage>(cacheKey)?.let { return it }
        }

        val targetUrl = buildString {
            append(cleanBase)
            if (cleanPath.isNotEmpty()) append("/$cleanPath")
            if (page > 1) append("?page=$page")
        }
        return try {
            val html = YanHh3dNowSourceProvider.fetchPageHtml(targetUrl, referer = "$cleanBase/", bypassCache = bypassCache, timeoutMs = 8000L)
            val parsed = parseMoviesListHtml(html, cleanBase, sourceName, forcedGenre)
            if (parsed.movies.isNotEmpty()) setCache(cacheKey, parsed)
            parsed
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            com.hoathinh3d.donghua.core.AppDiagnostics.log("YanNow", "List err ($path): ${t.message}")
            NowMoviesPage(emptyList(), 1)
        }
    }

    suspend fun searchMovies(
        keyword: String,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now"
    ): List<DonghuaMovie> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val cleanBase = baseUrl.trimEnd('/')
        val cacheKey = "now_search_${cleanBase}_${q.lowercase()}"
        getCache<List<DonghuaMovie>>(cacheKey)?.let { return it }

        return try {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val html = runCatching {
                YanHh3dNowSourceProvider.fetchPageHtml("$cleanBase/search?keysearch=$encoded", referer = "$cleanBase/", timeoutMs = 7500L)
            }.getOrDefault("")
            val parsed = if (html.isNotBlank()) {
                parseMoviesListHtml(html, cleanBase, sourceName).movies
            } else emptyList()
            val finalMovies = if (parsed.isNotEmpty()) {
                parsed
            } else {
                val sugJson = runCatching {
                    YanHh3dNowSourceProvider.fetchJsonAjax("$cleanBase/ajax/search/suggest?ajaxSearch=1&keysearch=$encoded", "$cleanBase/")
                }.getOrDefault("")
                parseAjaxSearchSuggestJson(sugJson, cleanBase, sourceName)
            }
            if (finalMovies.isNotEmpty()) setCache(cacheKey, finalMovies)
            finalMovies
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun fetchScheduleByDay(
        dayName: String,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now"
    ): List<DonghuaMovie> {
        val dayParam = DAY_TO_NOW_PARAM[dayName] ?: return emptyList()
        val cleanBase = baseUrl.trimEnd('/')
        val cacheKey = "now_sched_${cleanBase}_$dayParam"
        getCache<List<DonghuaMovie>>(cacheKey)?.let { return it }

        return try {
            for (attempt in 0..1) {
                var csrf = csrfTokenCache.get(cleanBase) ?: cachedCsrfToken
                if (csrf.isBlank() || attempt > 0) {
                    fetchHtmlAndCaptureSession(cleanBase, bypassCache = attempt > 0)
                    csrf = csrfTokenCache.get(cleanBase) ?: cachedCsrfToken
                }
                if (csrf.isBlank()) return emptyList()

                val (code, raw) = YanHh3dNowSourceProvider.postAjaxForm(
                    url = "$cleanBase/ajax/sever/load-lich-chieu",
                    formParams = mapOf("days" to dayParam),
                    csrfToken = csrf,
                    referer = "$cleanBase/"
                )
                if ((code == 419 || code == 403) && attempt == 0) {
                    csrfTokenCache.remove(cleanBase)
                    cachedCsrfToken = ""
                    continue
                }
                if (code !in 200..299 || raw.isBlank()) return emptyList()
                val obj = JSONObject(raw)
                val dataHtml = obj.optString("data")
                if (dataHtml.isBlank()) return emptyList()
                val list = parseMoviesListHtml(dataHtml, cleanBase, sourceName).movies.map {
                    it.copy(scheduleDay = dayName)
                }
                if (list.isNotEmpty()) setCache(cacheKey, list)
                return list
            }
            emptyList()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchHtmlAndCaptureSession(
        baseUrl: String,
        bypassCache: Boolean = false
    ): String {
        val cleanBase = baseUrl.trimEnd('/')
        if (!bypassCache) {
            homeHtmlCache.get(cleanBase)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return homeHtmlMutex.withLock {
            if (!bypassCache) {
                homeHtmlCache.get(cleanBase)?.takeIf { it.isNotEmpty() }?.let { return@withLock it }
            }
            val html = YanHh3dNowSourceProvider.fetchPageHtml(
                url = "$cleanBase/",
                referer = "$cleanBase/",
                bypassCache = bypassCache,
                timeoutMs = 8500L
            )
            val csrf = runCatching {
                Jsoup.parse(html).selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()
            }.getOrNull().orEmpty().ifBlank {
                Regex("""<meta[^>]+name=["']csrf-token["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.getOrNull(1).orEmpty()
            }
            if (csrf.isNotBlank()) {
                cachedCsrfToken = csrf
                csrfTokenCache.put(cleanBase, csrf, CACHE_TTL_MS)
            }
            if (html.isNotEmpty()) {
                homeHtmlCache.put(cleanBase, html, HOME_HTML_SHARED_TTL_MS)
            }
            html
        }
    }

    fun parseWatchButtons(html: String): List<WatchServerBtn> {
        val doc = Jsoup.parse(html)
        val out = ArrayList<WatchServerBtn>()
        val seen = HashSet<String>()
        for (el in doc.select("#list_sv .btn3dsv, a.btn3dsv[data-src]")) {
            val src = el.attr("data-src").trim()
            if (src.isBlank()) continue
            val name = el.attr("name").ifBlank {
                el.attr("id").removePrefix("sv_")
            }.trim().ifBlank { "LINK${out.size + 1}" }
            val label = el.text().trim().ifBlank { name }
            if (seen.add("$name|$src")) {
                out.add(WatchServerBtn(id = el.attr("id"), name = name, label = label, dataSrc = src))
            }
        }
        return out
    }

    fun parseWatchPageEpisodes(
        watchHtml: String,
        baseUrl: String = YAN_NOW_BASE
    ): List<NowTabEpisodes> {
        val cleanBase = baseUrl.trimEnd('/')
        val doc = Jsoup.parse(watchHtml, cleanBase)
        val tabLabels = LinkedHashMap<String, String>()
        for (a in doc.select("#detail-ss-list .sever-ep a[href], ul.nav-tabs.sever-ep a[href]")) {
            val paneId = a.attr("href").trim().removePrefix("#")
            val lbl = a.text().trim()
            if (paneId.isNotBlank() && lbl.isNotBlank()) {
                tabLabels[paneId] = lbl
            }
        }

        val tabsOut = mutableListOf<NowTabEpisodes>()
        val panes = doc.select("#comment-widget .tab-pane")
        for (pane in panes) {
            val paneId = pane.id()
            val audioLabel = tabLabels[paneId] ?: when (paneId) {
                "top-comment" -> "Thuyết Minh"
                "new-comment" -> "Vietsub"
                else -> if (tabsOut.isEmpty()) "Thuyết Minh" else "Vietsub"
            }
            val parsed = parseEpAnchors(pane.select("a.ssl-item.ep-item, a[href*='/tap-']"), cleanBase)
            if (parsed.isNotEmpty()) {
                tabsOut.add(NowTabEpisodes(audioLabel, parsed))
            }
        }

        if (tabsOut.isEmpty()) {
            val fallback = parseEpAnchors(doc.select("#episodes-content a.ep-item, a.ssl-item.ep-item"), cleanBase)
            if (fallback.isNotEmpty()) {
                tabsOut.add(NowTabEpisodes("Thuyết Minh", fallback))
            }
        }
        return tabsOut
    }

    private fun parseEpAnchors(anchors: org.jsoup.select.Elements, cleanBase: String): List<EpisodeItem> {
        val seen = HashSet<String>()
        val list = mutableListOf<Pair<Double, EpisodeItem>>()
        for (a in anchors) {
            val href = a.absUrl("href").ifBlank {
                val rel = a.attr("href")
                if (rel.startsWith("http")) rel else "$cleanBase/${rel.trimStart('/')}"
            }
            if (href.isBlank() || href.startsWith("javascript")) continue
            val epSlug = href.trimEnd('/').substringAfterLast('/').substringBefore('?')
            if (epSlug.isBlank() || !seen.add(epSlug)) continue

            val rawTitle = a.attr("title").ifBlank { a.selectFirst(".ep-name")?.text().orEmpty() }
                .ifBlank { a.text() }.trim()
            val epNum = extractNumericEpisode(epSlug, rawTitle, list.size)
            val displayName = when {
                epSlug.contains("full", ignoreCase = true) -> "Full"
                rawTitle.startsWith("Tập", ignoreCase = true) -> rawTitle
                rawTitle.all { it.isDigit() || it == '.' } && rawTitle.isNotEmpty() -> "Tập $rawTitle"
                rawTitle.isNotEmpty() -> rawTitle
                else -> "Tập ${floor(epNum).toInt()}"
            }

            list.add(
                epNum to EpisodeItem(
                    name = displayName,
                    slug = epSlug,
                    wpBaseUrl = cleanBase,
                    wpPageUrl = href
                )
            )
        }
        return list.sortedBy { it.first }.map { it.second }
    }

    fun isStreamRptHost(url: String): Boolean {
        if (url.isBlank()) return false
        return Regex("""streamrpt\d*""", RegexOption.IGNORE_CASE).containsMatchIn(url)
    }

    internal fun isTrailerButton(btn: WatchServerBtn): Boolean =
        isTrailerLabelOrSlug(btn.label, btn.name)

    internal fun serverPriorityScore(btn: WatchServerBtn): Int {
        if (isTrailerButton(btn)) return 500
        val lbl = btn.label.lowercase()
        val src = btn.dataSrc.lowercase()
        val isNativeCapable = isStreamRptHost(src) || src.contains(".m3u8") || src.contains(".mp4")
        val base = if (isNativeCapable) 0 else 100
        val resRank = when {
            lbl == "4k" -> 1
            lbl == "1080" -> 2
            lbl == "1080+" -> 3
            lbl == "hd" -> 4
            lbl == "4k-" -> 12
            lbl == "1080-" -> 13
            lbl == "nc" -> 50
            else -> 20
        }
        // Các nút /o1/ cũ trên streamrpt (thường trỏ sf16-ads-format-sign.tiktokcdn.com dễ lỗi 404)
        // bị hạ sau /o2/ và /embed/ (1080+ 1920x1080 ổn định).
        val legacyO1Penalty = if (isStreamRptHost(src) && src.contains("/o1/")) 15 else 0
        val healthPenalty = SourceHealthTracker.hostFailurePenalty(btn.dataSrc) * 20
        return base + resRank + legacyO1Penalty + healthPenalty
    }

    internal fun isTrailerEpisode(ep: EpisodeItem): Boolean =
        isTrailerLabelOrSlug(ep.name, ep.slug)

    internal fun isTrailerLabelOrSlug(name: String, slug: String): Boolean {
        val combined = "$name $slug".lowercase()
        return Regex("""(?:^|[^a-z0-9])(tl|trailer|preview|teaser)(?:[^a-z0-9]|$)""").containsMatchIn(combined)
    }

    private fun pickSampleEpisodeUrlsForTab(tab: NowTabEpisodes): List<String> {
        val withUrl = tab.episodes.filter { !it.wpPageUrl.isNullOrBlank() }
        if (withUrl.isEmpty()) return emptyList()
        val nonTrailer = withUrl.filterNot { isTrailerEpisode(it) }
        val candidates = LinkedHashSet<String>()
        if (nonTrailer.isNotEmpty()) {
            nonTrailer.lastOrNull()?.wpPageUrl?.let { candidates.add(it) }
            if (nonTrailer.size >= 2) {
                nonTrailer[nonTrailer.size - 2].wpPageUrl?.let { candidates.add(it) }
            }
            nonTrailer.firstOrNull()?.wpPageUrl?.let { candidates.add(it) }
        }
        withUrl.lastOrNull()?.wpPageUrl?.let { candidates.add(it) }
        return candidates.toList()
    }

    internal suspend fun resolveButtonsForTab(
        tab: NowTabEpisodes,
        primarySampleUrl: String,
        primaryBtns: List<WatchServerBtn>,
        fetchWatchHtml: suspend (String) -> String
    ): List<WatchServerBtn> {
        val normPrimary = migrateLegacyDomainUrl(primarySampleUrl).trimEnd('/')
        if (primaryBtns.any { isDirectNativeServer(it) } &&
            tab.episodes.any { migrateLegacyDomainUrl(it.wpPageUrl.orEmpty()).trimEnd('/') == normPrimary }
        ) {
            return primaryBtns
        }
        val candidates = pickSampleEpisodeUrlsForTab(tab)
        if (candidates.isEmpty()) return primaryBtns
        var firstNonEmpty: List<WatchServerBtn> = emptyList()
        for (sampleEpUrl in candidates) {
            val normSample = migrateLegacyDomainUrl(sampleEpUrl).trimEnd('/')
            val btns = if (normSample == normPrimary) {
                primaryBtns
            } else {
                watchButtonsCache.get(sampleEpUrl)?.takeIf { it.isNotEmpty() } ?: runCatching {
                    val fetched = parseWatchButtons(fetchWatchHtml(sampleEpUrl)).sortedBy { serverPriorityScore(it) }
                    if (fetched.isNotEmpty()) {
                        watchButtonsCache.put(sampleEpUrl, fetched, WATCH_BTNS_CACHE_TTL_MS)
                    }
                    fetched
                }.getOrDefault(emptyList())
            }
            if (btns.any { isDirectNativeServer(it) }) {
                return btns
            }
            if (firstNonEmpty.isEmpty() && btns.isNotEmpty()) {
                firstNonEmpty = btns
            }
        }
        return if (primaryBtns.any { isDirectNativeServer(it) }) primaryBtns
        else firstNonEmpty.ifEmpty { primaryBtns }
    }

    internal fun isDirectNativeServer(btn: WatchServerBtn): Boolean {
        if (isTrailerButton(btn)) return false
        val src = btn.dataSrc.lowercase()
        // streamc.xyz dùng Cloudflare Turnstile JS shell, không trả .m3u8 trực tiếp cho ExoPlayer
        return isStreamRptHost(src) || src.contains(".m3u8") || src.contains(".mp4")
    }

    suspend fun resolveDetailPageWithHtml(
        slug: String,
        title: String? = null,
        baseUrl: String = YAN_NOW_BASE
    ): Pair<String, String>? {
        val cleanBase = baseUrl.trimEnd('/')
        if (slug.isNotBlank()) {
            val directUrl = "$cleanBase/$slug"
            val html = runCatching {
                YanHh3dNowSourceProvider.fetchPageHtml(directUrl, referer = "$cleanBase/", timeoutMs = 5500L)
            }.getOrNull()
            if (!html.isNullOrBlank() && (html.contains("film-description") || html.contains("/$slug/"))) {
                return directUrl to html
            }
        }
        val kw = title?.takeIf { it.isNotBlank() } ?: slug.replace('-', ' ')
        if (kw.isBlank()) return null
        val candidates = searchMovies(kw, cleanBase)
        val expectedLabel = title?.takeIf { it.isNotBlank() } ?: kw
        val exact = candidates.firstOrNull { m ->
            (m.slug == slug || MovieRepository.isExactCrossSourceTitleMatch(expectedLabel, m.title, m.originalTitle))
        }
        val matchedUrl = exact?.yanUrl ?: return null
        return matchedUrl to ""
    }

    suspend fun resolveDetailPageUrl(
        slug: String,
        title: String? = null,
        baseUrl: String = YAN_NOW_BASE
    ): String? = resolveDetailPageWithHtml(slug, title, baseUrl)?.first

    suspend fun fetchMovieDetail(
        slug: String,
        movieUrl: String? = null,
        movieTitle: String? = null,
        baseUrl: String = YAN_NOW_BASE,
        sourceName: String = "YanHH3D Now",
        fallbackDesc: String = "",
        preloadedHtml: String? = null
    ): MovieDetailResult {
        val cleanBase = migrateLegacyDomainUrl(baseUrl).trimEnd('/')
        var targetDetailUrl = movieUrl?.takeIf { it.startsWith("http") }?.let { migrateLegacyDomainUrl(it) }
        var prefetchedDetailHtml = preloadedHtml?.takeIf { it.isNotBlank() }.orEmpty()
        if (targetDetailUrl == null) {
            val resolved = resolveDetailPageWithHtml(slug, movieTitle, cleanBase) ?: return MovieDetailResult()
            targetDetailUrl = resolved.first
            if (prefetchedDetailHtml.isBlank()) prefetchedDetailHtml = resolved.second
        }

        val cacheKey = "now_detail_${cleanBase}_$targetDetailUrl"
        getCache<MovieDetailResult>(cacheKey)?.let { if (it.serverGroups.isNotEmpty()) return it }

        return try {
            val detailHtml = prefetchedDetailHtml.ifBlank {
                YanHh3dNowSourceProvider.fetchPageHtml(targetDetailUrl, referer = "$cleanBase/", timeoutMs = 7500L)
            }
            val doc = Jsoup.parse(detailHtml, cleanBase)
            val meta = parseDetailMetadata(detailHtml, cleanBase, fallbackDesc, preParsedDoc = doc)
            val description = meta.description
            val poster = meta.posterUrl.ifBlank { null }

            val targetSlug = targetDetailUrl.trimEnd('/').substringAfterLast('/')
            val watchCandidates = doc.select("a[href]").mapNotNull { a ->
                val h = a.absUrl("href")
                val isWatch = h.contains("/$targetSlug/tap-", ignoreCase = true) ||
                    h.contains("/sever2/$targetSlug/", ignoreCase = true) ||
                    (h.contains("/$targetSlug/") && !h.endsWith("/$targetSlug") && !h.endsWith("/$targetSlug/"))
                if (!isWatch) null else (h to a.text().trim())
            }
            val watchHref = watchCandidates.firstOrNull { (h, text) ->
                !isTrailerLabelOrSlug(text, h.substringAfterLast('/'))
            }?.first ?: watchCandidates.firstOrNull()?.first
                ?: return MovieDetailResult(
                    emptyList(),
                    description.ifBlank { null },
                    poster,
                    totalEp = meta.totalEp.takeIf { it > 0 },
                    latestEp = meta.latestEp.takeIf { it > 0 }
                )

            val watchHtml = YanHh3dNowSourceProvider.fetchPageHtml(watchHref, referer = targetDetailUrl, timeoutMs = 7500L)
            val audioTabs = parseWatchPageEpisodes(watchHtml, cleanBase)
            if (audioTabs.isEmpty()) {
                return MovieDetailResult(
                    emptyList(),
                    description.ifBlank { null },
                    poster,
                    totalEp = meta.totalEp.takeIf { it > 0 },
                    latestEp = meta.latestEp.takeIf { it > 0 }
                )
            }

            val primaryBtns = parseWatchButtons(watchHtml).sortedBy { serverPriorityScore(it) }
            val primarySampleUrl = watchHref
            if (primaryBtns.isNotEmpty()) {
                watchButtonsCache.put(primarySampleUrl, primaryBtns, WATCH_BTNS_CACHE_TTL_MS)
            }

            // Bỏ qua các tập Trailer/Preview (VD: "169 TL") khi dò máy chủ cho từng tab âm thanh
            // để tránh việc nút "Trailer" (Facebook embed) che mất các máy chủ streamrpt1 trực tiếp.
            val tabButtonsMap = LinkedHashMap<Int, List<WatchServerBtn>>()
            coroutineScope {
                val jobs = audioTabs.mapIndexed { idx, tab ->
                    async {
                        val btns = resolveButtonsForTab(
                            tab = tab,
                            primarySampleUrl = primarySampleUrl,
                            primaryBtns = primaryBtns
                        ) { epUrl ->
                            YanHh3dNowSourceProvider.fetchPageHtml(epUrl, referer = targetDetailUrl, timeoutMs = 6000L)
                        }
                        idx to btns
                    }
                }
                for (j in jobs) {
                    val (idx, btns) = j.await()
                    tabButtonsMap[idx] = btns
                }
            }

            val serverGroups = mutableListOf<ServerGroup>()
            audioTabs.forEachIndexed { tabIdx, tab ->
                val rawBtns = tabButtonsMap[tabIdx].orEmpty()
                val btns = rawBtns.filterNot { isTrailerButton(it) }
                if (btns.isEmpty()) {
                    if (rawBtns.isEmpty()) {
                        serverGroups.add(
                            ServerGroup(
                                serverName = "$sourceName • ${tab.audioLabel}",
                                episodes = tab.episodes.map { ep ->
                                    ep.copy(wpServerType = "now:AUTO", wpServerSv = "hls")
                                }
                            )
                        )
                    }
                } else {
                    for (btn in btns) {
                        val isHlsCapable = isDirectNativeServer(btn)
                        serverGroups.add(
                            ServerGroup(
                                serverName = "$sourceName • ${tab.audioLabel} (${btn.label})",
                                episodes = tab.episodes.map { ep ->
                                    ep.copy(
                                        wpServerType = "now:${btn.name}",
                                        wpServerSv = if (isHlsCapable) "hls" else "embed"
                                    )
                                }
                            )
                        )
                    }
                }
            }

            val maxEps = serverGroups.maxOfOrNull { it.episodes.size } ?: 0
            val outLatest = maxOf(meta.latestEp, maxEps)
            val outTotal = maxOf(meta.totalEp, outLatest)
            val out = MovieDetailResult(
                serverGroups = serverGroups,
                description = description.ifBlank { null },
                poster = poster?.ifBlank { null },
                totalEp = if (outTotal > 0) outTotal else null,
                latestEp = if (outLatest > 0) outLatest else null,
                title = meta.title.ifBlank { null },
                originTitle = meta.originTitle.ifBlank { null },
                genres = meta.genres,
                countries = meta.countries
            )
            if (out.serverGroups.isNotEmpty()) setCache(cacheKey, out)
            out
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            com.hoathinh3d.donghua.core.AppDiagnostics.log("YanNow", "Detail err ($slug): ${e.message}")
            MovieDetailResult()
        }
    }

    private fun decodeBase64Compat(input: String): ByteArray {
        val clean = input.trim().replace('-', '+').replace('_', '/')
        val padded = when (clean.length % 4) {
            2 -> "$clean=="
            3 -> "$clean="
            else -> clean
        }
        val androidDecoded = runCatching { Base64.decode(padded, Base64.DEFAULT) }.getOrNull()
        if (androidDecoded != null && androidDecoded.isNotEmpty()) return androidDecoded

        // Pure Kotlin Base64 decoder (API 23+ & JVM unit-test safe, avoids java.util.Base64 API 26+)
        val out = ByteArray((padded.length * 3) / 4)
        var outIdx = 0
        var buf = 0
        var bits = 0
        for (ch in padded) {
            if (ch == '=') break
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+' -> 62
                '/' -> 63
                else -> continue
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[outIdx++] = ((buf shr bits) and 0xFF).toByte()
            }
        }
        return out.copyOf(outIdx)
    }

    fun decodeStreamrptObf(html: String): String? {
        val b64 = Regex("""data-obf=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1) ?: return null
        return try {
            val decoded = String(decodeBase64Compat(b64), Charsets.UTF_8)
            val obj = JSONObject(decoded)
            // Chỉ lấy pU (stream-plain #EXTM3U thuần); không dùng sU vì sU trả payload mã hóa #ENC-AESGCM
            obj.optString("pU").takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            null
        }
    }

    fun extractFbCcccMp4(html: String): String? {
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        return Regex("""var\s+cccc\s*=\s*["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.getOrNull(1)
    }

    fun extractEmbedMasterM3u8(html: String): String? {
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        val templateMatch = Regex(
            """(https?://[^"'`\s]+/master\.m3u8\?storage=)\$\{[^}]+\}""",
            RegexOption.IGNORE_CASE
        ).find(unescaped)
        if (templateMatch != null) {
            return "${templateMatch.groupValues[1]}drive"
        }
        val dataAttr = Regex("""data-stream(?:-url)?=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.getOrNull(1)
            ?.takeIf { !HtmlStreamExtractor.isEncryptedEmbedHost(it) }
        if (!dataAttr.isNullOrBlank()) return dataAttr
        return extractFbCcccMp4(unescaped)?.takeIf { it.contains(".m3u8", ignoreCase = true) }
            ?: HtmlStreamExtractor.extractM3u8FromHtml(unescaped)
    }

    internal fun isLowResFbMp4Url(url: String): Boolean {
        if (url.isBlank()) return false
        val low = url.lowercase()
        if (!low.contains("fbcdn.net") && !low.contains(".mp4")) return false
        if (low.contains("tag=sve_sd") || low.contains(".sve_sd")) return true
        val bitrate = Regex("""[?&]bitrate=(\d+)""").find(low)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (bitrate != null && bitrate in 1L..749_999L) return true
        val efgRaw = Regex("""[?&]efg=([^&#]+)""").find(url)?.groupValues?.getOrNull(1)
        if (!efgRaw.isNullOrBlank()) {
            val efgDecoded = runCatching {
                val unescaped = java.net.URLDecoder.decode(efgRaw, "UTF-8")
                String(decodeBase64Compat(unescaped), Charsets.UTF_8).lowercase()
            }.getOrNull().orEmpty()
            if (efgDecoded.contains("sve_sd") ||
                Regex("""\.c3\.(?:360|480|640)\.""").containsMatchIn(efgDecoded) ||
                Regex("""\.\.(?:c3)\.(?:360|480|640)\.""").containsMatchIn(efgDecoded)
            ) {
                return true
            }
        }
        return false
    }

    internal fun matchRequestedButton(btns: List<WatchServerBtn>, btnName: String): WatchServerBtn? {
        if (btnName.isBlank() || btnName.equals("AUTO", ignoreCase = true)) return null
        val byName = btns.firstOrNull { it.name.equals(btnName, ignoreCase = true) }
        if (byName != null) return byName
        // Không cho phép req="LINK10" khớp nhầm vào name="LINK9", label="Link10" (abysscdn)
        val isGenericLinkKey = Regex("""^link\d+$""", RegexOption.IGNORE_CASE).matches(btnName)
        if (isGenericLinkKey) return null
        return btns.firstOrNull { it.label.equals(btnName, ignoreCase = true) }
    }

    suspend fun resolveStream(
        watchPageUrl: String,
        serverKey: String,
        refererBase: String = YAN_NOW_BASE,
        context: Context? = null,
        excludedStreamUrls: Set<String> = emptySet()
    ): StreamResult {
        if (watchPageUrl.isBlank()) return StreamResult()
        val normalizedWatchUrl = migrateLegacyDomainUrl(watchPageUrl)
        val cleanRefBase = migrateLegacyDomainUrl(refererBase).trimEnd('/')
        val btnName = serverKey.removePrefix("now:")
        val cacheKey = "now_stream_${normalizedWatchUrl}_$btnName"
        getCache<StreamResult>(cacheKey)?.let { cached ->
            if (cached.linkM3u8.isNotBlank() && !excludedStreamUrls.contains(cached.linkM3u8)) {
                return cached
            }
        }

        return try {
            val allBtns = watchButtonsCache.get(normalizedWatchUrl)?.takeIf { it.isNotEmpty() } ?: run {
                val watchHtml = YanHh3dNowSourceProvider.fetchPageHtml(normalizedWatchUrl, referer = "$cleanRefBase/", timeoutMs = 7500L)
                parseWatchButtons(watchHtml).sortedBy { serverPriorityScore(it) }.also { parsed ->
                    if (parsed.isNotEmpty()) {
                        watchButtonsCache.put(normalizedWatchUrl, parsed, WATCH_BTNS_CACHE_TTL_MS)
                    }
                }
            }
            val btns = allBtns.filterNot { isTrailerButton(it) }
                .sortedBy { serverPriorityScore(it) }
            if (btns.isEmpty()) return StreamResult(matchedExactServer = false)

            val exactBtn = matchRequestedButton(btns, btnName)
            if (exactBtn != null) {
                val exactRes = resolveDataSrc(exactBtn.dataSrc, normalizedWatchUrl, context = context)
                val out = exactRes.copy(matchedExactServer = true)
                if (out.linkM3u8.isNotBlank() && !excludedStreamUrls.contains(out.linkM3u8)) {
                    setCache(cacheKey, out, STREAM_CACHE_TTL_MS)
                } else if (out.linkM3u8.isBlank()) {
                    SourceHealthTracker.recordHostFailure(exactBtn.dataSrc)
                }
                return out
            }

            // Nút yêu cầu không tồn tại trên tập cũ này (hoặc AUTO):
            // 1. Thử các nút native lành mạnh (ưu tiên 4K/1080/1080+ trước, kế đến HD, rồi mới tới minus).
            // 2. Nếu nút trả về Facebook SD (sve_sd / 360p, <= 750 kbps), giữ tạm làm phương án cuối cùng
            //    và tiếp tục dò các nút độ phân giải cao hơn (ví dụ 1080+ 1920x1080) trước khi chấp nhận 360p.
            // 3. Không gắn matchedExactServer = true để tránh phạt oan server khỏe ở các tập khác.
            var firstEmbedFallback = ""
            var lowResFallback: StreamResult? = null
            for (alt in btns) {
                if (!isDirectNativeServer(alt) && !btnName.equals("AUTO", ignoreCase = true)) continue
                val altRes = resolveDataSrc(alt.dataSrc, normalizedWatchUrl, context = context)
                if (altRes.linkM3u8.isNotBlank()) {
                    if (excludedStreamUrls.contains(altRes.linkM3u8)) {
                        continue
                    }
                    val out = altRes.copy(
                        matchedExactServer = false,
                        resolvedServerLabel = alt.label.ifBlank { alt.name }
                    )
                    if (isLowResFbMp4Url(altRes.linkM3u8)) {
                        if (lowResFallback == null) lowResFallback = out
                        continue
                    }
                    if (btnName.equals("AUTO", ignoreCase = true)) {
                        setCache(cacheKey, out, STREAM_CACHE_TTL_MS)
                    }
                    return out
                }
                if (firstEmbedFallback.isBlank() && altRes.linkEmbed.isNotBlank()) {
                    firstEmbedFallback = altRes.linkEmbed
                }
                SourceHealthTracker.recordHostFailure(alt.dataSrc)
            }
            if (lowResFallback != null) {
                return lowResFallback
            }
            StreamResult(linkEmbed = firstEmbedFallback, linkM3u8 = "", matchedExactServer = false)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            com.hoathinh3d.donghua.core.AppDiagnostics.log("YanNow", "Stream err ($btnName): ${e.message}")
            StreamResult()
        }
    }

    suspend fun resolveDataSrc(
        dataSrc: String,
        refererUrl: String,
        context: Context? = null
    ): StreamResult {
        val low = dataSrc.lowercase()
        val pathLow = low.substringBefore('?').substringBefore('#')
        return when {
            pathLow.endsWith(".mp4") -> StreamResult(
                linkEmbed = dataSrc,
                linkM3u8 = dataSrc,
                headers = YanHh3dNowSourceProvider.buildStreamHeaders(dataSrc, refererUrl)
            )
            !isStreamRptHost(low) && pathLow.endsWith(".m3u8") && !HtmlStreamExtractor.isEncryptedEmbedHost(low) -> StreamResult(
                linkEmbed = dataSrc,
                linkM3u8 = dataSrc,
                headers = YanHh3dNowSourceProvider.buildStreamHeaders(dataSrc, refererUrl)
            )
            isStreamRptHost(low) && low.contains("play-fb") -> {
                val html = runCatching {
                    YanHh3dNowSourceProvider.fetchPageHtml(dataSrc, referer = refererUrl, timeoutMs = 6500L)
                }.getOrNull().orEmpty()
                val mp4 = extractFbCcccMp4(html).orEmpty()
                if (mp4.isNotBlank()) {
                    StreamResult(
                        linkEmbed = dataSrc,
                        linkM3u8 = mp4,
                        headers = YanHh3dNowSourceProvider.buildStreamHeaders(mp4, dataSrc)
                    )
                } else {
                    YanHh3dNowSourceProvider.resolveEmbedWithFallback(dataSrc, refererUrl, context, preloadedHtml = html)
                }
            }
            isStreamRptHost(low) || low.contains(".m3u8") -> {
                val body = runCatching {
                    YanHh3dNowSourceProvider.fetchPageHtml(dataSrc, referer = refererUrl, timeoutMs = 6500L)
                }.getOrNull().orEmpty()
                val directM3u8 = if (body.trimStart().startsWith("#EXTM3U")) {
                    dataSrc
                } else {
                    decodeStreamrptObf(body)
                        ?: extractFbCcccMp4(body)
                        ?: extractEmbedMasterM3u8(body).orEmpty()
                }
                if (directM3u8.isNotBlank()) {
                    StreamResult(
                        linkEmbed = dataSrc,
                        linkM3u8 = directM3u8,
                        headers = YanHh3dNowSourceProvider.buildStreamHeaders(directM3u8, dataSrc)
                    )
                } else {
                    YanHh3dNowSourceProvider.resolveEmbedWithFallback(dataSrc, refererUrl, context, preloadedHtml = body)
                }
            }
            else -> YanHh3dNowSourceProvider.resolveEmbedWithFallback(dataSrc, refererUrl, context)
        }
    }
}
