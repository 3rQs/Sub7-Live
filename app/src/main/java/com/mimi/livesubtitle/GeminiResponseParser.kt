package com.mimi.livesubtitle

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * แยกข้อความจาก response ของ Gemini API
 * ทดสอบได้แบบ standalone โดยไม่ต้องพึ่ง network หรือ Android Context
 */
class GeminiResponseParser {

    fun parse(response: String): String? {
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
            null
        }
    }
}
