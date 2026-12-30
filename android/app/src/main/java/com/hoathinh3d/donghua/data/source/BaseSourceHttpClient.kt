package com.hoathinh3d.donghua.data.source

import com.hoathinh3d.donghua.core.AppCacheRegistry
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.core.BoundedLruCache
import com.hoathinh3d.donghua.core.HttpClientProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

class HttpStatusException(val code: Int, message: String) : IOException(message)

/**
 * Helper dùng chung CookieJar giới hạn host, OkHttpClient, Retry backoff và BoundedLruCache
 * cho các nguồn JSON/SSR (YanHH3D Now, KKPhim, NguonC, 500Phim), tránh lặp code và tránh rò rỉ RAM trên MiTV4.
 */
class BaseSourceHttpClient(
    private val tag: String,
    private val userAgent: String,
    @Volatile private var defaultReferer: String,
    private val defaultTimeoutMs: Long = 10_000L,
    cacheCapacity: Int = 48
) {
    fun updateDefaultReferer(referer: String) {
        if (referer.isNotBlank()) {
            defaultReferer = referer
        }
    }
    private val cookieLock = Any()
    private val cookieStore = object : LinkedHashMap<String, MutableList<Cookie>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableList<Cookie>>?): Boolean {
            return size > 64
        }
    }

    val cache = BoundedLruCache<String, Any>(cacheCapacity)

    init {
        AppCacheRegistry.register { clearAll ->
            if (clearAll) {
                cache.clear()
                synchronized(cookieLock) { cookieStore.clear() }
            } else {
                cache.trimToFraction(0.5f)
            }
        }
    }

    private fun hostCacheKey(host: String): String = host.lowercase(Locale.US)

    private val sessionCookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val hostKey = hostCacheKey(url.host)
            val now = System.currentTimeMillis()
            synchronized(cookieLock) {
                val list = cookieStore.getOrPut(hostKey) { mutableListOf() }
                list.removeAll { old ->
                    old.expiresAt <= now || cookies.any { nc -> nc.name == old.name && nc.domain == old.domain && nc.path == old.path }
                }
                list.addAll(cookies.filter { it.expiresAt > now })
                if (list.isEmpty()) cookieStore.remove(hostKey)
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val hostKey = hostCacheKey(url.host)
            val now = System.currentTimeMillis()
            synchronized(cookieLock) {
                val matched = ArrayList<Cookie>()
                val it = cookieStore.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    val list = entry.value
                    list.removeAll { c -> c.expiresAt <= now }
                    if (list.isEmpty()) {
                        it.remove()
                    } else if (entry.key == hostKey || hostKey.endsWith(".${entry.key}")) {
                        for (c in list) {
                            if (c.matches(url)) matched.add(c)
                        }
                    }
                }
                return matched
            }
        }
    }

    val client: OkHttpClient by lazy {
        HttpClientProvider.okHttpClient.newBuilder()
            .cookieJar(sessionCookieJar)
            .connectTimeout(defaultTimeoutMs.coerceAtMost(10_000L), TimeUnit.MILLISECONDS)
            .readTimeout(defaultTimeoutMs + 2_000L, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(defaultTimeoutMs + 5_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> getCached(key: String): T? = cache.get(key) as? T

    fun setCached(key: String, value: Any, ttlMs: Long) {
        cache.put(key, value, ttlMs)
    }

    fun removeCached(key: String) {
        cache.remove(key)
    }

    suspend fun getWithRetry(
        url: String,
        referer: String = defaultReferer,
        accept: String = "application/json, text/html, */*;q=0.8",
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
        maxAttempts: Int = 3
    ): String = getWithHeadersAndRetry(
        url = url,
        referer = referer,
        accept = accept,
        extraHeaders = extraHeaders,
        timeoutMs = timeoutMs,
        maxAttempts = maxAttempts
    ).body

    suspend fun getWithHeadersAndRetry(
        url: String,
        referer: String = defaultReferer,
        accept: String = "application/json, text/html, */*;q=0.8",
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
        maxAttempts: Int = 3
    ): HttpClientProvider.HttpResponseData = withContext(Dispatchers.IO) {
        val activeClient = if (timeoutMs == defaultTimeoutMs) {
            client
        } else {
            client.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs + 3_000L, TimeUnit.MILLISECONDS)
                .build()
        }

        var lastError: Throwable? = null
        var triedDohRefresh = false
        for (attempt in 1..maxAttempts) {
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Accept", accept)
                    .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
                    .header("Referer", referer)
                for ((k, v) in extraHeaders) {
                    if (v.isNotBlank()) reqBuilder.header(k, v)
                }
                activeClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw HttpStatusException(resp.code, "HTTP ${resp.code} for $url")
                    }
                    val contentType = resp.header("Content-Type")?.lowercase(Locale.US).orEmpty()
                    if (contentType.startsWith("video/") ||
                        contentType.startsWith("audio/") ||
                        contentType.startsWith("image/") ||
                        contentType.contains("application/octet-stream")
                    ) {
                        throw IOException("Unsupported binary Content-Type ($contentType) for $url")
                    }
                    val maxBytes = if (com.hoathinh3d.donghua.player.HlsCacheProvider.isUltraLowRamProfile) {
                        4 * 1024 * 1024
                    } else {
                        8 * 1024 * 1024
                    }
                    val bodyStr = resp.body?.let { body ->
                        val declaredLen = body.contentLength()
                        if (declaredLen > maxBytes.toLong()) {
                            throw IOException("Response too large ($declaredLen bytes) for $url")
                        }
                        val source = body.source()
                        val baos = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = source.read(buf, 0, buf.size)
                            if (n == -1) break
                            total += n
                            if (total > maxBytes) {
                                throw IOException("Response exceeded $maxBytes bytes for $url")
                            }
                            baos.write(buf, 0, n)
                        }
                        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                        String(baos.toByteArray(), charset)
                    }.orEmpty()
                    val respHeaders = LinkedHashMap<String, String>()
                    for (name in resp.headers.names()) {
                        respHeaders[name.lowercase()] = resp.header(name) ?: ""
                    }
                    return@withContext HttpClientProvider.HttpResponseData(resp.code, bodyStr, respHeaders)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                val nonRetryable = (t as? HttpStatusException)?.code in setOf(400, 401, 403, 404, 405, 410, 422, 451)
                if (attempt >= maxAttempts || nonRetryable) break
                val isNetworkOrTls = t is java.net.ConnectException ||
                    t is java.net.SocketTimeoutException ||
                    t is java.net.UnknownHostException ||
                    t is javax.net.ssl.SSLException
                if (isNetworkOrTls && !triedDohRefresh) {
                    triedDohRefresh = true
                    runCatching {
                        val host = java.net.URI(url).host
                        if (!host.isNullOrBlank()) HttpClientProvider.refreshDnsViaDoh(host)
                    }
                }
                delay(250L * attempt)
            }
        }
        val msg = lastError?.message.orEmpty().take(80)
        AppDiagnostics.log(tag, "HTTP thất bại ($url): $msg")
        throw lastError ?: IOException("Failed $url")
    }
}
