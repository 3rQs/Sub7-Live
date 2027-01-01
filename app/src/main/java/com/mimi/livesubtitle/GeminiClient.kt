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
 * Two-stage speech pipeline:
 * 1) Gemini Transcribe 1 performs source-language ASR.
 * 2) Translation prefers the higher-quota Flash-Lite model and falls back to Flash.
 */
object GeminiClient {
    private const val ASR_MODEL = "gemini-transcribe-1"
    private val TRANSLATION_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash")
    private const val INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions"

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

    suspend fun transcribeAudio(apiKey: String, pcm: ByteArray, sampleRate: Int): String =
        withContext(Dispatchers.IO) {
            require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
            require(pcm.isNotEmpty()) { "Audio segment is empty" }

            val audio = JSONObject()
                .put("type", "audio")
                .put("mime_type", "audio/wav")
                .put("data", Base64.encodeToString(pcmToWav(pcm, sampleRate), Base64.NO_WRAP))
            val transcriptionConfig = JSONObject()
                .put("mode", JSONObject().put("type", "verbatim"))
            val payload = JSONObject()
                .put("model", ASR_MODEL)
                .put("input", JSONArray().put(audio))
                .put("generation_config", JSONObject()
                    .put("transcription_config", transcriptionConfig))

            val result = postInteraction(apiKey, payload, "ASR", ASR_MODEL)
            result.ifBlank { throw IllegalStateException("ASR returned an empty transcript") }
        }

    suspend fun translateAudioDirect(
        apiKey: String,
        pcm: ByteArray,
        sampleRate: Int,
        customPrompt: String = ""
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
        require(pcm.isNotEmpty()) { "Audio segment is empty" }
        val instruction = buildString {
            append("Listen to the supplied audio. Identify the spoken language automatically and translate all audible speech into natural, accurate Thai. ")
            append("Return only the Thai translation. Do not transcribe the source, add explanations, or invent missing speech. ")
            if (customPrompt.isNotBlank()) append("Additional translation instructions: ").append(customPrompt.take(2000))
        }
        val audio = JSONObject()
            .put("type", "audio")
            .put("mime_type", "audio/wav")
            .put("data", Base64.encodeToString(pcmToWav(pcm, sampleRate), Base64.NO_WRAP))
        val payload = JSONObject()
            .put("model", "gemini-3.8-flash")
            .put("input", JSONArray()
                .put(audio)
                .put(JSONObject().put("type", "text").put("text", instruction)))
            .put("generation_config", JSONObject().put("temperature", 0.2))
        postInteraction(apiKey, payload, "DIRECT_AUDIO_TRANSLATION", "gemini-3.8-flash")
    }

