package com.mimi.livesubtitle

import java.net.HttpURLConnection

/**
 * คลาสช่วยเรียก Google Gemini API (ไว้ใช้หากต้องการแยกเป็นส่วนกลาง)
 * ปัจจุบัน AudioCaptureService เรียก Gemini โดยตรงแล้ว
 */
object GeminiClient {

    fun sendAudio(apiKey: String, pcm: ByteArray, sampleRate: Int): String? {
        val base64Audio = android.util.Base64.encodeToString(pcm, android.util.Base64.NO_WRAP)
        val json = """
        {
          "contents": [{
            "parts": [{
              "inline_data": {
                "mime_type": "audio/pcm",
                "data": "$base64Audio"
              }
            },
            {
              "text": "แปลงเสียงนี้เป็นข้อความภาษาไทย และถ้าเป็นภาษาอื่นให้แปลเป็นภาษาไทย แสดงเฉพาะข้อความที่แปลแล้วเท่านั้น"
            }]
          }]
        }
        """

        return try {
            val url = java.net.URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash-latest:generateContent?key=$apiKey")
            val connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            connection.outputStream.use { it.write(json.toByteArray()) }

            if (connection.responseCode == 200) {
                val response = connection.inputStream.bufferedReader().readText()
                extractText(response)
            } else {
                null
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun extractText(response: String): String? {
        val start = response.indexOf("\"text\":\"")
        if (start == -1) return null
        val textStart = start + "\"text\":\"".length"
        val end = response.indexOf('"', textStart)
        return if (end == -1) response.substring(textStart) else response.substring(textStart, end)
    }
}
