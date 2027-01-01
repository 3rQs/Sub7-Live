package com.mimi.livesubtitle

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaProjection
import android.media.AudioPlaybackCaptureConfiguration
import android.media.MediaRecorder
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mimi.livesubtitle.data.SettingsStore
import com.mimi.livesubtitle.overlay.SubtitleOverlayController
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
    private val settingsStore by lazy { SettingsStore(this) }
    private var overlayController: SubtitleOverlayController? = null
    private var translatedTranscript = ""

    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            overlayController?.updateSettings(settingsStore.load())
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this, settingsReceiver, IntentFilter(MainActivity.ACTION_SETTINGS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == MainActivity.ACTION_SETTINGS_CHANGED) {
            overlayController?.updateSettings(settingsStore.load())
            return START_STICKY
        }
        val resultCode = intent?.getIntExtra("result_code", android.app.Activity.RESULT_CANCELED)
            ?: android.app.Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("media_projection_data")
        logFilePath = intent?.getStringExtra("log_file_path")
        geminiApiKey = intent?.getStringExtra("gemini_api_key")

        if (data == null || resultCode != android.app.Activity.RESULT_OK) {
            Log.e(TAG, "Missing MediaProjection permission result")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = manager.getMediaProjection(resultCode, data)
        startForeground(NOTIFICATION_ID, buildNotification("Sub7-Live Subtitle", "กำลังจับเสียงระบบ..."))
        if (mediaProjection != null) {
            showOverlay()
            startAudioCapture()
        } else {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "Overlay permission is not granted")
            return
        }
        val controller = SubtitleOverlayController(
            context = applicationContext,
            onGeometryChanged = { x, y, widthDp, heightDp ->
                settingsStore.update { it.copy(overlayX = x, overlayY = y, overlayWidthDp = widthDp, overlayHeightDp = heightDp) }
            },
            onSettingsChanged = { transform ->
                val updated = settingsStore.update(transform)
                overlayController?.updateSettings(updated)
            },
            onCloseRequested = { overlayController?.hide() },
            onSettingsRequested = { },
            onRestartRequested = { translatedTranscript = ""; overlayController?.updateTranscripts("", "") },
            onRestartAppRequested = { },
            onLockStateChanged = { }
        )
        overlayController = controller
        controller.show(settingsStore.load())
        controller.updateStatusColor(Color.rgb(15, 159, 110))
    }

    private fun startAudioCapture() {
        val projection = mediaProjection ?: return
        isRunning = true
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        if (minBufferSize <= 0) {
            Log.e(TAG, "Invalid AudioRecord buffer size: $minBufferSize")
            stopSelf()
            return
        }
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .setEncoding(audioFormat)
            .build()
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBufferSize * 2)
            .setPlaybackCaptureConfig(config)
            .build()
        audioRecord = recorder
        recorder.startRecording()

        captureThread = thread(name = "AudioCaptureThread", isDaemon = true) {
            val buffer = ByteArray(minBufferSize * 2)
            while (isRunning && !Thread.currentThread().isInterrupted) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) sendAudioToGemini(buffer.copyOf(read), sampleRate)
                else if (read < 0) Log.e(TAG, "AudioRecord read failed: $read")
            }
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun sendAudioToGemini(pcm: ByteArray, sampleRate: Int) {
        val key = geminiApiKey
        if (key.isNullOrBlank() || key == "[GEMINI_API_KEY]") {
            Log.e(TAG, "Gemini API key not set")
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
            var connection: HttpURLConnection? = null
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash-latest:generateContent?key=$key")
                connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.connectTimeout = 10000
                connection.readTimeout = 15000
                connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                val responseCode = connection.responseCode
                val response = if (responseCode in 200..299) {
                    connection.inputStream.bufferedReader().use { it.readText() }
                } else {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }
                if (responseCode in 200..299) {
                    val translated = extractTextFromGeminiResponse(response)
                    if (translated.isNotBlank()) {
                        mainHandler.post { broadcastSubtitle(translated) }
                        appendLog(translated)
                    }
                } else {
                    Log.e(TAG, "Gemini error $responseCode: $response")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Gemini request failed", e)
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun extractTextFromGeminiResponse(response: String): String {
        // Minimal JSON-string extraction with escaped characters handled.
        val marker = "\"text\""
        val markerAt = response.indexOf(marker)
        if (markerAt < 0) return ""
        val colon = response.indexOf(':', markerAt + marker.length)
        val quote = response.indexOf('"', colon + 1)
        if (colon < 0 || quote < 0) return ""
        val out = StringBuilder()
        var escaped = false
        for (i in quote + 1 until response.length) {
            val ch = response[i]
            if (escaped) {
                out.append(when (ch) {
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    '"' -> '"'
                    '\\' -> '\\'
                    else -> ch
                })
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                break
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun broadcastSubtitle(text: String) {
        val intent = Intent(MainActivity.ACTION_NEW_SUBTITLE).apply {
            setPackage(packageName)
            putExtra("subtitle_text", text)
        }
        sendBroadcast(intent)
        translatedTranscript = (translatedTranscript + text + "\n").takeLast(12000)
        overlayController?.updateTranscripts(null, translatedTranscript)
    }

    private fun appendLog(text: String) {
        logFilePath?.let { path ->
            runCatching { FileWriter(File(path), true).use { it.append(text).append("\n") } }
                .onFailure { Log.e(TAG, "Could not append subtitle log", it) }
        }
    }

    private fun buildNotification(title: String, content: String): android.app.Notification {
        val channelId = "sub7live_capture_channel"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId, "Sub7-Live Capture", android.app.NotificationManager.IMPORTANCE_LOW
            )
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
        runCatching { audioRecord?.stop() }
        audioRecord?.release()
        audioRecord = null
        mediaProjection?.stop()
        mediaProjection = null
        overlayController?.hide()
        overlayController = null
        runCatching { unregisterReceiver(settingsReceiver) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = null

    companion object {
        private const val TAG = "Sub7Live"
        private const val NOTIFICATION_ID = 0x13cf4ed
    }
}