    suspend fun streamTranslateText(
        apiKey: String,
        transcript: String,
        context: List<String>,
        customPrompt: String = "",
        onPartial: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
        require(transcript.isNotBlank()) { "Transcript is empty" }
        val remaining = translationCooldownRemainingMs()
        if (remaining > 0L) throw TranslationQuotaException(
            remaining, "TRANSLATION_QUOTA_COOLDOWN: รออีก ${remaining / 1000}s ก่อนลองใหม่"
        )
        val recent = context.takeLast(3).joinToString("\n")
        val prompt = buildString {
            append("Detect the source language automatically and translate into natural, accurate Thai. ")
            append("Preserve meaning, names, emotion, speaker intent and terminology. Do not repeat previous lines. ")
            if (customPrompt.isNotBlank()) append("Additional instructions: ").append(customPrompt.take(4000)).append(" ")
            append("\nPrevious Thai context:\n").append(if (recent.isBlank()) "(none)" else recent)
            append("\n\nSource transcript:\n").append(transcript)
            append("\n\nReturn only the Thai translation.")
        }
        val payload = JSONObject()
            .put("model", TRANSLATION_MODELS.first())
            .put("input", JSONArray().put(JSONObject().put("type", "text").put("text", prompt)))
            .put("generation_config", JSONObject().put("temperature", 0.2))
            .put("stream", true)
        val request = Request.Builder()
            .url(INTERACTIONS_URL)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .header("Api-Revision", "2026-05-20")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val body = response.body?.string().orEmpty()
                if (response.code == 429) {
                    val delayMs = parseRetryDelayMs(body).coerceAtLeast(5 * 60 * 1000L)
                    translationCooldownUntilMs = System.currentTimeMillis() + delayMs
                    translationCooldownDetail = body.take(300)
                    throw TranslationQuotaException(delayMs, "STREAM_TRANSLATION_HTTP_429: ${body.take(300)}")
                }
                throw HttpStatusException(response.code, "STREAM_TRANSLATION: ${body.take(500)}")
            }
            val reader = response.body?.charStream()?.buffered()
                ?: throw IOException("Streaming response body is empty")
            val output = StringBuilder()
            var pendingData = StringBuilder()
            var lastPublishedLength = 0
            fun consumeEvent(raw: String) {
                if (raw.isBlank()) return
                val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
                val eventType = json.optString("event_type")
                if (eventType == "error") {
                    val err = json.optJSONObject("error")
                    throw IllegalStateException("STREAM_API_ERROR: ${err?.optString("message") ?: raw.take(300)}")
                }
                val delta = json.optJSONObject("delta") ?: return
                val piece = extractDeltaText(delta)
                if (piece.isBlank()) return
                output.append(piece)
                val current = output.toString()
                if (current.length - lastPublishedLength >= 8 || current.lastOrNull() in listOf('。','！','？','!','?','.')) {
                    lastPublishedLength = current.length
                    kotlinx.coroutines.runBlocking { onPartial(current) }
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
            if (finalText.isBlank()) throw IllegalStateException("STREAM_TRANSLATION_EMPTY: ไม่ได้รับ text delta จาก API")
            onPartial(finalText)
            finalText
        }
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

    suspend fun translateText(
        apiKey: String,
        transcript: String,
        context: List<String>,
        customPrompt: String = ""
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
        require(transcript.isNotBlank()) { "Transcript is empty" }

        val remaining = translationCooldownRemainingMs()
        if (remaining > 0L) {
            throw TranslationQuotaException(
                remaining,
                "TRANSLATION_QUOTA_COOLDOWN: รออีก ${remaining / 1000}s ก่อนลองใหม่"
            )
        }

        val recent = context.takeLast(3).joinToString("\n")
        val prompt = buildString {
            append("Detect the source language automatically; Japanese and Chinese are common priority languages, but support any language. Translate into natural, accurate Thai. ")
            append("Preserve meaning, emotion, speaker intent, names, domain terminology, pronouns, honorifics, and relationships. ")
            append("Do not add details or omit spoken meaning. ")
            if (customPrompt.isNotBlank()) {
                append("Additional user translation instructions (follow unless they conflict with accuracy): ")
                append(customPrompt.take(4000))
                append(" ")
            }
            append("Use the preceding Thai lines only as context for consistency; do not repeat them. ")
            append("\nPrevious Thai context:\n")
            append(if (recent.isBlank()) "(none)" else recent)
            append("\n\nSource transcript (language detected from the text):\n")
            append(transcript)
            append("\n\nReturn only the Thai translation. No explanations, labels, or markdown.")
        }
        val payload = JSONObject()
            .put("input", JSONArray().put(JSONObject()
                .put("type", "text")
                .put("text", prompt)))
            .put("generation_config", JSONObject().put("temperature", 0.2))

        var lastQuotaFailure: HttpStatusException? = null
        for (model in TRANSLATION_MODELS) {
            try {
                val result = postInteraction(apiKey, JSONObject(payload.toString()).put("model", model), "TRANSLATION", model)
                if (result.isNotBlank()) return@withContext result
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
                "TRANSLATION_QUOTA_EXCEEDED: ทุกโมเดลสำรองตอบ HTTP_429; พักการส่งคำขอ ${delayMs / 60000} นาที. ${translationCooldownDetail}"
            )
        }
        throw IllegalStateException("TRANSLATION_FAILED: ไม่มีโมเดลแปลภาษาที่ส่งผลลัพธ์ได้")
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
                        // A 429 is a quota/rate-limit signal, not a transient server error.
                        // Never hammer the same model with immediate retries.
                        if (response.code == 429 || response.code in 400..499 && response.code != 408) {
                            throw failure
                        }
                        if (attempt == 2) throw failure
                        lastFailure = failure
                    } else {
                        val root = JSONObject(body)
                        val result = extractText(root)
                        if (result.isBlank()) {
                            val status = root.optString("status", "unknown")
                            throw IllegalStateException("$stage EMPTY_RESPONSE: status=$status, model=$model, keys=${root.keys().asSequence().toList()}")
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
