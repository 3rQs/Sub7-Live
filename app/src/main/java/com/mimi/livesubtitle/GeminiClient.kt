package com.mimi.livesubtitle

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Gemini-Only Single Pipeline Client:
 * Direct 16 kHz Audio -> Context-Aware Thai SSE Streaming on gemini-3.5-flash-lite
 * with automatic fallback to gemini-3.8-flash on HTTP 429 and background scene memory.
 */
object GeminiClient {
    private const val ASR_MODEL = "gemini-transcribe-1"
    private val TRANSLATION_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash")
    private const val INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions"
    private const val SILENT_TOKEN = "[SILENT]"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile private var translationCooldownUntilMs = 0L
    @Volatile private var translationCooldownDetail = ""

    class TranslationQuotaException(val retryAfterMs: Long, detail: String) :
        IllegalStateException(detail)

    fun isTranslationCoolingDown(): Boolean =
        System.currentTimeMillis() < translationCooldownUntilMs

    fun translationCooldownRemainingMs(): Long =
        (translationCooldownUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)

    /**
     * Primary Gemini-Only method:
     * Streams natural, context-aware Thai subtitles directly from PCM audio in 1 round-trip.
     */
    suspend fun streamTranslateAudioDirect(
        apiKey: String,
        pcm: ByteArray,
        sampleRate: Int,
        context: List<String>,
        sceneSummary: String = "",
        customPrompt: String = "",
        onPartial: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
        require(pcm.isNotEmpty()) { "Audio segment is empty" }

        val remaining = translationCooldownRemainingMs()
        if (remaining > 0L) {
            throw TranslationQuotaException(
                remaining,
                "TRANSLATION_QUOTA_COOLDOWN: รออีก ${remaining / 1000}s ก่อนลองใหม่"
            )
        }

        val recent = context.takeLast(6).joinToString("\n")
        val instruction = buildString {
            append("You are a real-time Thai subtitle translator. ")
            append("Listen carefully to the audio clip, detect the spoken language automatically, and translate ONLY the spoken dialogue into natural, conversational, accurate Thai subtitles (1-2 concise lines). ")
            append("Match the speaker's tone, emotion, gender cues, pronouns, and relationship using both the voice and the dialogue context. ")
            append("Do not transcribe the source language, do not repeat previous subtitles, and do not add notes, labels, or markdown. ")
            append("CRITICAL: If the audio contains only silence, music, background noise, or unintelligible sound with no clear speech, output ONLY: $SILENT_TOKEN")
            if (sceneSummary.isNotBlank()) {
                append("\n\nScene memory (characters, pronouns, context):\n")
                append(sceneSummary.take(400))
            }
            if (recent.isNotBlank()) {
                append("\n\nRecent Thai subtitles (for continuity only; do not repeat):\n")
                append(recent)
            }
            if (customPrompt.isNotBlank()) {
                append("\n\nAdditional user instructions:\n")
                append(customPrompt.take(3000))
            }
            append("\n\nReturn only the Thai subtitle (or $SILENT_TOKEN).")
        }

        val audioObj = JSONObject()
            .put("type", "audio")
            .put("mime_type", "audio/wav")
            .put("data", Base64.encodeToString(pcmToWav(pcm, sampleRate), Base64.NO_WRAP))

        var lastQuotaFailure: HttpStatusException? = null
        for (model in TRANSLATION_MODELS) {
            val payload = JSONObject()
                .put("model", model)
                .put(
                    "input",
                    JSONArray()
                        .put(audioObj)
                        .put(JSONObject().put("type", "text").put("text", instruction))
                )
                .put(
                    "generation_config",
                    JSONObject()
                        .put("temperature", 0.2)
                        .put("max_output_tokens", 160)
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
                            lastQuotaFailure = HttpStatusException(429, "DIRECT_STREAM/$model: $body")
                            return@use
                        }
                        throw HttpStatusException(response.code, "DIRECT_STREAM/$model: ${body.take(500)}")
                    }

                    val reader = response.body?.charStream()?.buffered()
                        ?: throw IOException("Streaming response body is empty")
                    val output = StringBuilder()
                    var pendingData = StringBuilder()
                    var lastPublishedLength = 0

                    suspend fun consumeEvent(raw: String) {
                        if (raw.isBlank()) return
                        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
                        if (json.optString("event_type") == "error") {
                            val err = json.optJSONObject("error")
                            throw IllegalStateException("STREAM_API_ERROR: ${err?.optString("message") ?: raw.take(300)}")
                        }
                        val delta = json.optJSONObject("delta") ?: return
                        val piece = extractDeltaText(delta)
                        if (piece.isBlank()) return
                        output.append(piece)
                        val current = output.toString().trimStart()
                        if (current.startsWith("[SILENT", ignoreCase = true) || current.startsWith("SILENT", ignoreCase = true)) {
                            return
                        }
                        if (current.length - lastPublishedLength >= 6 ||
                            current.lastOrNull()?.let { it in listOf(' ', '!', '?', '.', '。', '！', '？') } == true
                        ) {
                            lastPublishedLength = current.length
                            onPartial(current)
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

                    val finalText = output.toString().trim()
                    if (finalText.isBlank() ||
                        finalText.contains(SILENT_TOKEN, ignoreCase = true) ||
                        finalText.equals("SILENT", ignoreCase = true)
                    ) {
                        return@withContext ""
                    }
                    onPartial(finalText)
                    return@withContext finalText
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
            translationCooldownDetail = quotaError.responseBody.take(300)
            throw TranslationQuotaException(
                delayMs,
                "TRANSLATION_QUOTA_EXCEEDED: ทุกโมเดลสำรองตอบ HTTP_429; พักการส่งคำขอ ${delayMs / 60000} นาที"
            )
        }
        ""
    }

    /**
     * Lightweight background call to maintain a 3-line scene memory for pronoun & term consistency.
     */
    suspend fun summarizeSceneContext(
        apiKey: String,
        recentLines: List<String>,
        previousSummary: String
    ): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || recentLines.isEmpty() || isTranslationCoolingDown()) return@withContext ""
        val prompt = buildString {
            append("Update a very short 3-line Thai scene memory for live subtitle continuity.\n")
            append("Include only: 1) Speaker roles & Thai pronouns used 2) Recurring names/terms 3) Current situation.\n")
            append("Be ultra-concise (under 60 words total). Return only the 3 lines.\n")
            if (previousSummary.isNotBlank()) {
                append("\nPrevious memory:\n").append(previousSummary)
            }
            append("\n\nLatest translated lines:\n").append(recentLines.joinToString("\n"))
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

    suspend fun transcribeAudio(apiKey: String, pcm: ByteArray, sampleRate: Int): String =
        withContext(Dispatchers.IO) {
            require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
            require(pcm.isNotEmpty()) { "Audio segment is empty" }
            val audio = JSONObject()
                .put("type", "audio")
                .put("mime_type", "audio/wav")
                .put("data", Base64.encodeToString(pcmToWav(pcm, sampleRate), Base64.NO_WRAP))
            val payload = JSONObject()
                .put("model", ASR_MODEL)
                .put("input", JSONArray().put(audio))
                .put(
                    "generation_config",
                    JSONObject().put("transcription_config", JSONObject().put("mode", JSONObject().put("type", "verbatim")))
                )
            val result = postInteraction(apiKey, payload, "ASR", ASR_MODEL)
            result.ifBlank { throw IllegalStateException("ASR returned an empty transcript") }
        }

    suspend fun translateAudioDirect(
        apiKey: String,
        pcm: ByteArray,
        sampleRate: Int,
        customPrompt: String = ""
    ): String = streamTranslateAudioDirect(
        apiKey = apiKey,
        pcm = pcm,
        sampleRate = sampleRate,
        context = emptyList(),
        sceneSummary = "",
        customPrompt = customPrompt,
        onPartial = {}
    )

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
    ) : IllegalStateException("HTTP_$statusCode: ${responseBody.take(500)}")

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

