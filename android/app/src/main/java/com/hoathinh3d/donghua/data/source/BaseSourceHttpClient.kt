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
import java.util.concurrent.TimeUnit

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

    private fun rootDomainKey(host: String): String {
        val parts = host.lowercase().split('.').filter { it.isNotBlank() }
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else host.lowercase()
    }

    private val sessionCookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val hostKey = rootDomainKey(url.host)
            val now = System.currentTimeMillis()
            synchronized(cookieLock) {
                val list = cookieStore.getOrPut(hostKey) { mutableListOf() }
                list.removeAll { old ->
                    old.expiresAt <= now || cookies.any { nc -> nc.name == old.name }
                }
                list.addAll(cookies.filter { it.expiresAt > now })
                if (list.isEmpty()) cookieStore.remove(hostKey)
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val hostKey = rootDomainKey(url.host)
            val now = System.currentTimeMillis()
            synchronized(cookieLock) {
                val list = cookieStore[hostKey] ?: return emptyList()
                list.removeAll { it.expiresAt <= now }
                if (list.isEmpty()) {
                    cookieStore.remove(hostKey)
                    return emptyList()
                }
                return list.toList()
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
                    if (resp.code == 404) {
                        throw IOException("HTTP 404 for $url")
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code} for $url")
                    }
                    val bodyStr = resp.body?.string().orEmpty()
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
                val isNotFound = t.message?.contains("404") == true
                if (attempt >= maxAttempts || isNotFound) break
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
