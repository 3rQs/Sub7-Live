package com.mimi.livesubtitle

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GeminiLiveTranslationClient(
    private val apiKey: String,
    private val customPrompt: String,
    private val onSourceText: (String) -> Unit,
    private val onTranslatedText: (String) -> Unit,
    private val onTurnComplete: () -> Unit,
    private val onStatus: (String, String) -> Unit
) : Closeable {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val opened = CountDownLatch(1)
    private val setupComplete = CountDownLatch(1)
    private val failure = AtomicReference<String?>(null)
    @Volatile private var socket: WebSocket? = null
    private val pendingAudio = ByteArrayOutputStream()
    private val audioLock = Any()

    fun connect() {
        require(apiKey.isNotBlank()) { "Gemini API Key is missing" }
        val websocketUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
            .toHttpUrl().newBuilder().addQueryParameter("key", apiKey).build()
        val request = Request.Builder().url(websocketUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.countDown()
                val setup = JSONObject().put("setup", JSONObject()
                    .put("model", "models/gemini-4-live-translate")
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", org.json.JSONArray().put("AUDIO"))
                        .put("translationConfig", JSONObject()
                            .put("targetLanguageCode", "th")
                            .put("echoTargetLanguage", false))
                    )
                )
                if (customPrompt.isNotBlank()) {
                    setup.getJSONObject("setup").put(
                        "systemInstruction",
                        JSONObject().put("parts", org.json.JSONArray().put(
                            JSONObject().put("text", customPrompt.take(2000))
                        ))
                    )
                }
                webSocket.send(setup.toString())
                onStatus("LIVE_SETUP_SENT", "ส่งค่าเริ่มต้น Gemini Live Translate แล้ว")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val root = JSONObject(text)
                    if (root.has("setupComplete")) {
                        setupComplete.countDown()
                        onStatus("LIVE_CONNECTED", "Gemini Live Translate พร้อมรับเสียง")
                        return
                    }
                    root.optJSONObject("error")?.let {
                        val message = it.optString("message", "Unknown Live API error")
                        failure.set(message)
                        onStatus("LIVE_API_ERROR", message.take(500))
                        return
                    }
                    val content = root.optJSONObject("serverContent") ?: return
                    content.optJSONObject("inputTranscription")?.optString("text")
                        ?.takeIf { it.isNotBlank() }?.let(onSourceText)
                    content.optJSONObject("outputTranscription")?.optString("text")
                        ?.takeIf { it.isNotBlank() }?.let(onTranslatedText)
                    if (content.optBoolean("turnComplete", false)) onTurnComplete()
                } catch (error: Exception) {
                    onStatus("LIVE_PARSE_ERROR", error.message ?: error.javaClass.simpleName)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = "HTTP_\${response?.code ?: 0}: \${t.message ?: t.javaClass.simpleName}"
                failure.set(detail)
                opened.countDown()
                setupComplete.countDown()
                onStatus("LIVE_SOCKET_ERROR", detail.take(500))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onStatus("LIVE_CLOSED", "WebSocket ปิด: $code \${reason.take(200)}")
            }
        })

        if (!opened.await(20, TimeUnit.SECONDS)) error("LIVE_CONNECT_TIMEOUT")
        failure.get()?.let { error("LIVE_CONNECT_FAILED: $it") }
        if (!setupComplete.await(20, TimeUnit.SECONDS)) {
            failure.get()?.let { error("LIVE_SETUP_FAILED: $it") }
            error("LIVE_SETUP_TIMEOUT")
        }
        failure.get()?.let { error("LIVE_SETUP_FAILED: $it") }
    }

    fun sendPcm44100(pcm: ByteArray) {
        val active = socket ?: error("LIVE_SOCKET_NOT_CONNECTED")
        val converted = resample44100To16000(pcm)
        synchronized(audioLock) {
            pendingAudio.write(converted)
            val bytes = pendingAudio.toByteArray()
            val frameBytes = 3200 // exactly 100 ms at 16 kHz mono PCM16
            var offset = 0
            while (bytes.size - offset >= frameBytes) {
                val frame = bytes.copyOfRange(offset, offset + frameBytes)
                val audio = JSONObject()
                    .put("data", Base64.encodeToString(frame, Base64.NO_WRAP))
                    .put("mimeType", "audio/pcm;rate=16000")
                val message = JSONObject().put("realtimeInput", JSONObject().put("audio", audio))
                if (!active.send(message.toString())) error("LIVE_SOCKET_SEND_FAILED")
                offset += frameBytes
            }
            pendingAudio.reset()
            if (offset < bytes.size) pendingAudio.write(bytes, offset, bytes.size - offset)
        }
    }

    private fun resample44100To16000(input: ByteArray): ByteArray {
        val sampleCount = input.size / 2
        if (sampleCount == 0) return ByteArray(0)
        val samples = ShortArray(sampleCount)
        val buffer = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN)
        for (i in samples.indices) samples[i] = buffer.short
        val outputCount = (sampleCount.toLong() * 16000L / 44100L).toInt()
        val output = ByteBuffer.allocate(outputCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outputCount) {
            val position = i.toDouble() * 44100.0 / 16000.0
            val left = position.toInt().coerceIn(0, sampleCount - 1)
            val right = (left + 1).coerceAtMost(sampleCount - 1)
            val fraction = position - left
            val value = (samples[left] * (1.0 - fraction) + samples[right] * fraction)
                .toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output.putShort(value.toShort())
        }
        return output.array()
    }

    override fun close() {
        socket?.close(1000, "Capture stopped")
        socket = null
        client.dispatcher.executorService.shutdown()
    }
}
