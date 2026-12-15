package com.hoathinh3d.donghua.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import androidx.core.content.FileProvider
import com.hoathinh3d.donghua.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val changelog: String = "",
    val sha256: String = "",
    val fallbackApkUrl: String = "",
    val apkSizeBytes: Long = 0L,
    val sourceDomains: Map<String, String> = emptyMap(),
    val domainAliases: Map<String, String> = emptyMap()
)

data class RemoteSyncResult(
    val ok: Boolean,
    val sourcesChanged: Boolean = false,
    val domainsCount: Int = 0,
    val errorReason: String? = null
)

sealed class ApkDownloadResult {
    data class Success(val file: File, val sourceUrl: String) : ApkDownloadResult()
    data class Failure(
        val userMessage: String,
        val technicalDetail: String,
        val fallbackBrowserUrl: String
    ) : ApkDownloadResult()
}

sealed class UpdateCheckResult {
    data class Available(val manifest: UpdateManifest) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class NotConfigured(val reason: String) : UpdateCheckResult()
    data class Error(val reason: String) : UpdateCheckResult()
}

object AppUpdateChecker {

    const val OFFICIAL_GITHUB_REPO = "long-1285/Hoathinh3D"
    const val DEFAULT_MANIFEST_URL =
        "https://raw.githubusercontent.com/$OFFICIAL_GITHUB_REPO/main/version.json"
    const val GITHUB_RELEASES_LATEST_URL =
        "https://api.github.com/repos/$OFFICIAL_GITHUB_REPO/releases/latest"

    fun resolveEffectiveManifestUrl(rawUrl: String?): String =
        rawUrl?.trim().orEmpty().ifBlank { DEFAULT_MANIFEST_URL }

    fun withCacheBuster(url: String, nowMs: Long = System.currentTimeMillis()): String {
        val trimmed = url.trim()
        if (!trimmed.contains("raw.githubusercontent.com", ignoreCase = true)) {
            return trimmed
        }
        val sep = if (trimmed.contains('?')) '&' else '?'
        return "$trimmed${sep}t=$nowMs"
    }

    fun isNewerVersion(
        remoteCode: Int,
        remoteName: String,
        currentCode: Int = BuildConfig.VERSION_CODE,
        currentName: String = BuildConfig.VERSION_NAME
    ): Boolean {
        if (remoteCode > currentCode) return true
        if (remoteCode in 1 until currentCode) return false
        return compareSemVer(remoteName, currentName) > 0
    }

