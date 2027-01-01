package com.mimi.livesubtitle

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

object SenseVoiceClient {
    const val DEFAULT_ENDPOINT = "https://54-66-213-155.sslip.io/v1/audio/transcriptions"
    const val DEFAULT_MODEL = "Sensvoice"

    private val TAG_REGEX = Regex("<\\|[^|>]*\\|>")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    fun cancelAll() {
        client.dispatcher.cancelAll()
    }

    suspend fun transcribe(
        endpoint: String,
        model: String,
        apiKey: String,
        pcm: ByteArray,
        sampleRate: Int
    ): String = withContext(Dispatchers.IO) {
        if (pcm.isEmpty()) return@withContext ""
        val url = endpoint.trim().ifBlank { DEFAULT_ENDPOINT }
        val modelName = model.trim().ifBlank { DEFAULT_MODEL }
        val wavBytes = pcmToWav(pcm, sampleRate)

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "audio.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("model", modelName)
            .addFormDataPart("response_format", "json")
            .build()

        val reqBuilder = Request.Builder()
            .url(url)
            .post(multipart)
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
        }

        client.newCall(reqBuilder.build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("ASR_HTTP_${response.code}: ${body.take(300)}")
            }
            val rawText = extractTranscript(body)
            cleanSenseVoiceText(rawText)
        }
    }

    private fun extractTranscript(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("{")) {
            val json = runCatching { JSONObject(trimmed) }.getOrNull()
            if (json != null) {
                return json.optString("text")
                    .ifBlank { json.optString("transcript") }
                    .ifBlank { json.optString("result") }
            }
        }
        return trimmed
    }

    internal fun cleanSenseVoiceText(raw: String): String {
        if (raw.isBlank()) return ""
        if (raw.contains("<|NOSPEECH|>", ignoreCase = true)) return ""
        val stripped = raw
            .replace(TAG_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        val meaningful = stripped.replace(Regex("[\\p{Punct}\\s。、！？…・]"), "")
        if (meaningful.isEmpty()) return ""
        return stripped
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
