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
import android.media.projection.MediaProjection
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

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
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var utteranceChannel: Channel<ByteArray>? = null
    private val contextBuffer = TranslationContextBuffer()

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

        publishStatus("STARTING", "กำลังเริ่ม MediaProjection Service")
        if (data == null || resultCode != android.app.Activity.RESULT_OK) {
            publishStatus("ERROR", "ไม่มีผลอนุญาต MediaProjection")
            Log.e(TAG, "Missing MediaProjection permission result")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Android 14+ requires the service to enter the mediaProjection foreground
        // state before the app obtains the MediaProjection instance.
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Sub7-Live Subtitle", "กำลังจับเสียงระบบ..."),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        try {
            publishStatus("PROJECTION", "กำลังขอ MediaProjection")
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = manager.getMediaProjection(resultCode, data)
            if (mediaProjection != null) {
                publishStatus("PROJECTION_OK", "ได้รับสิทธิ์จับเสียงระบบแล้ว")
                showOverlay()
                startAudioCapture()
            } else {
                publishStatus("ERROR", "Android ไม่คืนค่า MediaProjection")
                Log.e(TAG, "MediaProjection was not created")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        } catch (error: Exception) {
            publishStatus("ERROR", error.stackTraceToString())
            Log.e(TAG, "Failed to initialize MediaProjection or capture service", error)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            publishStatus("ERROR", "ไม่ได้รับสิทธิ์แสดงหน้าต่างลอย (Overlay)")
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
        publishStatus("OVERLAY_OK", "สร้างหน้าต่างลอยแล้ว")
    }

    private fun startAudioCapture() {
        val projection = mediaProjection ?: run {
            publishStatus("ERROR", "ไม่มี MediaProjection สำหรับ AudioRecord")
            return
        }
        publishStatus("AUDIO_INIT", "กำลังเตรียม AudioPlaybackCapture และ AudioRecord")
        val channel = Channel<ByteArray>(capacity = 4)
        utteranceChannel = channel
        serviceScope.launch {
            for (pcm in channel) {
                publishStatus("ASR_REQUEST", "ส่งเสียง ${pcm.size} bytes ไป Gemini Transcribe 1")
                val transcript = try {
                    GeminiClient.transcribeAudio(geminiApiKey.orEmpty(), pcm, SAMPLE_RATE).trim()
                } catch (error: Exception) {
                    publishStatus("ASR_ERROR", error.message ?: error.javaClass.simpleName)
                    Log.e(TAG, "ASR request failed", error)
                    ""
                }
                if (transcript.isBlank()) continue
                publishStatus("ASR_OK", "ถอดเสียงสำเร็จ ${transcript.length} ตัวอักษร")

                publishStatus("TRANSLATION_REQUEST", "ส่งข้อความจาก ASR ไป Gemini 3.8 Flash")
                val translated = try {
                    GeminiClient.translateText(
                        geminiApiKey.orEmpty(), transcript, contextBuffer.snapshot()
                    ).trim()
                } catch (error: Exception) {
                    publishStatus("TRANSLATION_ERROR", error.message ?: error.javaClass.simpleName)
                    Log.e(TAG, "Thai translation request failed", error)
                    ""
                }
                if (translated.isNotBlank()) {
                    val clean = translated.removePrefix("Thai:").removePrefix("ไทย:").trim()
                    if (clean.isNotBlank()) {
                        contextBuffer.add(clean)
                        publishStatus("TRANSLATION_OK", "แปลเป็นภาษาไทยสำเร็จ ${clean.length} ตัวอักษร")
                        withContext(Dispatchers.Main) { broadcastSubtitle(clean) }
                        appendLog(clean)
                    }
                }
            }
        }
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufferSize <= 0) {
            publishStatus("ERROR", "AudioRecord buffer size ไม่ถูกต้อง: $minBufferSize")
            Log.e(TAG, "Invalid AudioRecord buffer size: $minBufferSize")
            stopSelf()
            return
        }
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val recorder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBufferSize * 2)
            .setAudioPlaybackCaptureConfig(config)
            .build()
        audioRecord = recorder
        recorder.startRecording()
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            publishStatus("ERROR", "AudioRecord ไม่เข้าสู่สถานะ RECORDING")
            recorder.release()
            audioRecord = null
            stopSelf()
            return
        }
        isRunning = true
        publishStatus("AUDIO_RUNNING", "AudioRecord เริ่มแล้ว — รอเสียง Playback")
        captureThread = thread(name = "AudioCaptureThread", isDaemon = true) {
            val segmenter = VoiceActivitySegmenter(SAMPLE_RATE)
            val buffer = ByteArray(maxOf(minBufferSize, 4096))
            var totalBytes = 0L
            var readChunks = 0L
            var silentChunks = 0L
            var vadSegments = 0L
            var droppedUtterances = 0L
            var rmsSum = 0.0
            var lastMetricsAt = System.currentTimeMillis()
            try {
                while (isRunning && !Thread.currentThread().isInterrupted) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        totalBytes += read
                        readChunks++
                        var sumSquares = 0.0
                        var samples = 0
                        var offset = 0
                        while (offset + 1 < read) {
                            val sample = ((buffer[offset].toInt() and 0xff) or
                                (buffer[offset + 1].toInt() shl 8)).toShort().toDouble()
                            sumSquares += sample * sample
                            samples++
                            offset += 2
                        }
                        val rms = if (samples > 0) sqrt(sumSquares / samples) else 0.0
                        rmsSum += rms
                        if (rms < 40.0) silentChunks++

                        segmenter.push(buffer, read).forEach { utterance ->
                            vadSegments++
                            publishStatus("VAD_SPEECH", "VAD พบช่วงเสียงพูด ${utterance.size} bytes")
                            if (channel.trySend(utterance).isFailure) {
                                droppedUtterances++
                                Log.w(TAG, "Translation queue full; utterance dropped (total=$droppedUtterances)")
                            }
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastMetricsAt >= 5_000L) {
                            val averageRms = if (readChunks > 0) rmsSum / readChunks else 0.0
                            publishStatus(
                                "AUDIO_METRICS",
                                "รับข้อมูล ${totalBytes / 1024} KB | chunks=$readChunks | " +
                                    "RMS เฉลี่ย=${averageRms.toInt()} | silent=$silentChunks | " +
                                    "VAD=$vadSegments | queue_drop=$droppedUtterances"
                            )
                            lastMetricsAt = now
                        }
                    } else if (read < 0) {
                        publishStatus("ERROR", "AudioRecord.read failed: $read")
                        Log.e(TAG, "AudioRecord read failed: $read")
                        break
                    }
                }
                segmenter.flush()?.let { finalUtterance ->
                    if (channel.trySend(finalUtterance).isFailure) {
                        droppedUtterances++
                        publishStatus("AUDIO_QUEUE_DROP", "ทิ้งช่วงเสียงสุดท้ายเพราะคิวเต็ม; รวม $droppedUtterances ครั้ง")
                    }
                }
            } catch (error: Exception) {
                publishStatus("ERROR", "Audio capture: " + (error.message ?: error.javaClass.simpleName))
                Log.e(TAG, "Audio capture loop failed", error)
            } finally {
                publishStatus(
                    "AUDIO_SUMMARY",
                    "สิ้นสุดการจับเสียง: ${totalBytes / 1024} KB | chunks=$readChunks | " +
                        "silent=$silentChunks | VAD=$vadSegments | queue_drop=$droppedUtterances"
                )
                runCatching { recorder.stop() }
                recorder.release()
                if (audioRecord === recorder) audioRecord = null
            }
        }
    }

    private fun publishStatus(status: String, detail: String) {
        val safeDetail = detail.take(3000)
        Log.i(TAG, "STATUS[" + status + "] " + safeDetail)
        // Keep diagnostics available after MainActivity unregisters its receiver in background.
        val prefs = getSharedPreferences("runtime_diagnostics", MODE_PRIVATE)
        val line = status + "  " + safeDetail
        val previous = prefs.getString("history", "").orEmpty()
        val history = (previous + line + "\n").takeLast(12000)
        prefs.edit()
            .putString("last_status", status)
            .putString("last_detail", safeDetail)
            .putString("history", history)
            .apply()
        val intent = Intent(MainActivity.ACTION_RUNTIME_STATUS).apply {
            setPackage(packageName)
            putExtra("status", status)
            putExtra("detail", safeDetail)
        }
        sendBroadcast(intent)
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
        publishStatus("STOPPED", "AudioCaptureService หยุดทำงาน")
        isRunning = false
        utteranceChannel?.close()
        utteranceChannel = null
        runCatching { audioRecord?.stop() }
        captureThread?.interrupt()
        runCatching { captureThread?.join(500) }
        serviceScope.cancel()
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
        private const val SAMPLE_RATE = 44100
    }
}