    fun compareSemVer(a: String, b: String): Int {
        val cleanA = a.replace(Regex("""-v\d+$""", RegexOption.IGNORE_CASE), "")
        val cleanB = b.replace(Regex("""-v\d+$""", RegexOption.IGNORE_CASE), "")
        val numsA = Regex("""\d+""").findAll(cleanA).mapNotNull { it.value.toIntOrNull() }.toList()
        val numsB = Regex("""\d+""").findAll(cleanB).mapNotNull { it.value.toIntOrNull() }.toList()
        val maxLen = maxOf(numsA.size, numsB.size)
        for (i in 0 until maxLen) {
            val va = numsA.getOrElse(i) { 0 }
            val vb = numsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    fun normalizeSha256(raw: String?): String {
        val cleaned = raw.orEmpty()
            .trim()
            .removePrefix("sha256:")
            .removePrefix("SHA256:")
            .lowercase()
        return if (Regex("^[0-9a-f]{64}$").matches(cleaned)) cleaned else ""
    }

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String?, requireHash: Boolean = false): Boolean {
        val normalized = normalizeSha256(expectedHex)
        if (normalized.isEmpty()) return !requireHash
        return runCatching {
            file.exists() && computeSha256(file).equals(normalized, ignoreCase = true)
        }.getOrDefault(false)
    }

    fun isValidApkArchive(file: File): Boolean {
        if (!file.exists() || file.length() <= 100_000L) return false
        return runCatching {
            file.inputStream().use { input ->
                val b0 = input.read()
                val b1 = input.read()
                b0 == 0x50 && b1 == 0x4B // 'P''K' ZIP/APK magic header
            }
        }.getOrDefault(false)
    }

    fun parseManifestJson(jsonText: String): UpdateManifest? {
        return try {
            val obj = JSONObject(jsonText.trim())
            val explicitSha = normalizeSha256(
                obj.optString("sha256")
                    .ifBlank { obj.optString("apkSha256") }
                    .ifBlank { obj.optString("hash") }
            )
            // Hỗ trợ định dạng JSON chuẩn (`version.json`): {versionCode, versionName, apkUrl, fallbackApkUrl, apkSizeBytes, changelog, sha256}
            val directApk = obj.optString("apkUrl").trim()
                .ifBlank { obj.optString("downloadUrl").trim() }
                .ifBlank { obj.optString("url").trim() }
            val fallbackApk = obj.optString("fallbackApkUrl").trim()
            val apkSize = obj.optLong("apkSizeBytes", 0L).coerceAtLeast(0L)
            if (directApk.startsWith("http", ignoreCase = true)) {
                val code = obj.optInt("versionCode", 0)
                val name = obj.optString("versionName")
                    .ifBlank { obj.optString("version") }
                    .ifBlank { if (code > 0) "build $code" else "" }
                val log = obj.optString("changelog").ifBlank { obj.optString("notes") }
                val remoteCfg = RemoteSourceConfig.parseConfigFromJson(jsonText)
                if (code > 0 || name.isNotBlank()) {
                    return UpdateManifest(
                        versionCode = code,
                        versionName = name,
                        apkUrl = directApk,
                        changelog = log.trim(),
                        sha256 = explicitSha,
                        fallbackApkUrl = fallbackApk,
                        apkSizeBytes = apkSize,
                        sourceDomains = remoteCfg.sourceDomains,
                        domainAliases = remoteCfg.domainAliases
                    )
                }
            }
            // Hỗ trợ GitHub Releases API JSON: {tag_name, body, assets:[{browser_download_url, size}]}
            val tag = obj.optString("tag_name").trim().removePrefix("v").removePrefix("V")
            val assets = obj.optJSONArray("assets")
            var ghApkUrl = ""
            var ghApkSize = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val item = assets.optJSONObject(i) ?: continue
                    val dl = item.optString("browser_download_url").trim()
                    if (dl.endsWith(".apk", ignoreCase = true)) {
                        ghApkUrl = dl
                        ghApkSize = item.optLong("size", 0L).coerceAtLeast(0L)
                        if (item.optString("name").equals("HoatHinh3d.apk", ignoreCase = true)) {
                            break
                        }
                    }
                }
            }
            if (ghApkUrl.isNotBlank() && tag.isNotBlank()) {
                val body = obj.optString("body").trim()
                val bodyCode = Regex("""(?:versionCode|build)\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
                    .find(body)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
                    ?: tag.toIntOrNull()
                    ?: 0
                val bodySha = explicitSha.ifBlank {
                    val m = Regex("""sha-?256\s*[:=]\s*([0-9a-fA-F]{64})""", RegexOption.IGNORE_CASE).find(body)
                    normalizeSha256(m?.groupValues?.getOrNull(1))
                }
                return UpdateManifest(bodyCode, tag, ghApkUrl, body, bodySha, "", ghApkSize)
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchAndParseManifest(url: String): UpdateManifest {
        val headers = mapOf(
            "Accept" to "application/json",
            "Cache-Control" to "no-cache",
            "Pragma" to "no-cache"
        )
        val body = HttpClientProvider.getText(
            withCacheBuster(url),
            headers,
            timeoutMs = 9000L
        )
        return parseManifestJson(body)
            ?: throw IllegalStateException("Phản hồi cập nhật không đúng định dạng JSON.")
    }

    suspend fun checkForUpdate(manifestUrl: String = DEFAULT_MANIFEST_URL): UpdateCheckResult {
        val cleanUrl = resolveEffectiveManifestUrl(manifestUrl)
        if (cleanUrl.substringBefore('?').endsWith(".apk", ignoreCase = true)) {
            return UpdateCheckResult.Available(
                UpdateManifest(
                    versionCode = BuildConfig.VERSION_CODE + 1,
                    versionName = "Mới nhất",
                    apkUrl = cleanUrl,
                    changelog = "Gói APK trực tiếp từ liên kết đã cấu hình."
                )
            )
        }
        return try {
            val parsed = try {
                fetchAndParseManifest(cleanUrl)
            } catch (primaryErr: Throwable) {
                if (primaryErr is kotlinx.coroutines.CancellationException) throw primaryErr
                if (cleanUrl.equals(DEFAULT_MANIFEST_URL, ignoreCase = true)) {
                    AppDiagnostics.log(
                        "Update",
                        "Fallback sang GitHub Releases API sau lỗi version.json: ${primaryErr.message}"
                    )
                    fetchAndParseManifest(GITHUB_RELEASES_LATEST_URL)
                } else {
                    throw primaryErr
                }
            }
            if (parsed.sourceDomains.isNotEmpty() || parsed.domainAliases.isNotEmpty()) {
                RemoteSourceConfig.applyRemoteConfig(
                    domains = parsed.sourceDomains,
                    aliases = parsed.domainAliases,
                    persist = true
                )
            }
            if (isNewerVersion(parsed.versionCode, parsed.versionName)) {
                UpdateCheckResult.Available(parsed)
            } else {
                UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME)
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            AppDiagnostics.log("Update", "Lỗi kiểm tra cập nhật: ${t.message}")
            UpdateCheckResult.Error("Không thể kiểm tra cập nhật: ${t.message ?: "Lỗi mạng"}")
        }
    }

    suspend fun syncRemoteSourceDomains(manifestUrl: String = DEFAULT_MANIFEST_URL): RemoteSyncResult {
        val cleanUrl = resolveEffectiveManifestUrl(manifestUrl)
        if (cleanUrl.substringBefore('?').endsWith(".apk", ignoreCase = true)) {
            return RemoteSyncResult(ok = false, errorReason = "URL manifest không phải JSON.")
        }
        return try {
            val body = HttpClientProvider.getText(
                withCacheBuster(cleanUrl),
                mapOf(
                    "Accept" to "application/json",
                    "Cache-Control" to "no-cache",
                    "Pragma" to "no-cache"
                ),
                timeoutMs = 8000L
            )
            val cfg = RemoteSourceConfig.parseConfigFromJson(body)
            val changed = if (cfg.sourceDomains.isNotEmpty() || cfg.domainAliases.isNotEmpty()) {
                RemoteSourceConfig.applyRemoteConfig(cfg.sourceDomains, cfg.domainAliases, persist = true)
            } else false
            RemoteSyncResult(ok = true, sourcesChanged = changed, domainsCount = cfg.sourceDomains.size)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            RemoteSyncResult(ok = false, errorReason = t.message)
        }
    }

    fun resolveCandidateUpdateDirs(context: Context): List<File> {
        val appCtx = context.applicationContext
        val rawBases = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            listOfNotNull(appCtx.externalCacheDir, appCtx.cacheDir)
        } else {
            listOfNotNull(appCtx.cacheDir, appCtx.externalCacheDir)
        }
        return rawBases
            .map { File(it, "updates") }
            .distinctBy { it.absolutePath }
    }

    fun buildCandidateDownloadUrls(manifest: UpdateManifest): List<String> {
        val list = ArrayList<String>(4)
        fun addIfValid(raw: String) {
            val clean = raw.trim()
            if (clean.startsWith("http", ignoreCase = true) && !list.contains(clean)) {
                list.add(clean)
            }
        }
        addIfValid(manifest.apkUrl)
        addIfValid(manifest.fallbackApkUrl)
        if (manifest.apkUrl.contains(OFFICIAL_GITHUB_REPO, ignoreCase = true)) {
            if (manifest.versionCode > 0) {
                addIfValid("https://github.com/$OFFICIAL_GITHUB_REPO/releases/download/v${manifest.versionCode}/HoatHinh3d.apk")
            }
            addIfValid("https://github.com/$OFFICIAL_GITHUB_REPO/releases/latest/download/HoatHinh3d.apk")
        }
        return list
    }

    private fun ensureWorldReadableForPreN(context: Context, dir: File, file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) return
        val appCache = runCatching { context.applicationContext.cacheDir.canonicalFile }.getOrNull()
        val dirCanon = runCatching { dir.canonicalFile }.getOrNull()
        if (appCache != null && dirCanon != null && dirCanon.absolutePath.startsWith(appCache.absolutePath)) {
            runCatching { appCache.setExecutable(true, false) }
            runCatching { appCache.setReadable(true, false) }
            runCatching { dirCanon.setExecutable(true, false) }
            runCatching { dirCanon.setReadable(true, false) }
        }
        runCatching { file.setReadable(true, false) }
    }

    private fun selectWritableUpdateDir(context: Context, requiredApkBytes: Long): Pair<File?, Long> {
        val minRequired = maxOf(
            if (requiredApkBytes > 0L) requiredApkBytes + 4L * 1024L * 1024L else 16L * 1024L * 1024L,
            16L * 1024L * 1024L
        )
        var bestAvailBytes = 0L
        for (dir in resolveCandidateUpdateDirs(context)) {
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                if (!dir.exists() || !dir.isDirectory || !dir.canWrite()) return@runCatching
                val avail = StatFs(dir.absolutePath).availableBytes
                if (avail > bestAvailBytes) bestAvailBytes = avail
                if (avail >= minRequired) {
                    return dir to avail
                }
            }
        }
        return null to bestAvailBytes
    }

    private fun createOtaDownloadClient(useDohFirst: Boolean): OkHttpClient {
        val otaDispatcher = Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 2
        }
        val base = HttpClientProvider.okHttpClient.newBuilder()
            .cache(null)
            .connectionPool(ConnectionPool(2, 1, TimeUnit.MINUTES))
            .dispatcher(otaDispatcher)
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.MINUTES)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
        if (useDohFirst) {
            base.dns(HttpClientProvider.dohFirstDns)
        }
        return base.build()
    }

    fun cleanupOldUpdates(context: Context) {
        val appCtx = context.applicationContext
        val dirs = listOfNotNull(
            File(appCtx.cacheDir, "updates"),
            appCtx.externalCacheDir?.let { File(it, "updates") }
        )
        for (dir in dirs) {
            if (!dir.exists()) continue
            dir.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".apk", ignoreCase = true) || file.name.endsWith(".part", ignoreCase = true))) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    suspend fun downloadApkDetailed(
        context: Context,
        manifest: UpdateManifest,
        onProgress: (pct: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        val candidateUrls = buildCandidateDownloadUrls(manifest)
        val primaryUrl = candidateUrls.firstOrNull() ?: manifest.apkUrl
        val (dir, maxAvailBytes) = selectWritableUpdateDir(context, manifest.apkSizeBytes)
        if (dir == null) {
            val availMb = maxAvailBytes / (1024L * 1024L)
            val msg = "Bộ nhớ trống không đủ để tải bản cập nhật (còn ~${availMb} MB, cần tối thiểu ~16 MB)."
            AppDiagnostics.log("Update", msg)
            return@withContext ApkDownloadResult.Failure(
                userMessage = msg,
                technicalDetail = "availableBytes=$maxAvailBytes",
                fallbackBrowserUrl = primaryUrl
            )
        }

        val outFile = File(dir, "HoatHinh3d-update.apk")
        val partFile = File(dir, "HoatHinh3d-update.apk.part")
        if (outFile.exists()) runCatching { outFile.delete() }
        if (partFile.exists()) runCatching { partFile.delete() }

        val standardClient = createOtaDownloadClient(useDohFirst = false)
        var dohClient: OkHttpClient? = null
        var lastUserMsg = "Không thể tải tệp APK từ GitHub."
        var lastTechDetail = ""

        try {
            for (url in candidateUrls) {
                if (partFile.exists()) runCatching { partFile.delete() }
                var useDohNow = false
                for (attempt in 1..3) {
                    var stopRetryForThisUrl = false
                    var downloadedComplete = false
                    try {
                        val client = if (useDohNow) {
                            dohClient ?: createOtaDownloadClient(useDohFirst = true).also { dohClient = it }
                        } else {
                            standardClient
                        }
                        val existingBytes = if (partFile.exists()) partFile.length() else 0L
                        val reqBuilder = Request.Builder()
                            .url(url)
                            .header("User-Agent", HttpClientProvider.DEFAULT_UA)
                            .header("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
                            .header("Accept-Encoding", "identity")
                            .header("Cache-Control", "no-cache")
                        if (existingBytes > 0L) {
                            reqBuilder.header("Range", "bytes=$existingBytes-")
                        }

                        client.newCall(reqBuilder.build()).execute().use { resp ->
                            if (resp.code == 416 && existingBytes > 0L) {
                                runCatching { partFile.delete() }
                                throw IOException("HTTP 416 Range reset")
                            }
                            if (!resp.isSuccessful) {
                                lastUserMsg = "Máy chủ GitHub trả về lỗi HTTP ${resp.code}."
                                lastTechDetail = "HTTP ${resp.code} ($url)"
                                AppDiagnostics.log("Update", lastTechDetail)
                                if (resp.code == 404 || resp.code == 410) {
                                    stopRetryForThisUrl = true
                                }
                                return@use
                            }
                            val body = resp.body ?: run {
                                lastUserMsg = "Phản hồi tải APK từ GitHub trống."
                                lastTechDetail = "Empty body ($url)"
                                return@use
                            }

                            val isPartialAppend = (resp.code == 206 && existingBytes > 0L)
                            if (!isPartialAppend && existingBytes > 0L) {
                                runCatching { partFile.delete() }
                            }
                            val baseDownloaded = if (isPartialAppend) existingBytes else 0L
                            val remainingLen = body.contentLength()
                            val expectedStreamTotal = if (remainingLen > 0L) baseDownloaded + remainingLen else -1L
                            val total = if (expectedStreamTotal > 0L) expectedStreamTotal else manifest.apkSizeBytes

                            val curAvail = runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
                            if (total > 0L && curAvail < (total - baseDownloaded) + 4L * 1024L * 1024L) {
                                val needMb = ((total - baseDownloaded) / (1024L * 1024L)) + 4L
                                val hasMb = curAvail / (1024L * 1024L)
                                lastUserMsg = "Không đủ dung lượng trống (cần ~${needMb} MB, còn ~${hasMb} MB)."
                                lastTechDetail = "Low disk during download: avail=$curAvail, total=$total"
                                AppDiagnostics.log("Update", lastTechDetail)
                                return@withContext ApkDownloadResult.Failure(lastUserMsg, lastTechDetail, primaryUrl)
                            }

                            var downloaded = baseDownloaded
                            var lastPct = -2
                            var lastStepBytes = 0L
                            body.byteStream().use { input ->
                                FileOutputStream(partFile, isPartialAppend).use { output ->
                                    val buf = ByteArray(16 * 1024)
                                    while (true) {
                                        val read = input.read(buf)
                                        if (read < 0) break
                                        if (read == 0) continue
                                        output.write(buf, 0, read)
                                        downloaded += read
                                        if (total > 0L) {
                                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                            if (pct != lastPct) {
                                                lastPct = pct
                                                onProgress(pct, downloaded, total)
                                            }
                                        } else if (downloaded - lastStepBytes >= 262_144L) {
                                            lastStepBytes = downloaded
                                            onProgress(-1, downloaded, -1L)
                                        }
                                    }
                                    output.flush()
                                }
                            }
                            if (expectedStreamTotal > 0L && downloaded < expectedStreamTotal) {
                                throw IOException("Tải thiếu dữ liệu ($downloaded/$expectedStreamTotal bytes)")
                            }
                            downloadedComplete = true
                        }

                        if (downloadedComplete && isValidApkArchive(partFile)) {
                            if (outFile.exists()) runCatching { outFile.delete() }
                            val moved = partFile.renameTo(outFile) || runCatching {
                                partFile.copyTo(outFile, overwrite = true)
                                partFile.delete()
                                true
                            }.getOrDefault(false)
                            if (moved && isValidApkArchive(outFile)) {
                                ensureWorldReadableForPreN(context, dir, outFile)
                                return@withContext ApkDownloadResult.Success(outFile, url)
                            }
                        } else if (downloadedComplete && partFile.exists()) {
                            lastUserMsg = "Tệp tải về từ GitHub không hợp lệ hoặc chưa hoàn chỉnh (${partFile.length()} bytes)."
                            lastTechDetail = "Invalid APK header/size (${partFile.length()} bytes) from $url"
                            AppDiagnostics.log("Update", lastTechDetail)
                            runCatching { partFile.delete() }
                        }
                    } catch (ce: CancellationException) {
                        runCatching { partFile.delete() }
                        runCatching { outFile.delete() }
                        throw ce
                    } catch (e: Exception) {
                        lastTechDetail = "${e.javaClass.simpleName}: ${e.message ?: "Lỗi mạng"}"
                        lastUserMsg = when (e) {
                            is SSLException -> "Lỗi chứng chỉ bảo mật TLS/SSL trên Android khi kết nối GitHub CDN."
                            is UnknownHostException -> "Không phân giải được tên miền tải về từ GitHub (kiểm tra DNS/mạng)."
                            is SocketTimeoutException -> "Hết thời gian chờ tải APK từ GitHub (mạng yếu hoặc bị ngắt)."
                            is ConnectException -> "Không thể kết nối tới máy chủ tải tệp GitHub."
                            else -> "Lỗi kết nối khi tải APK: ${e.message ?: e.javaClass.simpleName}"
                        }
                        AppDiagnostics.log("Update", "Thử $attempt thất bại ($url): $lastTechDetail")
                        useDohNow = true
                    }
                    if (stopRetryForThisUrl) break
                    if (attempt < 3) {
                        kotlinx.coroutines.delay(700L * attempt)
                    }
                }
            }
        } finally {
            runCatching { standardClient.dispatcher.executorService.shutdown() }
            runCatching { standardClient.connectionPool.evictAll() }
            dohClient?.let { c ->
                runCatching { c.dispatcher.executorService.shutdown() }
                runCatching { c.connectionPool.evictAll() }
            }
        }

        runCatching { partFile.delete() }
        runCatching { outFile.delete() }
        ApkDownloadResult.Failure(lastUserMsg, lastTechDetail, primaryUrl)
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        } else {
            ensureWorldReadableForPreN(context, apkFile.parentFile ?: apkFile, apkFile)
            Uri.fromFile(apkFile)
        }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Suppress("DEPRECATION")
    fun buildFallbackInstallIntent(context: Context, apkFile: File): Intent {
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        } else {
            ensureWorldReadableForPreN(context, apkFile.parentFile ?: apkFile, apkFile)
            Uri.fromFile(apkFile)
        }
        return Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = uri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            putExtra(Intent.EXTRA_RETURN_RESULT, false)
        }
    }
}
