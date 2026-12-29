package com.hoathinh3d.donghua.data.source

import android.net.Uri
import com.hoathinh3d.donghua.core.HttpClientProvider
import java.net.URI

/**
 * Tiện ích thuần Kotlin trích xuất liên kết luồng trực tiếp (.m3u8) từ HTML/JS,
 * lọc tên miền quảng cáo/embed mã hóa và tạo khung <iframe> ẩn cho HeadlessWebViewSniffer.
 */
object HtmlStreamExtractor {

    private val AD_HOST_KEYWORDS = listOf(
        "doubleclick.net", "googlesyndication", "adservice", "popads", "popcash",
        "propellerads", "exoclick", "juicyads", "trafficjunky", "mgid.com",
        "adsterra", "hilltopads", "onclick", "bet88", "8xbet", "789bet", "kubet"
    )

    fun isAdHost(url: String): Boolean {
        if (url.isBlank()) return false
        val low = url.lowercase()
        val host = runCatching { Uri.parse(low).host.orEmpty() }.getOrDefault("")
        return AD_HOST_KEYWORDS.any { low.contains(it) || host.contains(it) }
    }

    fun isEncryptedEmbedHost(url: String): Boolean {
        if (url.isBlank()) return false
        val low = url.lowercase()
        return low.contains("streamfree.vip") ||
            low.contains("streamfreevip.vip") ||
            low.contains("abysscdn.com")
    }

    fun isM3u8StreamUrl(url: String): Boolean {
        if (url.isBlank()) return false
        // streamfree.vip /hls/... trả về container mã hóa #ENC-AESGCM, KHÔNG phải #EXTM3U thuần cho ExoPlayer
        if (isEncryptedEmbedHost(url)) return false
        val pathLow = url.substringBefore('?').substringBefore('#').lowercase()
        val queryLow = url.substringAfter('?', "").lowercase()
        if (queryLow.contains("url=")) return false
        return pathLow.endsWith(".m3u8") ||
            pathLow.endsWith(".m3u") ||
            pathLow.contains(".m3u8/") ||
            pathLow.contains("/stream-plain")
    }

    fun resolveBaseReferer(embedUrl: String, refererUrl: String?): String {
        if (!refererUrl.isNullOrBlank() && refererUrl.startsWith("http", ignoreCase = true)) {
            return refererUrl
        }
        if (embedUrl.contains("streamc.xyz", ignoreCase = true)) {
            return "https://phim.nguonc.com/"
        }
        if (embedUrl.contains("streamfree.vip", ignoreCase = true)) {
            return "https://yanhh3d.ee/"
        }
        return try {
            val u = URI(embedUrl)
            "${u.scheme}://${u.host}/"
        } catch (_: Exception) {
            "https://yanhh3d.ee/"
        }
    }

    fun buildIframeWrapperHtml(embedUrl: String): String {
        val safeSrc = embedUrl
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no" />
              <style>
                html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; overflow: hidden; }
                iframe { position: fixed; inset: 0; width: 100%; height: 100%; border: 0; background: #000; }
              </style>
            </head>
            <body>
              <iframe
                src="$safeSrc"
                referrerpolicy="unsafe-url"
                allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; fullscreen; web-share"
                allowfullscreen="true"
                webkitallowfullscreen="true"
                mozallowfullscreen="true">
              </iframe>
            </body>
            </html>
        """.trimIndent()
    }

    fun extractM3u8FromHtml(html: String): String? {
        if (html.isBlank()) return null
        val unescaped = html.replace("\\/", "/")
        return Regex("""(https?://[^"'\s\\<>]+\.m3u8[^"'\s\\<>]*)""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.groupValues[1] }
            .firstOrNull { !isAdHost(it) && !isEncryptedEmbedHost(it) }
    }

    fun buildEmbedHeaders(embedUrl: String, userAgent: String = HttpClientProvider.DEFAULT_UA): Map<String, String> {
        val origin = runCatching {
            val u = URI(embedUrl)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else "https://yanhh3d.you"
        }.getOrDefault("https://yanhh3d.you")
        return mapOf(
            "Referer" to "$origin/",
            "Origin" to origin,
            "User-Agent" to userAgent
        )
    }

    /**
     * Bóc tách trực tiếp `.m3u8` / `.mp4`, `subtitleUrl` và `thumb` storyboard từ HTML trang embed
     * hoặc bất kỳ iframe player chuẩn nào (JWPlayer, Video.js, HLS.js, playerOptions...).
     */
    fun extractStreamFromEmbedHtml(
        html: String,
        embedUrl: String,
        userAgent: String = HttpClientProvider.DEFAULT_UA
    ): VideoStream? {
        if (html.isBlank()) return null
        val trimmed = html.trimStart()
        val headers = buildEmbedHeaders(embedUrl, userAgent)

        if (trimmed.startsWith("#EXTM3U")) {
            return VideoStream(streamUrl = embedUrl, headers = headers)
        }

        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")

        val signedMaster = Regex("""signedMasterUrl\s*:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.getOrNull(1)?.trim()

        val constructedMaster = if (signedMaster.isNullOrBlank()) {
            val baseU = Regex("""const\s+baseUrl\s*=\s*["']([^"']+)["']""").find(unescaped)?.groupValues?.getOrNull(1)
            val hash = Regex("""const\s+videoHash\s*=\s*["']([^"']+)["']""").find(unescaped)?.groupValues?.getOrNull(1)
            if (!baseU.isNullOrBlank() && !hash.isNullOrBlank()) {
                "${baseU.trimEnd('/')}/stream/$hash/master.m3u8"
            } else null
        } else null

        val genericM3u8 = extractM3u8FromHtml(unescaped)
        val genericMp4 = Regex("""["'](https?://[^"'\s\\<>]+\.mp4(?:\?[^"'\s\\<>]*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.groupValues[1] }
            .firstOrNull { !isAdHost(it) }

        val resolvedUrl = signedMaster?.takeIf { it.isNotBlank() && !isAdHost(it) && !isEncryptedEmbedHost(it) }
            ?: constructedMaster?.takeIf { it.isNotBlank() && !isAdHost(it) && !isEncryptedEmbedHost(it) }
            ?: genericM3u8?.takeIf { it.isNotBlank() }
            ?: genericMp4?.takeIf { it.isNotBlank() }
            ?: return null

        val subBlock = Regex("""subtitles\s*:\s*\[([^\]]*)\]""", RegexOption.DOT_MATCHES_ALL)
            .find(unescaped)?.groupValues?.getOrNull(1).orEmpty()
        val subtitleUrl = Regex("""https?://[^"'\s\\<>]+\.(?:vtt|srt)(?:\?[^"'\s\\<>]*)?""", RegexOption.IGNORE_CASE)
            .find(subBlock)?.value
        val storyboardUrl = Regex("""thumb\s*:\s*["'](https?://[^"']+\.(?:vtt|jpg|webp)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.getOrNull(1)

        return VideoStream(
            streamUrl = resolvedUrl,
            headers = headers,
            subtitleUrl = subtitleUrl,
            storyboardUrl = storyboardUrl
        )
    }
}
