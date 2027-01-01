package com.mimi.livesubtitle

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Two-stage speech pipeline:
 * 1) Gemini Transcribe 1 performs source-language ASR.
 * 2) Gemini 3.8 Flash translates the transcript into Thai.
 */
object GeminiClient {
    private const val TAG = "GeminiClient"
    private const val ASR_MODEL = "gemini-transcribe-1"
    private const val TRANSLATION_MODEL = "gemini-3.8-flash"
    private const val INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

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

            val result = postInteraction(apiKey, payload, "ASR")
            result.ifBlank { throw IllegalStateException("ASR returned an empty transcript") }
        }

    suspend fun translateText(
        apiKey: String,
        transcript: String,
        context: List<String>
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
        require(transcript.isNotBlank()) { "Transcript is empty" }

        val recent = context.takeLast(4).joinToString("\n")
        val prompt = buildString {
            append("Detect the source language automatically; Japanese and Chinese are common priority languages, but support any language. Translate into natural, accurate Thai. ")
            append("Preserve meaning, emotion, speaker intent, names, domain terminology, pronouns, honorifics, and relationships. ")
            append("and relationships. Do not add details or omit spoken meaning. ")
            append("Use the preceding Thai lines only as context for consistency; do not repeat them. ")
            append("\nPrevious Thai context:\n")
            append(if (recent.isBlank()) "(none)" else recent)
            append("\n\nSource transcript (language detected from the text):\n")
            append(transcript)
            append("\n\nReturn only the Thai translation. No explanations, labels, or markdown.")
        }
        val payload = JSONObject()
            .put("model", TRANSLATION_MODEL)
            .put("input", JSONArray().put(JSONObject()
                .put("type", "text")
                .put("text", prompt)))
            .put("generation_config", JSONObject()
                .put("temperature", 0.2))

        val result = postInteraction(apiKey, payload, "TRANSLATION")
        result.ifBlank { throw IllegalStateException("Translation returned empty text") }
    }

    private fun postInteraction(apiKey: String, payload: JSONObject, stage: String): String {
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
                        val retryable = response.code == 429 || response.code in 500..599
                        val failure = IllegalStateException("$stage HTTP_${response.code}: ${body.take(500)}")
                        if (!retryable || attempt == 2) throw failure
                        lastFailure = failure
                    } else {
                        val result = extractText(JSONObject(body))
                        if (result.isBlank()) throw IllegalStateException("$stage EMPTY_RESPONSE: no text returned")
                        return result
                    }
                }
            } catch (error: Exception) {
                lastFailure = error
                val message = error.message.orEmpty()
                if (attempt == 2 || (message.contains("HTTP_4") && !message.contains("HTTP_429"))) throw error
            }
            Thread.sleep(500L * (1L shl attempt))
        }
        throw lastFailure ?: IllegalStateException("$stage REQUEST_FAILED: retries exhausted")
    }

    private fun extractText(root: JSONObject): String {
        root.optString("output_text").takeIf { it.isNotBlank() }?.let { return it.trim() }

        val collected = mutableListOf<String>()
        val outputs = root.optJSONArray("outputs")
        if (outputs != null) {
            for (i in 0 until outputs.length()) {
                val item = outputs.optJSONObject(i) ?: continue
                item.optString("text").takeIf { it.isNotBlank() }?.let(collected::add)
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
