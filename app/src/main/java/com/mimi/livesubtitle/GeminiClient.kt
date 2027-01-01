package com.mimi.livesubtitle

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * คลาสส่วนกลางสำหรับเรียก Google Gemini API
 * อ่าน API Key จาก EncryptedSharedPreferences (SecureApiKeyStore)
 * ใช้ OkHttp สำหรับเครือข่าย และ org.json สำหรับ parse response
 */
object GeminiClient {

    private const val MODEL = "gemini-1.5-flash-latest"
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent"
    private val JSON_TYPE = MediaType.get("application/json") ?: MediaType.parse("application/json")

    private val client = OkHttpClient.Builder()
        .connectTimeout(10_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(20_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        .writeTimeout(10_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    /**
     * ส่งเสียง PCM ไป Gemini (แบบ blocking) เหมาะสำหรับเรียกจาก Thread ธรรมดา
     */
    fun sendAudio(context: Context, pcm: ByteArray, sampleRate: Int): String? {
        return withContext(Dispatchers.IO) {
            sendAudioSuspend(context, pcm, sampleRate)
        }
    }

    /**
     * ส่งเสียง PCM ไป Gemini (แบบ suspend) เหมาะสำหรับเรียกจาก Coroutine
     */
    suspend fun sendAudioSuspend(context: Context, pcm: ByteArray, sampleRate: Int): String? {
        val apiKey = SecureApiKeyStore.getApiKey() ?: run {
            Log.e("Sub7Live", "Gemini API key not found in secure storage")
            return null
        }

        val base64Audio = Base64.encodeToString(pcm, Base64.NO_WRAP)
        val jsonBody = buildRequestBody(base64Audio)

        val request = Request.Builder()
            .url("$BASE_URL?key=$apiKey")
            .post(RequestBody.create(jsonBody, JSON_TYPE))
            .build()

        return try {
            val response = client.newCall(request).execute()
            if (response.isSuccessful) {
                val body = response.body?.string() ?: return null
                extractText(body)
            } else {
                Log.e("Sub7Live", "Gemini error: ${response.code} ${response.message}")
                null
            }
        } catch (e: Exception) {
            Log.e("Sub7Live", "Gemini request failed", e)
            null
        }
    }

    private fun buildRequestBody(base64Audio: String): String {
        return """
        {
          "contents": [{
            "parts": [
              {
                "inline_data": {
                  "mime_type": "audio/pcm",
                  "data": "$base64Audio"
                }
              },
              {
                "text": "แปลงเสียงนี้เป็นข้อความภาษาไทย และถ้าเป็นภาษาอื่นให้แปลเป็นภาษาไทย แสดงเฉพาะข้อความที่แปลแล้วเท่านั้น ห้ามมีคำอธิบายเพิ่ม"
              }
            ]
          }]
        }
        """.trimIndent()
    }

    /**
     * แยกข้อความจาก response ของ Gemini ใช้ org.json แทน string indexing แบบหยาบ
     */
    private fun extractText(response: String): String? {
        return try {
            val json = JSONObject(response)
            val candidates = json.getJSONArray("candidates")
            if (candidates.length() == 0) return null
            val first = candidates.getJSONObject(0)
            val content = first.getJSONObject("content")
            val parts = content.getJSONArray("parts")
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.has("text")) {
                    return part.getString("text")
                }
            }
            null
        } catch (e: JSONException) {
            Log.e("Sub7Live", "Failed to parse Gemini response", e)
            null
        }
    }
}
