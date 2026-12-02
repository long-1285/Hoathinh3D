package com.hoathinh3d.donghua.player

import com.hoathinh3d.donghua.core.HttpClientProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class WorkerHealthStatus(
    val ok: Boolean,
    val ffmpegAvailable: Boolean = false,
    val localWhisperAvailable: Boolean = false,
    val message: String = ""
)

object AiDubWorkerClient {
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private const val MAX_CLIP_CACHE_BYTES = 30L * 1024L * 1024L

    private const val DONGHUA_PROMPT =
        "Dịch phụ đề phim Hoạt Hình 3D Trung Quốc sang Tiếng Việt tự nhiên, súc tích để đọc thuyết minh (giữ chuẩn thuật ngữ Tu Tiên: Luyện Khí, Trúc Cơ, Kim Đan, Nguyên Anh, Đạo Hữu, Tiền Bối, Bản Tọa). CHỈ trả về JSON array [{\"id\": 0, \"vi\": \"...\"}]."

    private val workerHttpClient: OkHttpClient by lazy {
        HttpClientProvider.okHttpClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(55, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    suspend fun checkHealth(rawWorkerUrl: String): WorkerHealthStatus = withContext(Dispatchers.IO) {
        val baseUrl = SubtitleDubHelper.normalizeWorkerBaseUrl(rawWorkerUrl)
        if (baseUrl.isEmpty()) {
            return@withContext WorkerHealthStatus(false, message = "URL AI Worker chưa hợp lệ (vd: http://192.168.1.10:8088)")
        }
        runCatching {
            val req = Request.Builder().url("$baseUrl/health").get().build()
            workerHttpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@use WorkerHealthStatus(false, message = "HTTP ${resp.code}: ${body.take(120)}")
                }
                val obj = JSONObject(body)
                val ok = obj.optBoolean("ok", false)
                val ffmpeg = obj.optBoolean("ffmpegAvailable", false)
                val localWhisper = obj.optBoolean("localWhisperAvailable", false)
                WorkerHealthStatus(
                    ok = ok,
                    ffmpegAvailable = ffmpeg,
                    localWhisperAvailable = localWhisper,
                    message = if (ok) {
                        "Kết nối Worker OK (ffmpeg=${if (ffmpeg) "Sẵn sàng" else "Thiếu"}, localWhisper=${if (localWhisper) "Có" else "Dùng API Key"})"
                    } else {
                        "Worker phản hồi bất thường"
                    }
                )
            }
        }.getOrElse { err ->
            WorkerHealthStatus(false, message = "Không kết nối được tới $baseUrl: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    suspend fun requestDubChunk(
        rawWorkerUrl: String,
        m3u8Url: String,
        headers: Map<String, String>,
        movieSlug: String,
        episodeNum: Int,
        startSec: Long,
        durationSec: Int,
        voice: String,
        whisperApiKey: String,
        llmApiKey: String,
        llmModel: String
    ): Result<List<DubCue>> = withContext(Dispatchers.IO) {
        val baseUrl = SubtitleDubHelper.normalizeWorkerBaseUrl(rawWorkerUrl)
        if (baseUrl.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Chưa cấu hình URL AI Worker"))
        }
        runCatching {
            val headersJson = JSONObject()
            for ((k, v) in headers) {
                if (k.isNotBlank() && v.isNotBlank()) headersJson.put(k, v)
            }
            val payload = JSONObject().apply {
                put("m3u8Url", m3u8Url)
                put("headers", headersJson)
                put("movieSlug", movieSlug.ifBlank { "movie" })
                put("episodeNum", episodeNum.coerceAtLeast(1))
                put("startSec", startSec.coerceAtLeast(0L))
                put("durationSec", durationSec.coerceIn(15, 60))
                put("sourceLang", "zh")
                put("voice", if (voice == "male") "male" else "female")
                put("speechRate", "+12%")
                if (whisperApiKey.isNotBlank()) put("whisperApiKey", whisperApiKey.trim())
                if (llmApiKey.isNotBlank()) put("llmApiKey", llmApiKey.trim())
                if (llmModel.isNotBlank()) put("llmModel", llmModel.trim())
            }
            val req = Request.Builder()
                .url("$baseUrl/v1/dub/chunk")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            workerHttpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val detail = runCatching { JSONObject(body).optString("detail") }.getOrDefault("").ifBlank { body.take(180) }
                    throw IllegalStateException("Worker HTTP ${resp.code}: $detail")
                }
                val root = JSONObject(body)
                val arr = root.optJSONArray("cues") ?: JSONArray()
                val out = ArrayList<DubCue>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val startMs = obj.optLong("startMs", -1L)
                    val endMs = obj.optLong("endMs", -1L)
                    if (startMs < 0L || endMs <= startMs) continue
                    val vi = obj.optString("viText", "").trim()
                    val src = obj.optString("sourceText", "").trim()
                    val relAudio = obj.optString("audioUrl", "").trim()
                    out.add(
                        DubCue(
                            id = obj.optInt("id", i),
                            startMs = startMs,
                            endMs = endMs,
                            sourceText = src.ifBlank { vi },
                            translatedText = vi.ifBlank { src },
                            audioUrl = SubtitleDubHelper.resolveAudioUrl(baseUrl, relAudio)
                        )
                    )
                }
                out
            }
        }
    }

    suspend fun translateCueBatch(
        cues: List<DubCue>,
        rawWorkerUrl: String,
        llmApiKey: String,
        llmModel: String
    ): List<DubCue> = withContext(Dispatchers.IO) {
        if (cues.isEmpty()) return@withContext emptyList()
        val baseUrl = SubtitleDubHelper.normalizeWorkerBaseUrl(rawWorkerUrl)
        val cleanKey = llmApiKey.trim()

        if (baseUrl.isNotEmpty()) {
            val workerTranslated = runCatching {
                val arr = JSONArray()
                cues.forEach { c ->
                    arr.put(JSONObject().apply {
                        put("id", c.id)
                        put("startMs", c.startMs)
                        put("endMs", c.endMs)
                        put("text", c.sourceText)
                    })
                }
                val body = JSONObject().apply {
                    put("cues", arr)
                    put("sourceLang", "auto")
                    if (cleanKey.isNotEmpty()) put("llmApiKey", cleanKey)
                    if (llmModel.isNotBlank()) put("llmModel", llmModel.trim())
                }
                val req = Request.Builder()
                    .url("$baseUrl/v1/sub/translate")
                    .post(body.toString().toRequestBody(JSON_MEDIA))
                    .build()
                workerHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val resArr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("cues") ?: return@use null
                    val map = HashMap<Int, String>(resArr.length())
                    for (i in 0 until resArr.length()) {
                        val o = resArr.optJSONObject(i) ?: continue
                        val vi = o.optString("viText", "").trim()
                        if (vi.isNotEmpty()) map[o.optInt("id", -1)] = vi
                    }
                    cues.map { c -> c.copy(translatedText = map[c.id] ?: c.translatedText ?: c.sourceText) }
                }
            }.getOrNull()
            if (workerTranslated != null) return@withContext workerTranslated
        }

        if (cleanKey.isEmpty()) return@withContext cues
        return@withContext runCatching {
            val inputArr = JSONArray()
            cues.forEach { c ->
                inputArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("text", c.sourceText)
                })
            }
            val rawOut = if (cleanKey.startsWith("AIza")) {
                val gemModel = llmModel.trim().ifBlank { "gemini-2.0-flash" }
                val gemUrl = "https://generativelanguage.googleapis.com/v1beta/models/$gemModel:generateContent?key=$cleanKey"
                val reqJson = JSONObject().apply {
                    put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", DONGHUA_PROMPT))))
                    put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", inputArr.toString())))))
                    put("generationConfig", JSONObject().put("temperature", 0.25))
                }
                val req = Request.Builder().url(gemUrl).post(reqJson.toString().toRequestBody(JSON_MEDIA)).build()
                workerHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) "" else {
                        JSONObject(resp.body?.string().orEmpty())
                            .optJSONArray("candidates")?.optJSONObject(0)
                            ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                            ?.optString("text", "").orEmpty()
                    }
                }
            } else {
                val apiBase = if (cleanKey.startsWith("gsk_")) "https://api.groq.com/openai/v1" else "https://api.openai.com/v1"
                val model = llmModel.trim().ifBlank {
                    if (cleanKey.startsWith("gsk_")) "llama-3.3-70b-versatile" else "gpt-4o-mini"
                }
                val msgs = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", DONGHUA_PROMPT))
                    .put(JSONObject().put("role", "user").put("content", inputArr.toString()))
                val reqJson = JSONObject().apply {
                    put("model", model)
                    put("temperature", 0.25)
                    put("messages", msgs)
                }
                val req = Request.Builder()
                    .url("$apiBase/chat/completions")
                    .header("Authorization", "Bearer $cleanKey")
                    .post(reqJson.toString().toRequestBody(JSON_MEDIA))
                    .build()
                workerHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) "" else {
                        JSONObject(resp.body?.string().orEmpty())
                            .optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("message")?.optString("content", "").orEmpty()
                    }
                }
            }
            val parsedMap = parseTranslatedJsonArray(rawOut)
            cues.map { c -> c.copy(translatedText = parsedMap[c.id] ?: c.translatedText ?: c.sourceText) }
        }.getOrDefault(cues)
    }

    fun parseTranslatedJsonArray(rawText: String): Map<Int, String> {
        if (rawText.isBlank()) return emptyMap()
        val s = rawText.indexOf('[')
        val e = rawText.lastIndexOf(']')
        if (s < 0 || e <= s) return emptyMap()
        val out = HashMap<Int, String>()
        runCatching {
            val arr = JSONArray(rawText.substring(s, e + 1))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optInt("id", Int.MIN_VALUE)
                val vi = o.optString("vi", "").ifBlank { o.optString("text", "") }.trim()
                if (id != Int.MIN_VALUE && vi.isNotEmpty()) out[id] = vi
            }
        }
        return out
    }

    suspend fun downloadAudioClipCached(clipUrl: String, cacheRoot: File): File? = withContext(Dispatchers.IO) {
        if (clipUrl.isBlank()) return@withContext null
        val dir = File(cacheRoot, "ai_dub_clips").apply { if (!exists()) mkdirs() }
        val file = File(dir, "${sha256Hex(clipUrl)}.mp3")
        if (file.exists() && file.length() > 256L) {
            file.setLastModified(System.currentTimeMillis())
            return@withContext file
        }
        runCatching {
            val req = Request.Builder().url(clipUrl).get().build()
            workerHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                if (bytes.size < 256) return@use null
                trimCacheDirIfNeeded(dir, MAX_CLIP_CACHE_BYTES - bytes.size)
                file.writeBytes(bytes)
                file
            }
        }.getOrNull()
    }

    fun clearClipCache(cacheRoot: File) {
        runCatching {
            val dir = File(cacheRoot, "ai_dub_clips")
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    private fun trimCacheDirIfNeeded(dir: File, maxBytes: Long) {
        val files = dir.listFiles()?.toList().orEmpty()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= maxBytes) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString().take(32)
    }
}
