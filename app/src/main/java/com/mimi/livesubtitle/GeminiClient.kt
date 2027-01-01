package com.mimi.livesubtitle

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

object GeminiClient {
    private val TRANSLATION_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash")
    private const val INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions"

    private val TIMESTAMP_REGEX = Regex(
        "\\b\\d{1,2}:\\d{2}(?::\\d{2})?(?:[.,]\\d{1,3})?(?:\\s*(?:-->|->|[-–—])\\s*\\d{1,2}:\\d{2}(?::\\d{2})?(?:[.,]\\d{1,3})?)?"
    )
    private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]*\\]")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    @Volatile private var translationCooldownUntilMs = 0L

    class TranslationQuotaException(val retryAfterMs: Long, detail: String) :
        IllegalStateException(detail)

    fun isTranslationCoolingDown(): Boolean =
        System.currentTimeMillis() < translationCooldownUntilMs

    fun translationCooldownRemainingMs(): Long =
        (translationCooldownUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)

    internal fun sanitizeSubtitle(raw: String): String {
        val text = raw
            .replace(TIMESTAMP_REGEX, " ")
            .replace(BRACKET_TAG_REGEX, " ")
            .replace("-->", " ")
            .replace(Regex("(?i)^(thai|ไทย|subtitle)\\s*:\\s*"), "")
            .replace(Regex("[*_`#]"), "")
            .replace("\r", " ")
            .replace("\n", " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        if (text.equals("SILENT", ignoreCase = true) || text.equals("NONE", ignoreCase = true)) {
            return ""
        }
        return text
    }

    /**
     * Ultra-fast Text-only SSE streaming translation using SenseVoice transcript + paired context.
     */
    suspend fun streamTranslateTextWithContext(
        apiKey: String,
        sourceText: String,
        contextPairs: List<String>,
        sceneSummary: String = "",
        customPrompt: String = "",
        onPartial: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
        val cleanSource = sourceText.trim()
        if (cleanSource.isBlank()) return@withContext ""

        val remaining = translationCooldownRemainingMs()
        if (remaining > 0L) {
            throw TranslationQuotaException(
                remaining,
                "พักโควต้าชั่วคราว เหลือ ${remaining / 1000}s"
            )
        }

        val recent = contextPairs.takeLast(6).joinToString("\n")
        val prompt = buildString {
            append("Translate the spoken Japanese/Chinese line into natural, colloquial, accurate Thai dialogue on a single line.\n")
            append("Rules: Write normal Thai without spaces between Thai words. No timestamps, no brackets, no labels, no explanations. Keep pronouns and tone consistent with the context.\n")
            if (sceneSummary.isNotBlank()) {
                append("\nScene memory:\n").append(sceneSummary.take(400)).append("\n")
            }
            if (recent.isNotBlank()) {
                append("\nRecent dialogue context (do not repeat):\n").append(recent).append("\n")
            }
            if (customPrompt.isNotBlank()) {
                append("\nStyle instructions:\n").append(customPrompt.take(2500)).append("\n")
            }
            append("\nSource: ").append(cleanSource)
            append("\nThai:")
        }

        var lastQuotaFailure: HttpStatusException? = null
        for (model in TRANSLATION_MODELS) {
            val payload = JSONObject()
                .put("model", model)
                .put("input", JSONArray().put(JSONObject().put("type", "text").put("text", prompt)))
                .put(
                    "generation_config",
                    JSONObject()
                        .put("temperature", 0.2)
                        .put("max_output_tokens", 120)
                )
                .put("stream", true)

            val request = Request.Builder()
                .url(INTERACTIONS_URL)
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("Api-Revision", "2026-05-20")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val body = response.body?.string().orEmpty()
                        if (response.code == 429) {
                            lastQuotaFailure = HttpStatusException(429, "TEXT_STREAM/$model: $body")
                            return@use
                        }
                        throw HttpStatusException(response.code, "TEXT_STREAM/$model: ${body.take(400)}")
                    }

                    val reader = response.body?.charStream()?.buffered()
                        ?: throw IOException("Streaming response body is empty")
                    val output = StringBuilder()
                    var pendingData = StringBuilder()
                    var lastPublished = ""

                    suspend fun consumeEvent(raw: String) {
                        if (raw.isBlank()) return
                        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
                        if (json.optString("event_type") == "error") {
                            val err = json.optJSONObject("error")
                            throw IllegalStateException("STREAM_ERROR: ${err?.optString("message") ?: raw.take(200)}")
                        }
                        val delta = json.optJSONObject("delta") ?: return
                        val piece = extractDeltaText(delta)
                        if (piece.isBlank()) return
                        output.append(piece)

                        val cleaned = sanitizeSubtitle(output.toString())
                        if (cleaned.isNotBlank() && cleaned != lastPublished) {
                            lastPublished = cleaned
                            onPartial(cleaned)
                        }
                    }

                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) {
                            consumeEvent(pendingData.toString())
                            pendingData = StringBuilder()
                        } else if (line.startsWith("data:")) {
                            if (pendingData.isNotEmpty()) pendingData.append('\n')
                            pendingData.append(line.substringAfter("data:").trimStart())
                        }
                    }
                    consumeEvent(pendingData.toString())

                    val finalClean = sanitizeSubtitle(output.toString())
                    if (finalClean.isBlank()) return@withContext ""
                    if (finalClean != lastPublished) {
                        onPartial(finalClean)
                    }
                    return@withContext finalClean
                }
            } catch (error: HttpStatusException) {
                if (error.statusCode == 429) {
                    lastQuotaFailure = error
                    continue
                }
                throw error
            }
        }

        val quotaError = lastQuotaFailure
        if (quotaError != null) {
            val delayMs = parseRetryDelayMs(quotaError.responseBody).coerceAtLeast(5 * 60 * 1000L)
            translationCooldownUntilMs = System.currentTimeMillis() + delayMs
            throw TranslationQuotaException(
                delayMs,
                "โควต้าเต็ม (HTTP 429) พักชั่วคราว ${delayMs / 60000} นาที"
            )
        }
        ""
    }

    suspend fun summarizeSceneContext(
        apiKey: String,
        recentPairs: List<String>,
        previousSummary: String
    ): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || recentPairs.isEmpty() || isTranslationCoolingDown()) return@withContext ""
        val prompt = buildString {
            append("Update a very short 3-line Thai scene memory for JP/ZH->TH live subtitle continuity.\n")
            append("Include only: 1) Speaker roles & Thai pronouns 2) Recurring names/terms 3) Current situation.\n")
            append("Under 60 words total. Return only the 3 lines.\n")
            if (previousSummary.isNotBlank()) {
                append("\nPrevious memory:\n").append(previousSummary)
            }
            append("\n\nLatest dialogue:\n").append(recentPairs.joinToString("\n"))
        }
        val payload = JSONObject()
            .put("model", TRANSLATION_MODELS.first())
            .put("input", JSONArray().put(JSONObject().put("type", "text").put("text", prompt)))
            .put(
                "generation_config",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("max_output_tokens", 120)
            )
        runCatching {
            postInteraction(apiKey, payload, "SCENE_MEMORY", TRANSLATION_MODELS.first())
        }.getOrDefault("")
    }

    private fun extractDeltaText(value: Any?): String {
        val found = StringBuilder()
        fun visit(node: Any?) {
            when (node) {
                is JSONObject -> {
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = node.opt(key)
                        if (key == "text" && child is String) found.append(child)
                        else visit(child)
                    }
                }
                is JSONArray -> for (i in 0 until node.length()) visit(node.opt(i))
            }
        }
        visit(value)
        return found.toString()
    }

    private class HttpStatusException(
        val statusCode: Int,
        val responseBody: String
    ) : IllegalStateException("HTTP_$statusCode: ${responseBody.take(400)}")

    private fun postInteraction(
        apiKey: String,
        payload: JSONObject,
        stage: String,
        model: String
    ): String {
        val request = Request.Builder()
            .url(INTERACTIONS_URL)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .header("Api-Revision", "2026-05-20")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw HttpStatusException(response.code, "$stage/$model: $body")
            }
            return extractText(JSONObject(body))
        }
    }

    internal fun parseRetryDelayMs(body: String): Long {
        val match = Regex(
            "retry in (?:(\\d+)h)?\\s*(?:(\\d+)m)?\\s*(?:(\\d+)s)?",
            RegexOption.IGNORE_CASE
        ).find(body) ?: return 60 * 60 * 1000L
        val hours = match.groupValues[1].toLongOrNull() ?: 0L
        val minutes = match.groupValues[2].toLongOrNull() ?: 0L
        val seconds = match.groupValues[3].toLongOrNull() ?: 0L
        return (hours * 3600L + minutes * 60L + seconds) * 1000L
    }

    private fun extractText(root: JSONObject): String {
        root.optString("output_text").takeIf { it.isNotBlank() }?.let { return it.trim() }
        val collected = mutableListOf<String>()
        val outputs = root.optJSONArray("outputs")
        if (outputs != null) {
            for (i in 0 until outputs.length()) {
                val item = outputs.optJSONObject(i) ?: continue
                item.optString("text").takeIf { it.isNotBlank() }?.let(collected::add)
                val content = item.optJSONArray("content")
                if (content != null) {
                    for (j in 0 until content.length()) {
                        content.optJSONObject(j)?.optString("text")
                            ?.takeIf { it.isNotBlank() }?.let(collected::add)
                    }
                }
            }
        }
        return collected.joinToString("\n").trim()
    }
}
