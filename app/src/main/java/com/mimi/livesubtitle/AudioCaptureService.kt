package com.mimi.livesubtitle

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mimi.livesubtitle.data.SettingsStore
import com.mimi.livesubtitle.overlay.SubtitleOverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import kotlin.concurrent.thread
import kotlin.math.sqrt

class AudioCaptureService : Service() {
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var isRunning = false
    private var logFilePath: String? = null
    private var geminiApiKey: String? = null
    @Volatile private var translationPrompt: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())
    private val settingsStore by lazy { SettingsStore(this) }
    private var overlayController: SubtitleOverlayController? = null
    private var translatedTranscript = ""
    private var sourceTranscript = ""
    private var subtitleSequence = 0L
    private var lastTranslationLatencyMs = 0L
    private var lastAudioRms = 0.0
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var utteranceChannel: Channel<ByteArray>? = null
    private val contextBuffer = TranslationContextBuffer(capacity = 6)

    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val updated = settingsStore.load()
            translationPrompt = updated.translationPrompt
            overlayController?.updateSettings(updated)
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
        translationPrompt = intent?.getStringExtra("translation_prompt").orEmpty()

        publishStatus("STARTING", "กำลังเริ่ม MediaProjection Service (Gemini-Only 16kHz Streaming)")
        if (data == null || resultCode != android.app.Activity.RESULT_OK) {
            publishStatus("ERROR", "E_CAPTURE_PERMISSION_DENIED: ไม่มีผลอนุญาต MediaProjection จากหน้าระบบ")
            Log.e(TAG, "Missing MediaProjection permission result")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Sub7-Live Subtitle", "กำลังจับเสียงระบบ (Gemini Live)..."),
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
                publishStatus("ERROR", "E_PROJECTION_UNAVAILABLE: Android ไม่คืนค่า MediaProjection")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        } catch (error: Exception) {
            publishStatus("ERROR", "E_PROJECTION_INIT_FAILED: " + (error.message ?: error.javaClass.simpleName))
            Log.e(TAG, "Failed to initialize MediaProjection or capture service", error)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            publishStatus("ERROR", "E_OVERLAY_PERMISSION_DENIED: ต้องเปิดสิทธิ์แสดงทับแอปอื่น")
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
            onRestartRequested = {
                translatedTranscript = ""
                sourceTranscript = ""
                contextBuffer.clear()
                overlayController?.updateTranscripts("", "", ++subtitleSequence)
            },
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
            publishStatus("ERROR", "E_CAPTURE_PROJECTION_NULL: ไม่มี MediaProjection สำหรับ AudioRecord")
            return
        }
        publishStatus("AUDIO_INIT", "เตรียม AudioRecord 16 kHz + Gemini Direct Streaming")

        val channel = Channel<ByteArray>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        utteranceChannel = channel

        serviceScope.launch {
            for (pcm in channel) {
                if (GeminiClient.isTranslationCoolingDown()) {
                    val waitSeconds = GeminiClient.translationCooldownRemainingMs() / 1000L
                    publishStatus(
                        "PIPELINE_PAUSED_QUOTA",
                        "TRANSLATION_QUOTA_COOLDOWN: พักชั่วคราว เหลือ ${waitSeconds}s"
                    )
                    continue
                }

                val startedAt = SystemClock.elapsedRealtime()
                publishStatus("PIPELINE_STREAMING", "GEMINI_LIVE: ส่งเสียง ${pcm.size} bytes (16kHz) + context ${contextBuffer.snapshot().size} turns")

                val translated = try {
                    GeminiClient.streamTranslateAudioDirect(
                        apiKey = geminiApiKey.orEmpty(),
                        pcm = pcm,
                        sampleRate = SAMPLE_RATE,
                        context = contextBuffer.snapshot(),
                        sceneSummary = contextBuffer.sceneSummary(),
                        customPrompt = translationPrompt
                    ) { partial ->
                        val cleanPartial = partial.removePrefix("Thai:").removePrefix("ไทย:").trim()
                        if (cleanPartial.isNotBlank()) {
                            withContext(Dispatchers.Main) { previewSubtitle("[live]", cleanPartial) }
                        }
                    }.trim()
                } catch (error: Exception) {
                    val status = if (error is GeminiClient.TranslationQuotaException) {
                        "TRANSLATION_QUOTA_EXCEEDED"
                    } else {
                        "DIRECT_STREAM_ERROR"
                    }
                    publishStatus(status, "GEMINI_LIVE_FAILED: ${error.message ?: error.javaClass.simpleName}")
                    Log.e(TAG, "Gemini direct audio streaming failed", error)
                    ""
                }

                lastTranslationLatencyMs = SystemClock.elapsedRealtime() - startedAt
                val clean = translated.removePrefix("Thai:").removePrefix("ไทย:").trim()
                if (clean.isBlank()) {
                    publishStatus("PIPELINE_SILENT", "SKIP_SILENT: ข้ามเสียงเงียบ/BGM (${lastTranslationLatencyMs}ms)")
                    continue
                }

                contextBuffer.add(clean)
                publishStatus("PIPELINE_OVERLAY", "GEMINI_LIVE_OK: ${lastTranslationLatencyMs}ms | อัปเดตซับแล้ว")
                withContext(Dispatchers.Main) { broadcastSubtitle("[live]", clean) }
                appendLog(clean)

                // Async background scene memory refresh every 12 utterances (zero added subtitle latency)
                if (contextBuffer.totalAdded() % 12 == 0) {
                    val snapshot = contextBuffer.snapshot()
                    val prevSummary = contextBuffer.sceneSummary()
                    val key = geminiApiKey.orEmpty()
                    serviceScope.launch {
                        val updatedSummary = GeminiClient.summarizeSceneContext(key, snapshot, prevSummary)
                        if (updatedSummary.isNotBlank()) {
                            contextBuffer.updateSceneSummary(updatedSummary)
                            publishStatus("SCENE_MEMORY_OK", "อัปเดตบริบทฉากแล้ว")
                        }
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
            publishStatus("ERROR", "E_AUDIO_BUFFER_INVALID: AudioRecord buffer size ไม่ถูกต้อง: $minBufferSize")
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
            publishStatus("ERROR", "E_AUDIO_RECORD_START_FAILED: AudioRecord ไม่เข้าสู่สถานะ RECORDING")
            recorder.release()
            audioRecord = null
            stopSelf()
            return
        }

        isRunning = true
        publishStatus("AUDIO_RUNNING", "AudioRecord 16 kHz เริ่มแล้ว — รอเสียง Playback")

        captureThread = thread(name = "AudioCaptureThread", isDaemon = true) {
            val segmenter = VoiceActivitySegmenter(
                sampleRate = SAMPLE_RATE,
                silenceThresholdMs = 380.0,
                maxUtteranceMs = 4200.0,
                softLimitMs = 2800.0,
                preRollMs = 250.0
            )
            val buffer = ByteArray(maxOf(minBufferSize, 2048))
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
                        lastAudioRms = rms
                        rmsSum += rms
                        if (rms < 40.0) silentChunks++

                        segmenter.push(buffer, read).forEach { utterance ->
                            vadSegments++
                            publishStatus("VAD_SPEECH", "VAD ตัดช่วงเสียงพูด ${utterance.size} bytes")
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
                                "16kHz | ${totalBytes / 1024} KB | RMS=${averageRms.toInt()} | " +
                                    "LIVE=${lastTranslationLatencyMs}ms | VAD=$vadSegments | drop=$droppedUtterances"
                            )
                            lastMetricsAt = now
                        }
                    } else if (read < 0) {
                        publishStatus("ERROR", "E_AUDIO_READ_FAILED: AudioRecord.read returned $read")
                        break
                    }
                }
                segmenter.flush()?.let { finalUtterance ->
                    if (channel.trySend(finalUtterance).isFailure) {
                        droppedUtterances++
                    }
                }
            } catch (error: Exception) {
                publishStatus("ERROR", "E_CAPTURE_LOOP_FAILED: " + (error.message ?: error.javaClass.simpleName))
                Log.e(TAG, "Audio capture loop failed", error)
            } finally {
                publishStatus(
                    "AUDIO_SUMMARY",
                    "สิ้นสุดการจับเสียง: ${totalBytes / 1024} KB | VAD=$vadSegments | drop=$droppedUtterances"
                )
                runCatching { recorder.stop() }
                recorder.release()
                if (audioRecord === recorder) audioRecord = null
            }
        }
    }

    private fun publishStatus(status: String, detail: String) {
        val safeDetail = detail.take(3000)
        Log.i(TAG, "STATUS[$status] $safeDetail")
        val prefs = getSharedPreferences("runtime_diagnostics", MODE_PRIVATE)
        val line = "$status  $safeDetail"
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

    private fun previewSubtitle(source: String, partial: String) {
        if (partial.isBlank()) return
        val previewSource = joinSubtitleText(sourceTranscript, source)
        val previewOutput = joinSubtitleText(translatedTranscript, partial)
        subtitleSequence += 1
        overlayController?.updateTranscripts(previewSource, previewOutput, subtitleSequence)
    }

    private fun broadcastSubtitle(source: String, translated: String) {
        val intent = Intent(MainActivity.ACTION_NEW_SUBTITLE).apply {
            setPackage(packageName)
            putExtra("subtitle_text", translated)
        }
        sendBroadcast(intent)
        sourceTranscript = joinSubtitleText(sourceTranscript, source)
        translatedTranscript = joinSubtitleText(translatedTranscript, translated)
        subtitleSequence += 1
        publishStatus("PIPELINE_OVERLAY", "OVERLAY_UPDATED: seq=$subtitleSequence | LIVE=${lastTranslationLatencyMs}ms")
        overlayController?.updateTranscripts(sourceTranscript, translatedTranscript, subtitleSequence)
    }

    private fun joinSubtitleText(existing: String, next: String): String {
        val left = existing.trimEnd()
        val right = next.trim()
        if (right.isBlank()) return existing
        if (left.isBlank()) return right
        val separator = if (left.lastOrNull()?.isWhitespace() == true) "" else " "
        return (left + separator + right).takeLast(12000)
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
        private const val SAMPLE_RATE = 16000
    }
}
