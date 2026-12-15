package com.hoathinh3d.donghua.core

import android.content.Context
import com.hoathinh3d.donghua.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object AppDiagnostics {
    private const val MAX_ENTRIES = 50
    private val entries = ArrayDeque<String>(MAX_ENTRIES)

    @Synchronized
    fun log(tag: String, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        if (entries.size >= MAX_ENTRIES) {
            entries.removeFirst()
        }
        entries.addLast("[$ts][$tag] $message")
    }

    @Synchronized
    fun dump(): String = if (entries.isEmpty()) {
        "Chưa có sự kiện lỗi hay chẩn đoán nào được ghi nhận."
    } else {
        entries.joinToString("\n")
    }

    @Synchronized
    fun count(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
    }
}

object HttpClientProvider {
    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13; TV Box) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    @Volatile
    private var maxConcurrentRequests = 48

    @Volatile
    private var maxConcurrentPerHost = 12

    @Volatile
    private var maxIdlePoolConnections = 12

    @Volatile
    private var httpCacheDir: File? = null

    @Volatile
    private var httpCacheMaxBytes: Long = 16L * 1024L * 1024L

    fun configureNetworkProfile(isLowRam: Boolean, isUltraLowRam: Boolean) {
        when {
            isUltraLowRam -> {
                maxConcurrentRequests = 12
                maxConcurrentPerHost = 4
                maxIdlePoolConnections = 4
                httpCacheMaxBytes = 8L * 1024L * 1024L
            }
            isLowRam -> {
                maxConcurrentRequests = 20
                maxConcurrentPerHost = 6
                maxIdlePoolConnections = 6
                httpCacheMaxBytes = 12L * 1024L * 1024L
            }
            else -> {
                maxConcurrentRequests = 48
                maxConcurrentPerHost = 12
                maxIdlePoolConnections = 12
                httpCacheMaxBytes = 20L * 1024L * 1024L
            }
        }
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext
        val isLow = DeviceProfileResolver.isLowRamDevice(appCtx)
        val isUltra = DeviceProfileResolver.isUltraLowRamDevice(appCtx)
        configureNetworkProfile(isLow, isUltra)
        httpCacheDir = File(appCtx.cacheDir, "http_cache")
        runCatching {
            appCtx.resources.openRawResource(R.raw.modern_roots).use { stream ->
                CompatTls.setExtraRootsPem(stream)
            }
        }.onFailure { err ->
            AppDiagnostics.log("TLS", "Không nạp được modern_roots: ${err.message}")
        }
    }

    private val dnsCache = BoundedLruCache<String, List<InetAddress>>(128)
    private val dohRefreshCooldown = BoundedLruCache<String, Long>(128)
    private val dnsHostLocks = ConcurrentHashMap<String, Any>()

    init {
        AppCacheRegistry.register { clearAll ->
            if (clearAll) {
                dnsCache.clear()
                dohRefreshCooldown.clear()
                dnsHostLocks.clear()
            } else {
                dnsCache.trimToFraction(0.5f)
                dohRefreshCooldown.trimToFraction(0.5f)
            }
        }
    }

    private val dohBootstrapDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return when (hostname.lowercase(Locale.US)) {
                "cloudflare-dns.com" -> listOf(
                    InetAddress.getByAddress(hostname, byteArrayOf(1, 1, 1, 1)),
                    InetAddress.getByAddress(hostname, byteArrayOf(1, 0, 0, 1))
                )
                "dns.google" -> listOf(
                    InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8)),
                    InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 4, 4))
                )
                else -> Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    private val dohClient: OkHttpClient by lazy {
        CompatTls.applyCompat(
            OkHttpClient.Builder()
                .dns(dohBootstrapDns)
                .connectTimeout(3500, TimeUnit.MILLISECONDS)
                .readTimeout(3500, TimeUnit.MILLISECONDS)
                .callTimeout(4500, TimeUnit.MILLISECONDS)
        ).build()
    }

    internal fun isNumericIpLiteral(hostname: String): Boolean {
        val clean = hostname.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return false
        if (clean.contains(':')) {
            return clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }
        val parts = clean.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            val v = part.toIntOrNull() ?: return false
            v in 0..255
        }
    }

    internal fun isSinkholedOrInvalid(hostname: String, addresses: List<InetAddress>): Boolean {
        val low = hostname.trim().lowercase(Locale.US)
        if (low == "localhost" || low == "127.0.0.1" || low == "::1" || isNumericIpLiteral(low)) return false
        return addresses.isEmpty() || addresses.all { addr ->
            val raw = addr.address
            val isCgnat = raw.size == 4 && (raw[0].toInt() and 0xFF) == 100 && (raw[1].toInt() and 0xC0) == 64
            addr.isLoopbackAddress ||
                addr.isAnyLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isLinkLocalAddress ||
                addr.isMulticastAddress ||
                isCgnat
        }
    }

    fun parseDohAnswersJson(hostname: String, jsonText: String): List<InetAddress> {
        return try {
            val obj = JSONObject(jsonText)
            val ans = obj.optJSONArray("Answer") ?: return emptyList()
            val list = ArrayList<InetAddress>()
            for (i in 0 until ans.length()) {
                val rec = ans.optJSONObject(i) ?: continue
                if (rec.optInt("type", -1) != 1) continue
                val ipStr = rec.optString("data").trim()
                val parts = ipStr.split('.')
                if (parts.size != 4) continue
                val bytes = ByteArray(4)
                var valid = true
                for (j in 0 until 4) {
                    val v = parts[j].toIntOrNull()
                    if (v == null || v !in 0..255) {
                        valid = false
                        break
                    }
                    bytes[j] = v.toByte()
                }
                if (valid) {
                    val addr = InetAddress.getByAddress(hostname, bytes)
                    if (!addr.isLoopbackAddress && !addr.isAnyLocalAddress) {
                        list.add(addr)
                    }
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun resolveViaDoh(hostname: String): List<InetAddress> {
        val encoded = java.net.URLEncoder.encode(hostname, "UTF-8")
        val endpoints = listOf(
            "https://cloudflare-dns.com/dns-query?name=$encoded&type=A",
            "https://dns.google/resolve?name=$encoded&type=A"
        )
        for (url in endpoints) {
            val resolved = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .header("User-Agent", DEFAULT_UA)
                    .build()
                dohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) emptyList()
                    else parseDohAnswersJson(hostname, resp.body?.string().orEmpty())
                }
            }.getOrDefault(emptyList())
            if (resolved.isNotEmpty()) {
                AppDiagnostics.log("DoH", "Vượt chặn DNS cho $hostname → ${resolved.first().hostAddress}")
                return resolved
            }
        }
        return emptyList()
    }

    private val cachedDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val hostKey = hostname.trim().lowercase(Locale.US)
            if (isNumericIpLiteral(hostKey)) {
                return Dns.SYSTEM.lookup(hostname)
            }
            val now = System.currentTimeMillis()
            dnsCache.get(hostKey, now)?.takeIf { it.isNotEmpty() }?.let { return it }

            val hostLock = dnsHostLocks.getOrPut(hostKey) { Any() }
            synchronized(hostLock) {
                val nowLocked = System.currentTimeMillis()
                dnsCache.get(hostKey, nowLocked)?.takeIf { it.isNotEmpty() }?.let { return it }

                val sysResolved = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
                val resolved = if (sysResolved != null && !isSinkholedOrInvalid(hostKey, sysResolved)) {
                    sysResolved
                } else {
                    val doh = resolveViaDoh(hostname)
                    if (doh.isNotEmpty()) {
                        doh
                    } else {
                        sysResolved?.takeIf { it.isNotEmpty() }
                            ?: throw UnknownHostException("Unable to resolve $hostname via System DNS or DoH")
                    }
                }
                if (resolved.isNotEmpty()) {
                    dnsCache.put(hostKey, resolved, ttlMs = 5 * 60_000L, nowMs = nowLocked)
                }
                return resolved
            }
        }
    }

    internal val dohFirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (isNumericIpLiteral(hostname)) return Dns.SYSTEM.lookup(hostname)
            val doh = resolveViaDoh(hostname)
            if (doh.isNotEmpty()) return doh
            return cachedDns.lookup(hostname)
        }
    }

    /**
     * Khi kết nối TCP/TLS qua IP của System DNS thất bại (ví dụ ISP trả về IP sinkhole công cộng
     * hoặc drop gói), xóa cache DNS cũ của host và ép phân giải lại qua DoH (cooldown 60s/host).
     */
    fun refreshDnsViaDoh(hostname: String): Boolean {
        val clean = hostname.trim()
        val hostKey = clean.lowercase(Locale.US)
        if (clean.isBlank() || hostKey == "localhost" || isNumericIpLiteral(hostKey)) return false
        val now = System.currentTimeMillis()
        val lastTried = dohRefreshCooldown.get(hostKey, now)
        if (lastTried != null && now - lastTried < 60_000L) return false
        val hostLock = dnsHostLocks.getOrPut(hostKey) { Any() }
        return synchronized(hostLock) {
            val nowLocked = System.currentTimeMillis()
            val retryLast = dohRefreshCooldown.get(hostKey, nowLocked)
            if (retryLast != null && nowLocked - retryLast < 60_000L) return false
            dohRefreshCooldown.put(hostKey, nowLocked, ttlMs = 60_000L, nowMs = nowLocked)
            val doh = resolveViaDoh(clean)
            if (doh.isNotEmpty()) {
                dnsCache.put(hostKey, doh, ttlMs = 5 * 60_000L, nowMs = nowLocked)
                true
            } else {
                false
            }
        }
    }

    @Volatile
    private var okHttpInitialized = false

    val okHttpClient: OkHttpClient by lazy {
        okHttpInitialized = true
        val dispatcher = Dispatcher().apply {
            maxRequests = maxConcurrentRequests
            maxRequestsPerHost = maxConcurrentPerHost
        }
        val builder = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(maxIdlePoolConnections, 3, TimeUnit.MINUTES))
            .dispatcher(dispatcher)
            .dns(cachedDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
        httpCacheDir?.let { dir ->
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                builder.cache(Cache(dir, httpCacheMaxBytes))
            }
        }
        CompatTls.applyCompat(builder).build()
    }

    /**
     * Xóa toàn bộ HTTP disk cache của OkHttp (`cacheDir/http_cache`) an toàn trên luồng IO.
     */
    fun clearHttpDiskCache() {
        if (okHttpInitialized) {
            runCatching { okHttpClient.cache?.evictAll() }
            return
        }
        httpCacheDir?.let { dir ->
            if (dir.exists()) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    private val bytesDownloadClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private const val MAX_TEXT_BODY_BYTES = 8 * 1024 * 1024

    data class HttpResponseData(
        val code: Int,
        val body: String,
        val headers: Map<String, String>,
        val finalUrl: String = ""
    )

    suspend fun getTextWithHeaders(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 8000L
    ): HttpResponseData = withContext(Dispatchers.IO) {
        val client = if (timeoutMs == 8000L) {
            okHttpClient
        } else {
            okHttpClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs + 2500L, TimeUnit.MILLISECONDS)
                .build()
        }

        suspend fun executeOnce(): HttpResponseData {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", DEFAULT_UA)
            for ((k, v) in headers) {
                reqBuilder.header(k, v)
            }
            return client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} for $url")
                }
                val body = resp.body
                val cType = body?.contentType()
                val mediaType = cType?.type?.lowercase().orEmpty()
                val bodyStr = if (body == null || mediaType == "video" || mediaType == "audio" || mediaType == "image") {
                    ""
                } else {
                    val buf = ByteArray(8192)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    body.byteStream().use { input ->
                        while (total < MAX_TEXT_BODY_BYTES) {
                            val n = input.read(buf, 0, minOf(buf.size, MAX_TEXT_BODY_BYTES - total))
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                    }
                    val charset = cType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                    out.toString(charset.name())
                }
                val respHeaders = LinkedHashMap<String, String>()
                for (name in resp.headers.names()) {
                    respHeaders[name.lowercase()] = resp.header(name) ?: ""
                }
                HttpResponseData(resp.code, bodyStr, respHeaders, resp.request.url.toString())
            }
        }

        try {
            executeOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")
            val isNetworkErr = e is UnknownHostException ||
                e is java.net.ConnectException ||
                e is java.net.SocketTimeoutException ||
                e is javax.net.ssl.SSLException
            if (isNetworkErr && host.isNotBlank() && refreshDnsViaDoh(host)) {
                runCatching { return@withContext executeOnce() }
            }
            AppDiagnostics.log("HTTP", "${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)} ($url)")
            throw e
        }
    }

    suspend fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 8000L
    ): String = getTextWithHeaders(url, headers, timeoutMs).body

    suspend fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 10000L
    ): ByteArray = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_UA)
        for ((k, v) in headers) {
            reqBuilder.header(k, v)
        }
        val client = when (timeoutMs) {
            10000L, 12000L -> bytesDownloadClient
            else -> okHttpClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs + 5000L, TimeUnit.MILLISECONDS)
                .build()
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    /**
     * Tải luồng nhị phân trực tiếp ra đĩa (không giữ cả mảng byte trên Heap) kèm tùy chọn kiểm tra/cắt header ảnh ngụy trang MPEG-TS.
     */
    suspend fun streamToFile(
        url: String,
        outFile: File,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 12000L,
        stripHeaderOffset: ((head: ByteArray, length: Int) -> Int)? = null
    ): Long = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_UA)
        for ((k, v) in headers) {
            if (v.isNotBlank()) reqBuilder.header(k, v)
        }
        val client = when (timeoutMs) {
            10000L, 12000L -> bytesDownloadClient
            else -> okHttpClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs + 5000L, TimeUnit.MILLISECONDS)
                .build()
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("Empty response body")
            var written = 0L
            body.byteStream().use { input ->
                outFile.outputStream().use { output ->
                    if (stripHeaderOffset != null) {
                        val headBuf = ByteArray(8192)
                        var headLen = 0
                        while (headLen < headBuf.size) {
                            val n = input.read(headBuf, headLen, headBuf.size - headLen)
                            if (n <= 0) break
                            headLen += n
                        }
                        val offset = stripHeaderOffset(headBuf, headLen).coerceIn(0, headLen)
                        val remain = headLen - offset
                        if (remain > 0) {
                            output.write(headBuf, offset, remain)
                            written += remain
                        }
                    }
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        written += n
                    }
                }
            }
            written
        }
    }

    suspend fun measureLatencyMs(url: String): Int = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        try {
            val client = okHttpClient.newBuilder()
                .connectTimeout(3500, TimeUnit.MILLISECONDS)
                .readTimeout(3500, TimeUnit.MILLISECONDS)
                .callTimeout(4500, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", DEFAULT_UA)
                .build()
            client.newCall(req).execute().use {
                val elapsed = ((System.nanoTime() - start) / 1_000_000L).toInt()
                elapsed.coerceAtLeast(8)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            try {
                val getStart = System.nanoTime()
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", DEFAULT_UA)
                    .build()
                okHttpClient.newBuilder()
                    .connectTimeout(3500, TimeUnit.MILLISECONDS)
                    .readTimeout(3500, TimeUnit.MILLISECONDS)
                    .callTimeout(4500, TimeUnit.MILLISECONDS)
                    .build()
                    .newCall(req).execute().use {
                        ((System.nanoTime() - getStart) / 1_000_000L).toInt().coerceAtLeast(10)
                    }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                -1
            }
        }
    }
}
