package com.mimi.livesubtitle

import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaProjection
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.io.File
import java.io.FileWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class AudioCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var isRunning = false
    private var logFilePath: String? = null
    private var geminiApiKey: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("result_code", android.app.Activity.RESULT_CANCELED) ?: android.app.Activity.RESULT_CANCELED
        val data = intent?.getParcelableExtra<Intent>("media_projection_data")
        logFilePath = intent?.getStringExtra("log_file_path")
        geminiApiKey = intent?.getStringExtra("gemini_api_key")

        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = manager.getMediaProjection(resultCode, data)

        startForeground(1, buildNotification("Sub7-Live Subtitle", "กำลังจับเสียงระบบ..."))

        if (mediaProjection != null) {
            startAudioCapture()
        }
        return android.app.Service.START_STICKY
    }

    private fun startAudioCapture() {
        isRunning = true
        val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

        audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
            .setAudioFormat(sampleRate, channelConfig, audioFormat)
            .setBufferSizeInBytes(minBufferSize * 2)
            .setPlaybackCaptureConfig(config)
            .build()

        audioRecord!!.startRecording()

        captureThread = thread(name = "AudioCaptureThread", isDaemon = true) {
            val buffer = ByteArray(minBufferSize * 2)
            while (isRunning && audioRecord != null) {
                val read = audioRecord!!.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val pcmData = java.util.Arrays.copyOf(buffer, read)
                    sendAudioToGemini(pcmData, sampleRate)
                }
            }
            audioRecord!!.stop()
            audioRecord!!.release()
        }
    }

    private fun sendAudioToGemini(pcm: ByteArray, sampleRate: Int) {
        if (geminiApiKey == null || geminiApiKey == "[GEMINI_API_KEY]") {
            Log.e("Sub7Live", "Gemini API key not set")
            return
        }

        val base64Audio = Base64.encodeToString(pcm, Base64.NO_WRAP)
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
              "text": "แปลงเสียงนี้เป็นข้อความภาษาไทย และถ้าเป็นภาษาอื่นให้แปลเป็นภาษาไทย แสดงเฉพาะข้อความที่แปลแล้วเท่านั้น ห้ามมีคำอธิบายเพิ่ม"
            }]
          }]
        }
        """

        thread(name = "GeminiSender", isDaemon = true) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash-latest:generateContent?key=$geminiApiKey")
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.connectTimeout = 10000
                connection.readTimeout = 15000
                connection.outputStream.use { it.write(json.toByteArray()) }

                val responseCode = connection.responseCode
                if (responseCode == 200) {
                    val response = connection.inputStream.bufferedReader().readText()
                    val text = extractTextFromGeminiResponse(response)
                    if (text.isNotEmpty()) {
                        mainHandler.post {
                            broadcastSubtitle(text)
                        }
                        appendLog(text)
                    }
                } else {
                    Log.e("Sub7Live", "Gemini error: $responseCode")
                }
            } catch (e: Exception) {
                Log.e("Sub7Live", "Gemini request failed", e)
            }
        }
    }

    private fun extractTextFromGeminiResponse(response: String): String {
        val start = response.indexOf("\"text\":\"")
        if (start == -1) return ""
        val textStart = start + "\"text\":\".length"
        val end = response.indexOf('"', textStart)
        return if (end == -1) response.substring(textStart) else response.substring(textStart, end)
    }

    private fun broadcastSubtitle(text: String) {
        val intent = android.content.Intent("com.mimi.livesubtitle.NEW_SUBTITLE")
        intent.putExtra("subtitle_text", text)
        sendBroadcast(intent)
    }

    private fun appendLog(text: String) {
        logFilePath?.let { path ->
            try {
                FileWriter(File(path), true).use { it.append(text + "\n") }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun buildNotification(title: String, content: String): android.app.Notification {
        val channelId = "sub7live_capture_channel"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(channelId, "Sub7-Live Capture", android.app.NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        captureThread?.interrupt()
        audioRecord?.release()
        mediaProjection?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = null
}
