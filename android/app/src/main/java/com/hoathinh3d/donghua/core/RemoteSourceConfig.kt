package com.hoathinh3d.donghua.core

import com.hoathinh3d.donghua.data.source.KKPhimSourceProvider
import com.hoathinh3d.donghua.data.source.MovieRepository
import com.hoathinh3d.donghua.data.source.NguonCSourceProvider
import com.hoathinh3d.donghua.data.source.Phim500SourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dEeSourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dNowSourceProvider
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
import org.json.JSONObject
import java.net.URI

data class RemoteDomainSnapshot(
    val sourceDomains: Map<String, String> = emptyMap(),
    val domainAliases: Map<String, String> = emptyMap()
)

/**
 * Quản lý Remote Config tên miền nguồn từ `version.json` trên GitHub.
 * Cho phép cập nhật tên miền nguồn (VD: `yanhh3d.now -> yanhh3d.you` -> domain mới) và tự rewrite
 * link lịch sử/poster cũ mà không bắt buộc người dùng phải cài lại file APK.
 */
object RemoteSourceConfig {

    const val DEFAULT_YAN_NOW_BASE = "https://yanhh3d.you"
    const val DEFAULT_YAN_EE_BASE = "https://yanhh3d.ee"
    const val DEFAULT_PHIM500_BASE = "https://www.500phim.net"
    const val DEFAULT_NGUONC_BASE = "https://phim.nguonc.com"
    const val DEFAULT_KKPHIM_WEB_BASE = "https://kkphim.com"

    val DEFAULT_DOMAINS: Map<String, String> = linkedMapOf(
        "YanHH3DNow" to DEFAULT_YAN_NOW_BASE,
        "YanHH3D" to DEFAULT_YAN_EE_BASE,
        "Phim500" to DEFAULT_PHIM500_BASE,
        "NguonC" to DEFAULT_NGUONC_BASE,
        "KKPhim" to DEFAULT_KKPHIM_WEB_BASE
    )

    val DEFAULT_ALIASES: Map<String, String> = linkedMapOf(
        "yanhh3d.now" to DEFAULT_YAN_NOW_BASE,
        "www.yanhh3d.now" to DEFAULT_YAN_NOW_BASE,
        "yanhh3d.tv" to DEFAULT_YAN_EE_BASE,
        "www.yanhh3d.tv" to DEFAULT_YAN_EE_BASE
    )

    @Volatile
    private var activeDomains: Map<String, String> = DEFAULT_DOMAINS

    @Volatile
    private var activeAliases: Map<String, String> = DEFAULT_ALIASES

