package com.mimi.livesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GeminiResponseParserTest {

    private val parser = GeminiResponseParser()

    @Test
    fun `should extract text from valid Gemini response`() {
        val response = """
        {
          "candidates": [{
            "content": {
              "parts": [
                {
                  "text": "สวัสดีครับ"
                }
              ]
            }
          }]
        }
        """.trimIndent()

        val result = parser.parse(response)
        assertEquals("สวัสดีครับ", result)
    }

    @Test
    fun `should return null when no candidates`() {
        val response = """{"candidates":[]}"""
        val result = parser.parse(response)
        assertNull(result)
    }

    @Test
    fun `should return null when no text part`() {
        val response = """
        {
          "candidates": [{
            "content": {
              "parts": [
                {
                  "inline_data": {
                    "mime_type": "image/png",
                    "data": "base64data"
                  }
                }
              ]
            }
          }]
        }
        """.trimIndent()

        val result = parser.parse(response)
        assertNull(result)
    }

    @Test
    fun `should return null on malformed JSON`() {
        val response = "not valid json"
        val result = parser.parse(response)
        assertNull(result)
    }

    @Test
    fun `should extract text from response with multiple parts`() {
        val response = """
        {
          "candidates": [{
            "content": {
              "parts": [
                {
                  "inline_data": {
                    "mime_type": "audio/pcm",
                    "data": "base64audio"
                  }
                },
                {
                  "text": "นี่คือข้อความซับไตเติล"
                }
              ]
            }
          }]
        }
        """.trimIndent()

        val result = parser.parse(response)
        assertEquals("นี่คือข้อความซับไตเติล", result)
    }

    @Test
    fun `should return null on empty response`() {
        val result = parser.parse("")
        assertNull(result)
    }
}
