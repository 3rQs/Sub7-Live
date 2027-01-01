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

object GeminiClient {
    private const val TAG = "GeminiClient"
    private const val MODEL = "gemini-2.5-flash"
    private val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

    suspend fun translateAudio(apiKey: String, pcm: ByteArray, sampleRate: Int, context: List<String>): String? =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank() || pcm.isEmpty()) return@withContext null
            val recent = context.takeLast(3).joinToString("\n")
            val prompt = "You are an expert dialogue subtitle translator. Detect the spoken source language " +
                "automatically, prioritizing Japanese and Chinese. Translate the new audio into natural, " +
                "idiomatic Thai only. Preserve dialogue context, speaker intent and emotion, including " +
                "anger, sarcasm, sadness, pleading, humor and teasing. Keep names, pronouns, honorifics " +
                "and relationships consistent. Previous lines are already-translated Thai context; use " +
                "them only to resolve references and tone, and do not repeat them:\n" +
                (if (recent.isBlank()) "(no previous context)" else recent) +
                "\nReturn only the Thai subtitle for the new audio. No source text, bilingual output, " +
                "language labels, explanations or markdown. Do not invent dialogue."
            val parts = JSONArray()
                .put(JSONObject().put("text", prompt))
                .put(JSONObject().put("inline_data", JSONObject()
                    .put("mime_type", "audio/wav")
                    .put("data", Base64.encodeToString(pcmToWav(pcm, sampleRate), Base64.NO_WRAP))))
            val payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", JSONObject().put("temperature", 0.2))
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent?key=" + apiKey)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        Log.e(TAG, "Gemini HTTP " + response.code + ": " + body.take(1000))
                        return@withContext null
                    }
                    val partsOut = JSONObject(body).optJSONArray("candidates")
                        ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                        ?: return@withContext null
                    val result = buildString {
                        for (i in 0 until partsOut.length()) {
                            val value = partsOut.optJSONObject(i)?.optString("text").orEmpty()
                            if (value.isNotBlank()) {
                                if (isNotEmpty()) append("\n")
                                append(value)
                            }
                        }
                    }.trim()
                    result.takeIf { it.isNotBlank() }
                }
            } catch (error: Exception) {
                Log.e(TAG, "Gemini translation request failed", error)
                null
            }
        }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val output = ByteArrayOutputStream(44 + pcm.size)
        fun writeInt(v: Int) { output.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun writeShort(v: Int) { output.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()) }
        output.write("RIFF".toByteArray(Charsets.US_ASCII)); writeInt(36 + pcm.size)
        output.write("WAVEfmt ".toByteArray(Charsets.US_ASCII)); writeInt(16)
        writeShort(1); writeShort(1); writeInt(sampleRate); writeInt(sampleRate * 2)
        writeShort(2); writeShort(16); output.write("data".toByteArray(Charsets.US_ASCII))
        writeInt(pcm.size); output.write(pcm)
        return output.toByteArray()
    }
}