    fun normalizeHttpBaseUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty().trimEnd('/')
        if (trimmed.isBlank()) return null
        if (!trimmed.startsWith("https://", ignoreCase = true) &&
            !trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return null
        }
        return runCatching {
            val u = URI(trimmed)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.lowercase().orEmpty()
            if ((scheme == "http" || scheme == "https") && host.isNotBlank() && host.contains('.')) {
                val portPart = if (u.port > 0) ":${u.port}" else ""
                "$scheme://$host$portPart"
            } else {
                null
            }
        }.getOrNull()
    }

    fun extractHost(url: String?): String {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isBlank()) return ""
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        return runCatching {
            URI(withScheme).host?.lowercase().orEmpty()
        }.getOrElse {
            trimmed.substringAfter("://", trimmed)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore(':')
                .lowercase()
        }
    }

    fun parseConfigFromJson(jsonText: String): RemoteDomainSnapshot {
        return try {
            val root = JSONObject(jsonText.trim())
            val domainsOut = LinkedHashMap<String, String>()
            root.optJSONObject("sourceDomains")?.let { domObj ->
                for (key in domObj.keys()) {
                    val norm = normalizeHttpBaseUrl(domObj.optString(key))
                    if (norm != null) {
                        domainsOut[key.trim()] = norm
                    }
                }
            }
            val aliasesOut = LinkedHashMap<String, String>()
            root.optJSONObject("domainAliases")?.let { aliasObj ->
                for (hostKey in aliasObj.keys()) {
                    val cleanHost = extractHost(hostKey.trim())
                    val normTarget = normalizeHttpBaseUrl(aliasObj.optString(hostKey))
                    if (cleanHost.isNotBlank() && normTarget != null) {
                        aliasesOut[cleanHost] = normTarget
                    }
                }
            }
            RemoteDomainSnapshot(domainsOut, aliasesOut)
        } catch (_: Exception) {
            RemoteDomainSnapshot()
        }
    }

    fun applySavedConfig() {
        if (!PrefsStore.isInitialized()) return
        val savedDomains = PrefsStore.getRemoteSourceDomains()
        val savedAliases = PrefsStore.getRemoteDomainAliases()
        if (savedDomains.isNotEmpty() || savedAliases.isNotEmpty()) {
            applyRemoteConfig(savedDomains, savedAliases, persist = false)
        } else {
            pushDomainsToProviders(activeDomains)
        }
    }

    fun applyRemoteConfig(
        domains: Map<String, String>,
        aliases: Map<String, String> = emptyMap(),
        persist: Boolean = true
    ): Boolean {
        val nextDomains = LinkedHashMap(DEFAULT_DOMAINS)
        val mergedAliases = LinkedHashMap(DEFAULT_ALIASES)

        for ((rawKey, rawTarget) in aliases) {
            val host = extractHost(rawKey)
            val normTarget = normalizeHttpBaseUrl(rawTarget)
            if (host.isNotBlank() && normTarget != null) {
                mergedAliases[host] = normTarget
            }
        }

        for ((sourceId, rawUrl) in domains) {
            val normUrl = normalizeHttpBaseUrl(rawUrl) ?: continue
            val prevUrl = activeDomains[sourceId] ?: nextDomains[sourceId]
            val prevHost = extractHost(prevUrl)
            val nextHost = extractHost(normUrl)
            if (prevHost.isNotBlank() && nextHost.isNotBlank() && prevHost != nextHost) {
                val barePrevHost = prevHost.removePrefix("www.")
                mergedAliases[barePrevHost] = normUrl
                mergedAliases["www.$barePrevHost"] = normUrl
                // Chuyển tiếp cả các alias cũ đang trỏ tới host cũ sang host mới
                for ((aliasHost, aliasTarget) in mergedAliases.toMap()) {
                    if (extractHost(aliasTarget).removePrefix("www.") == barePrevHost) {
                        mergedAliases[aliasHost] = normUrl
                    }
                }
            }
            nextDomains[sourceId] = normUrl
        }

        activeDomains = java.util.Collections.unmodifiableMap(nextDomains)
        activeAliases = java.util.Collections.unmodifiableMap(mergedAliases)
        pushDomainsToProviders(nextDomains)

        if (!persist || !PrefsStore.isInitialized()) {
            return false
        }
        PrefsStore.saveRemoteSourceDomains(domains)
        PrefsStore.saveRemoteDomainAliases(aliases)
        return PrefsStore.updateBuiltInSourceUrls(nextDomains)
    }

    fun resetForTest() {
        activeDomains = DEFAULT_DOMAINS
        activeAliases = DEFAULT_ALIASES
        pushDomainsToProviders(DEFAULT_DOMAINS)
    }

    private fun pushDomainsToProviders(domains: Map<String, String>) {
        val yanNow = domains["YanHH3DNow"] ?: DEFAULT_YAN_NOW_BASE
        YanHh3dNowSourceProvider.updateBaseUrl(yanNow)

        val yanEe = domains["YanHH3D"] ?: DEFAULT_YAN_EE_BASE
        YanHh3dEeSourceProvider.updateBaseUrl(yanEe)

        val phim500 = domains["Phim500"] ?: DEFAULT_PHIM500_BASE
        Phim500SourceProvider.updateBaseUrl(phim500)

        val nguonc = domains["NguonC"] ?: DEFAULT_NGUONC_BASE
        NguonCSourceProvider.updateBaseUrl(nguonc)

        val kkphim = domains["KKPhim"] ?: DEFAULT_KKPHIM_WEB_BASE
        KKPhimSourceProvider.updateBaseUrl(kkphim)

        MovieRepository.clearCache()
    }

    fun currentDomainsSnapshot(): Map<String, String> = activeDomains

    fun currentAliasesSnapshot(): Map<String, String> = activeAliases

    fun rewriteUrl(url: String): String {
        if (url.isBlank()) return url
        val trimmed = url.trim()
        val host = extractHost(trimmed)
        if (host.isBlank()) return url
        var resolvedTarget = activeAliases[host] ?: return url
        // Hỗ trợ tối đa 3 bước chuyển tiếp alias (ví dụ .now -> .you -> domain mới)
        repeat(2) {
            val targetHost = extractHost(resolvedTarget)
            val next = activeAliases[targetHost]
            if (next != null && extractHost(next) != targetHost) {
                resolvedTarget = next
            }
        }
        val targetHost = extractHost(resolvedTarget)
        if (targetHost.isBlank() || targetHost == host) return url
        val hostPrefixRegex = Regex("""^https?://[^/?#]+""", RegexOption.IGNORE_CASE)
        return if (hostPrefixRegex.containsMatchIn(trimmed)) {
            trimmed.replaceFirst(hostPrefixRegex, resolvedTarget)
        } else {
            trimmed.replace(host, targetHost, ignoreCase = true)
        }
    }

    fun isYanNowUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = extractHost(url).removePrefix("www.")
        if (host.isBlank()) return false
        val activeNowHost = extractHost(YanHh3dNowScraper.YAN_NOW_BASE).removePrefix("www.")
        if (host == activeNowHost || host == "yanhh3d.you" || host == "yanhh3d.now" || host.endsWith(".yanhh3d.now")) {
            return true
        }
        val mapped = activeAliases[host] ?: activeAliases["www.$host"] ?: return false
        val mappedHost = extractHost(mapped).removePrefix("www.")
        return mappedHost == activeNowHost || mappedHost == "yanhh3d.you"
    }

    fun isYanEeUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = extractHost(url).removePrefix("www.")
        if (host.isBlank()) return false
        val activeEeHost = extractHost(YanHh3dScraper.YAN_BASE).removePrefix("www.")
        if (host == activeEeHost || host == "yanhh3d.ee" || host == "yanhh3d.tv") {
            return true
        }
        val mapped = activeAliases[host] ?: activeAliases["www.$host"] ?: return false
        val mappedHost = extractHost(mapped).removePrefix("www.")
        return mappedHost == activeEeHost || mappedHost == "yanhh3d.ee"
    }
}