        var lastFailure: Exception? = null
        repeat(3) { attempt ->
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val failure = HttpStatusException(response.code, "$stage/$model: $body")
                        if (response.code == 429 || (response.code in 400..499 && response.code != 408)) {
                            throw failure
                        }
                        if (attempt == 2) throw failure
                        lastFailure = failure
                    } else {
                        val root = JSONObject(body)
                        val result = extractText(root)
                        if (result.isBlank()) {
                            val status = root.optString("status", "unknown")
                            throw IllegalStateException("$stage EMPTY_RESPONSE: status=$status, model=$model")
                        }
                        return result
                    }
                }
            } catch (error: IOException) {
                lastFailure = error
                if (attempt == 2) throw error
            }
            Thread.sleep(500L * (1L shl attempt))
        }
        throw lastFailure ?: IllegalStateException("$stage/$model REQUEST_FAILED: retries exhausted")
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

        val steps = root.optJSONArray("steps")
        if (steps != null) {
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                val contents = step.optJSONArray("content") ?: continue
                for (j in 0 until contents.length()) {
                    val item = contents.optJSONObject(j) ?: continue
                    item.optString("text").takeIf { it.isNotBlank() }?.let(collected::add)
                }
            }
        }

        if (collected.isNotEmpty()) return collected.joinToString("\n").trim()

        val candidates = root.optJSONArray("candidates")
        val parts = candidates?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                parts.optJSONObject(i)?.optString("text")
                    ?.takeIf { it.isNotBlank() }?.let(collected::add)
            }
        }
        return collected.joinToString("\n").trim()
    }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val output = ByteArrayOutputStream(44 + pcm.size)
        fun writeInt(value: Int) {
            output.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
        }
        fun writeShort(value: Int) {
            output.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array())
        }
        output.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeInt(36 + pcm.size)
        output.write("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        writeInt(16)
        writeShort(1)
        writeShort(1)
        writeInt(sampleRate)
        writeInt(sampleRate * 2)
        writeShort(2)
        writeShort(16)
        output.write("data".toByteArray(Charsets.US_ASCII))
        writeInt(pcm.size)
        output.write(pcm)
        return output.toByteArray()
    }
}
