package com.example.engine.features

import com.example.data.repository.NexusRepository
import com.example.security.SecureKeyStore
import com.example.security.SecurityUtils
import com.example.security.SlidingWindowRateLimiter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AiReplyResult(
    val success: Boolean,
    val text: String,
    val providerUsed: String = "",
    val modelUsed: String = "",
    val latencyMs: Long = 0L
)

/**
 * Configurable AI Engine supporting:
 * - Google Gemini REST API (user-configured encrypted API key)
 * - Any OpenAI-compatible chat completions endpoint (user-configured encrypted API key)
 * - Per-chat Room conversation memory & reset (.resetai)
 * - Automatic fallback provider, rate limiting, timeouts, and strict zero-key logging.
 */
class AiEngine(private val repo: NexusRepository) {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private var rateLimiter = SlidingWindowRateLimiter(10, 60_000L)
    private var lastRateLimitConfig = 10

    suspend fun ask(chatJid: String, userPrompt: String, forceProvider: String? = null): AiReplyResult =
        withContext(Dispatchers.IO) {
            val settings = repo.getSettings()
            if (!settings.aiEnabled) {
                return@withContext AiReplyResult(false, "Modul AI sedang dinonaktifkan di Pengaturan Fitur.")
            }
            val cleanPrompt = userPrompt.trim()
            if (cleanPrompt.isEmpty()) {
                return@withContext AiReplyResult(false, "Masukkan pertanyaan setelah command. Contoh: .ai Jelaskan cara kerja WebP.")
            }

            if (lastRateLimitConfig != settings.aiRateLimitPerMin) {
                lastRateLimitConfig = settings.aiRateLimitPerMin
                rateLimiter = SlidingWindowRateLimiter(settings.aiRateLimitPerMin, 60_000L)
            }
            if (!rateLimiter.allow(chatJid)) {
                return@withContext AiReplyResult(
                    false,
                    "Batas frekuensi AI (${settings.aiRateLimitPerMin}/menit) tercapai. Tunggu sebentar."
                )
            }

            val geminiKey = repo.secureStore.getSecret(SecureKeyStore.KEY_GEMINI_API)
            val customKey = repo.secureStore.getSecret(SecureKeyStore.KEY_CUSTOM_AI_API)
            val primary = forceProvider ?: settings.aiProvider

            if (geminiKey.isBlank() && customKey.isBlank()) {
                return@withContext AiReplyResult(
                    false,
                    "API key AI belum diatur. Buka menu AI Settings > masukkan Gemini API Key atau OpenAI-compatible API Key (disimpan terenkripsi di perangkat)."
                )
            }

            val history = if (settings.aiMemoryMessages > 0) {
                repo.getChatMemory(chatJid, settings.aiMemoryMessages)
            } else {
                emptyList()
            }

            val start = System.currentTimeMillis()
            val primaryRes = callProvider(primary, geminiKey, customKey, settings.aiModel, settings.aiCustomBaseUrl, settings.aiCustomModel, settings.aiTimeoutSec, history.map { it.role to it.content }, cleanPrompt)

            val finalRes = if (!primaryRes.success && settings.aiFallbackEnabled) {
                val secondary = if (primary == "GEMINI") "OPENAI_COMPAT" else "GEMINI"
                val hasSecondaryKey = if (secondary == "GEMINI") geminiKey.isNotBlank() else customKey.isNotBlank()
                if (hasSecondaryKey) {
                    repo.log("WARN", "AiEngine", "Provider utama gagal, mencoba fallback ke $secondary.")
                    callProvider(secondary, geminiKey, customKey, settings.aiModel, settings.aiCustomBaseUrl, settings.aiCustomModel, settings.aiTimeoutSec, history.map { it.role to it.content }, cleanPrompt)
                } else {
                    primaryRes
                }
            } else {
                primaryRes
            }

            val elapsed = System.currentTimeMillis() - start
            if (finalRes.success && settings.aiMemoryMessages > 0) {
                repo.appendChatMemory(chatJid, "user", cleanPrompt)
                repo.appendChatMemory(chatJid, "model", finalRes.text)
            }
            if (!finalRes.success) {
                // Never log keys; only sanitized error description.
                repo.log("ERROR", "AiEngine", "Permintaan AI gagal: ${finalRes.text}")
            }
            finalRes.copy(latencyMs = elapsed)
        }

