package com.hoathinh3d.donghua.player

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.hoathinh3d.donghua.core.HttpClientProvider
import com.hoathinh3d.donghua.data.source.HtmlStreamExtractor
import com.hoathinh3d.donghua.data.source.VideoStream
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.net.URI
import kotlin.coroutines.resume

/**
 * HeadlessWebViewSniffer sử dụng WebView ẩn + shouldInterceptRequest để bắt các link
 * .m3u8 / .mp4 được tạo động bởi JavaScript và trích xuất chuẩn HTTP Headers
 * (Referer, Origin, User-Agent, Cookie) tránh lỗi 403 Forbidden khi truyền sang ExoPlayer.
 */
object HeadlessWebViewSniffer {

    private val sniffMutex = Mutex()

    fun buildStreamHeaders(
        targetUrl: String,
        refererUrl: String? = null,
        requestHeaders: Map<String, String>? = null
    ): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        val existingReferer = requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value?.takeIf { it.startsWith("http", ignoreCase = true) }
        val resolvedReferer = existingReferer
            ?: refererUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: runCatching {
                val u = URI(targetUrl)
                "${u.scheme}://${u.host}/"
            }.getOrDefault("")
        if (resolvedReferer.isNotBlank()) {
            headers["Referer"] = resolvedReferer
            runCatching {
                val u = URI(resolvedReferer)
                if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) {
                    headers["Origin"] = "${u.scheme}://${u.host}"
                }
            }
        }
        val existingUa = requestHeaders?.entries
            ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
        headers["User-Agent"] = existingUa ?: HttpClientProvider.DEFAULT_UA
        val existingCookie = requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: runCatching { CookieManager.getInstance().getCookie(targetUrl) }
                .getOrNull()?.takeIf { it.isNotBlank() }
        if (!existingCookie.isNullOrBlank()) {
            headers["Cookie"] = existingCookie
        }
        return headers
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffVideoStream(
        context: Context,
        embedUrl: String,
        refererUrl: String? = null,
        adBlock: Boolean = true,
        timeoutMs: Long = 5500L
    ): VideoStream? = sniffMutex.withLock {
        suspendCancellableCoroutine { cont ->
            val baseReferer = HtmlStreamExtractor.resolveBaseReferer(embedUrl, refererUrl)
            val normalizedEmbed = embedUrl.trim()
            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                if (!cont.isActive) return@post
                var settled = false
                var wv: WebView? = null
                var timeoutRunnable: Runnable? = null

                fun finish(result: VideoStream?) {
                    if (settled) return
                    settled = true
                    timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    wv?.let { webView ->
                        mainHandler.removeCallbacksAndMessages(webView)
                        runCatching {
                            webView.stopLoading()
                            webView.loadUrl("about:blank")
                            webView.clearHistory()
                            webView.clearCache(true)
                            webView.removeAllViews()
                            webView.destroy()
                        }
                    }
                    if (cont.isActive) cont.resume(result)
                }

                runCatching {
                    val createdWv = WebView(context.applicationContext).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.loadsImagesAutomatically = false
                        settings.blockNetworkImage = true
                        settings.userAgentString = HttpClientProvider.DEFAULT_UA
                    }
                    wv = createdWv
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(createdWv, true)

                    createdWv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val u = request?.url?.toString().orEmpty()
                            if (u.isBlank()) return super.shouldInterceptRequest(view, request)
                            if (adBlock && HtmlStreamExtractor.isAdHost(u)) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            val pathLow = u.substringBefore('?').substringBefore('#').lowercase()
                            val queryLow = u.substringAfter('?', "").lowercase()
                            val isPlayerWrapper = u.equals(normalizedEmbed, ignoreCase = true) ||
                                queryLow.contains("url=")
                            val isDirectMedia = !isPlayerWrapper &&
                                !HtmlStreamExtractor.isAdHost(u) &&
                                !HtmlStreamExtractor.isEncryptedEmbedHost(u) && (
                                HtmlStreamExtractor.isM3u8StreamUrl(u) ||
                                    pathLow.contains("/stream-plain") ||
                                    pathLow.endsWith("/master.m3u8") ||
                                    pathLow.endsWith(".mp4")
                                )
                            if (isDirectMedia) {
                                val hdrs = buildStreamHeaders(
                                    targetUrl = u,
                                    refererUrl = baseReferer,
                                    requestHeaders = request?.requestHeaders
                                )
                                val stream = VideoStream(streamUrl = u, headers = hdrs)
                                mainHandler.post { finish(stream) }
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            if (pathLow.endsWith(".png") || pathLow.endsWith(".jpg") || pathLow.endsWith(".jpeg") ||
                                pathLow.endsWith(".webp") || pathLow.endsWith(".gif") || pathLow.woff2OrFont()
                            ) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            return super.shouldInterceptRequest(view, request)
                        }
                    }

                    timeoutRunnable = Runnable { finish(null) }.also {
                        mainHandler.postDelayed(it, timeoutMs)
                    }

                    cont.invokeOnCancellation {
                        mainHandler.post { finish(null) }
                    }

                    val html = HtmlStreamExtractor.buildIframeWrapperHtml(PlayerUtils.appendAutoplayParam(embedUrl))
                    createdWv.loadDataWithBaseURL(baseReferer, html, "text/html", "UTF-8", null)
                }.onFailure {
                    finish(null)
                }
            }
        }
    }

    private fun String.woff2OrFont(): Boolean =
        endsWith(".woff2") || endsWith(".woff") || endsWith(".ttf")
}