    suspend fun resetMemory(chatJid: String) {
        repo.resetChatMemory(chatJid)
        repo.log("INFO", "AiEngine", "Memori percakapan AI direset.")
    }

    private fun callProvider(
        provider: String,
        geminiKey: String,
        customKey: String,
        geminiModel: String,
        customBaseUrl: String,
        customModel: String,
        timeoutSec: Int,
        history: List<Pair<String, String>>,
        prompt: String
    ): AiReplyResult {
        val client = OkHttpClient.Builder()
            .connectTimeout(timeoutSec.coerceIn(5, 90).toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.coerceIn(5, 90).toLong(), TimeUnit.SECONDS)
            .build()

        return if (provider == "GEMINI") {
            if (geminiKey.isBlank()) {
                return AiReplyResult(false, "Gemini API Key belum diatur di AI Settings.")
            }
            val model = geminiModel.trim().ifBlank { "gemini-2.5-flash" }
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val contents = JSONArray()
            history.forEach { (role, content) ->
                contents.put(
                    JSONObject().apply {
                        put("role", if (role == "model") "model" else "user")
                        put("parts", JSONArray().put(JSONObject().put("text", content)))
                    }
                )
            }
            contents.put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                }
            )
            val bodyJson = JSONObject().put("contents", contents)
            val req = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", geminiKey)
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()

            try {
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return AiReplyResult(false, "Gemini HTTP ${resp.code}: ${extractJsonError(raw)}")
                    }
                    val root = JSONObject(raw)
                    val text = root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                        .orEmpty()
                    if (text.isBlank()) {
                        AiReplyResult(false, "Gemini mengembalikan respons kosong.")
                    } else {
                        AiReplyResult(true, text.trim(), "GEMINI", model)
                    }
                }
            } catch (e: Exception) {
                AiReplyResult(false, "Koneksi ke Gemini gagal: ${e.message}")
            }
        } else {
            if (customKey.isBlank()) {
                return AiReplyResult(false, "API Key provider kompatibel belum diatur di AI Settings.")
            }
            val base = customBaseUrl.trim().trimEnd('/')
            if (!SecurityUtils.isValidExternalUrl(base)) {
                return AiReplyResult(false, "Base URL provider AI tidak valid.")
            }
            val url = "$base/chat/completions"
            val messages = JSONArray()
            history.forEach { (role, content) ->
                messages.put(JSONObject().put("role", if (role == "model") "assistant" else "user").put("content", content))
            }
            messages.put(JSONObject().put("role", "user").put("content", prompt))
            val model = customModel.trim().ifBlank { "gpt-4o-mini" }
            val bodyJson = JSONObject()
                .put("model", model)
                .put("messages", messages)
            val req = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $customKey")
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()

            try {
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return AiReplyResult(false, "Provider HTTP ${resp.code}: ${extractJsonError(raw)}")
                    }
                    val root = JSONObject(raw)
                    val text = root.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content")
                        .orEmpty()
                    if (text.isBlank()) {
                        AiReplyResult(false, "Provider AI mengembalikan respons kosong.")
                    } else {
                        AiReplyResult(true, text.trim(), "OPENAI_COMPAT", model)
                    }
                }
            } catch (e: Exception) {
                AiReplyResult(false, "Koneksi ke provider AI gagal: ${e.message}")
            }
        }
    }

    private fun extractJsonError(raw: String): String {
        return try {
            val obj = JSONObject(raw)
            obj.optJSONObject("error")?.optString("message")
                ?.ifBlank { obj.optString("message") }
                ?: raw.take(180)
        } catch (_: Exception) {
            raw.take(180)
        }
    }
}
