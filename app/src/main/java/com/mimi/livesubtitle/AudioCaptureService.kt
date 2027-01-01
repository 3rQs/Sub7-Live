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
import android.os.SystemClock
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
import kotlinx.coroutines.channels.BufferOverflow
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
    @Volatile private var translationPrompt: String = ""
    @Volatile private var pipelineMode: com.mimi.livesubtitle.data.PipelineMode = com.mimi.livesubtitle.data.PipelineMode.BALANCED
    private val mainHandler = Handler(Looper.getMainLooper())
    private val settingsStore by lazy { SettingsStore(this) }
    private var overlayController: SubtitleOverlayController? = null
    private var translatedTranscript = ""
    private var sourceTranscript = ""
    private var subtitleSequence = 0L
    private var lastAcceptedTranscript = ""
    private var lastAsrLatencyMs = 0L
    private var lastTranslationLatencyMs = 0L
    private var lastAudioRms = 0.0
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var utteranceChannel: Channel<ByteArray>? = null
    private var liveAudioChannel: Channel<ByteArray>? = null
    private var liveTranslationClient: GeminiLiveTranslationClient? = null
    private val liveTurnText = StringBuilder()
    private val contextBuffer = TranslationContextBuffer()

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
        pipelineMode = runCatching { com.mimi.livesubtitle.data.PipelineMode.valueOf(intent?.getStringExtra("pipeline_mode") ?: "BALANCED") }.getOrDefault(com.mimi.livesubtitle.data.PipelineMode.BALANCED)

        publishStatus("STARTING", "กำลังเริ่ม MediaProjection Service")
        if (data == null || resultCode != android.app.Activity.RESULT_OK) {
            publishStatus("ERROR", "E_CAPTURE_PERMISSION_DENIED: ไม่มีผลอนุญาต MediaProjection จากหน้าระบบ")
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
                publishStatus("ERROR", "E_PROJECTION_UNAVAILABLE: Android ไม่คืนค่า MediaProjection")
                Log.e(TAG, "MediaProjection was not created")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        } catch (error: Exception) {
            publishStatus("ERROR", "E_PROJECTION_INIT_FAILED: " + (error.message ?: error.javaClass.simpleName) + "\n" + error.stackTraceToString())
            Log.e(TAG, "Failed to initialize MediaProjection or capture service", error)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            publishStatus("ERROR", "E_OVERLAY_PERMISSION_DENIED: ต้องเปิดสิทธิ์แสดงทับแอปอื่น")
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
            onRestartRequested = { translatedTranscript = ""; sourceTranscript = ""; lastAcceptedTranscript = ""; contextBuffer.clear(); overlayController?.updateTranscripts("", "", ++subtitleSequence) },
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
        publishStatus("AUDIO_INIT", "กำลังเตรียม AudioPlaybackCapture และ AudioRecord")
        // Continuous cloud translation replaces VAD -> ASR -> translate serial requests.
        val channel = Channel<ByteArray>(capacity = 20, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        liveAudioChannel = channel
        val liveClient = GeminiLiveTranslationClient(
            apiKey = geminiApiKey.orEmpty(),
            customPrompt = translationPrompt,
            onSourceText = { source -> publishStatus("LIVE_SOURCE_TEXT", source.take(240)) },
            onTranslatedText = { delta ->
                synchronized(liveTurnText) {
                    liveTurnText.append(delta)
                    mainHandler.post { previewSubtitle("", liveTurnText.toString()) }
                }
            },
            onTurnComplete = {
                val completed = synchronized(liveTurnText) {
                    liveTurnText.toString().trim().also { liveTurnText.setLength(0) }
                }
                if (completed.isNotBlank()) {
                    serviceScope.launch {
                        contextBuffer.add(completed)
                        withContext(Dispatchers.Main) { broadcastSubtitle("", completed) }
                        appendLog(completed)
                    }
                }
            },
            onStatus = { state, detail -> publishStatus(state, detail) }
        )
        liveTranslationClient = liveClient
        serviceScope.launch {
            try {
                withContext(Dispatchers.IO) { liveClient.connect() }
                for (pcm in channel) withContext(Dispatchers.IO) { liveClient.sendPcm44100(pcm) }
            } catch (error: Exception) {
                publishStatus("LIVE_PIPELINE_ERROR", error.message ?: error.javaClass.simpleName)
                Log.e(TAG, "Live translation pipeline failed", error)
            }
        }
        val channelUnused = Channel<ByteArray>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        utteranceChannel = channelUnused
        serviceScope.launch {
            for (pcm in channelUnused) {
                if (GeminiClient.isTranslationCoolingDown()) {
                    val waitSeconds = GeminiClient.translationCooldownRemainingMs() / 1000L
                    publishStatus(
                        "PIPELINE_PAUSED_QUOTA",
                        "TRANSLATION_QUOTA_COOLDOWN: พักการส่ง ASR/Translation ชั่วคราว เหลือ ${waitSeconds}s เพื่อไม่ให้เสียโควตาซ้ำ"
                    )
                    continue
                }
                if (pipelineMode == com.mimi.livesubtitle.data.PipelineMode.FAST) {
                    val directStartedAt = SystemClock.elapsedRealtime()
                    publishStatus("PIPELINE_DIRECT_AUDIO", "DIRECT_AUDIO_RUNNING: ส่งเสียงเข้า Gemini เพื่อแปลไทยในคำขอเดียว")
                    val direct = try {
                        GeminiClient.translateAudioDirect(geminiApiKey.orEmpty(), pcm, SAMPLE_RATE, translationPrompt).trim()
                    } catch (error: Exception) {
                        publishStatus("DIRECT_AUDIO_ERROR", "DIRECT_AUDIO_FAILED: ${error.message ?: error.javaClass.simpleName}")
                        Log.e(TAG, "Direct audio translation failed", error)
                        ""
                    }
                    lastTranslationLatencyMs = SystemClock.elapsedRealtime() - directStartedAt
                    if (direct.isNotBlank()) {
                        val clean = direct.removePrefix("Thai:").removePrefix("ไทย:").trim()
                        if (clean.isNotBlank()) {
                            contextBuffer.add(clean)
                            publishStatus("PIPELINE_OVERLAY", "DIRECT_AUDIO_OK: total=${lastTranslationLatencyMs}ms | ส่งคำบรรยายแล้ว")
                            withContext(Dispatchers.Main) { broadcastSubtitle("[direct audio]", clean) }
                            appendLog(clean)
                        }
                    }
                    continue
                }
                publishStatus("ASR_REQUEST", "ส่งเสียง ${pcm.size} bytes ไป Gemini Transcribe 1")
                publishStatus("PIPELINE_ASR", "ASR_RUNNING: ส่งเสียง ${pcm.size} bytes ไป Gemini Transcribe 1")
                val asrStartedAt = SystemClock.elapsedRealtime()
                val rawTranscript = try {
                    GeminiClient.transcribeAudio(geminiApiKey.orEmpty(), pcm, SAMPLE_RATE).trim()
                } catch (error: Exception) {
                    publishStatus("ASR_ERROR", "ASR_REQUEST_FAILED: ${error.message ?: error.javaClass.simpleName}")
                    Log.e(TAG, "ASR request failed", error)
                    ""
                }
                lastAsrLatencyMs = SystemClock.elapsedRealtime() - asrStartedAt
                if (rawTranscript.isBlank()) continue
                val transcript = TranscriptDeduplicator.deduplicate(lastAcceptedTranscript, rawTranscript)
                if (transcript.isBlank() || transcript == lastAcceptedTranscript) {
                    publishStatus("ASR_DUPLICATE", "ASR_DUPLICATE_SUPPRESSED: transcript ซ้ำกับช่วงก่อนหน้า")
                    continue
                }
                lastAcceptedTranscript = transcript.takeLast(240)
                publishStatus("PIPELINE_CONTEXT", "ASR_OK: ${lastAsrLatencyMs}ms | ${transcript.length} ตัวอักษร | เตรียม context 3 turns")

                if (pipelineMode == com.mimi.livesubtitle.data.PipelineMode.STREAMING) {
                    val streamStartedAt = SystemClock.elapsedRealtime()
                    publishStatus("PIPELINE_STREAMING", "STREAM_TRANSLATION_RUNNING: ASR เสร็จแล้ว กำลังรับคำแปลแบบข้อความไหล")
                    val streamed = try {
                        GeminiClient.streamTranslateText(
                            geminiApiKey.orEmpty(), transcript, contextBuffer.snapshot(), translationPrompt
                        ) { partial ->
                            withContext(Dispatchers.Main) { previewSubtitle(transcript, partial) }
                        }.trim()
                    } catch (error: Exception) {
                        publishStatus("STREAM_TRANSLATION_ERROR", "STREAM_TRANSLATION_FAILED: ${error.message ?: error.javaClass.simpleName}")
                        Log.e(TAG, "Streaming Thai translation failed", error)
                        ""
                    }
                    lastTranslationLatencyMs = SystemClock.elapsedRealtime() - streamStartedAt
                    if (streamed.isNotBlank()) {
                        val clean = streamed.removePrefix("Thai:").removePrefix("ไทย:").trim()
                        if (clean.isNotBlank()) {
                            contextBuffer.add(clean)
                            publishStatus("PIPELINE_OVERLAY", "STREAM_TRANSLATION_OK: ASR=${lastAsrLatencyMs}ms | TH=${lastTranslationLatencyMs}ms")
                            withContext(Dispatchers.Main) { broadcastSubtitle(transcript, clean) }
                            appendLog(clean)
                        }
                    }
                    continue
                }
                publishStatus("PIPELINE_TRANSLATION", "TRANSLATION_RUNNING: ส่งข้อความไป Gemini 3.8 Flash")
                val translationStartedAt = SystemClock.elapsedRealtime()
                val translated = try {
                    GeminiClient.translateText(
                        geminiApiKey.orEmpty(), transcript, contextBuffer.snapshot(), translationPrompt
                    ).trim()
                } catch (error: Exception) {
                    val status = if (error is GeminiClient.TranslationQuotaException) {
                        "TRANSLATION_QUOTA_EXCEEDED"
                    } else {
                        "TRANSLATION_ERROR"
                    }
                    publishStatus(status, "TRANSLATION_REQUEST_FAILED: ${error.message ?: error.javaClass.simpleName}")
                    Log.e(TAG, "Thai translation request failed", error)
                    ""
                }
                lastTranslationLatencyMs = SystemClock.elapsedRealtime() - translationStartedAt
                if (translated.isNotBlank()) {
                    val clean = translated.removePrefix("Thai:").removePrefix("ไทย:").trim()
                    if (clean.isNotBlank()) {
                        contextBuffer.add(clean)
                        publishStatus("PIPELINE_OVERLAY", "TRANSLATION_OK: ASR=${lastAsrLatencyMs}ms | TH=${lastTranslationLatencyMs}ms | ส่งคำบรรยายแล้ว")
                        withContext(Dispatchers.Main) { broadcastSubtitle(transcript, clean) }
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
            publishStatus("ERROR", "E_AUDIO_BUFFER_INVALID: AudioRecord buffer size ไม่ถูกต้อง: $minBufferSize")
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
            publishStatus("ERROR", "E_AUDIO_RECORD_START_FAILED: AudioRecord ไม่เข้าสู่สถานะ RECORDING")
            recorder.release()
            audioRecord = null
            stopSelf()
            return
        }
        isRunning = true
        publishStatus("AUDIO_RUNNING", "AudioRecord เริ่มแล้ว — รอเสียง Playback")
        val vadSilenceMs = when (pipelineMode) {
            com.mimi.livesubtitle.data.PipelineMode.FAST -> 320.0
            com.mimi.livesubtitle.data.PipelineMode.ACCURATE -> 560.0
            com.mimi.livesubtitle.data.PipelineMode.BALANCED, com.mimi.livesubtitle.data.PipelineMode.STREAMING -> 420.0
        }
        val vadMaxMs = if (pipelineMode == com.mimi.livesubtitle.data.PipelineMode.ACCURATE) 8500.0 else 6500.0
        captureThread = thread(name = "AudioCaptureThread", isDaemon = true) {
            val segmenter = VoiceActivitySegmenter(SAMPLE_RATE, vadSilenceMs, vadMaxMs)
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
                        lastAudioRms = rms
                        rmsSum += rms
                        if (rms < 40.0) silentChunks++

                        channel.trySend(buffer.copyOf(read)).onFailure { droppedUtterances++ }
                        segmenter.push(buffer, read).forEach {
                            vadSegments++
                            publishStatus("VAD_SPEECH", "VAD พบเสียงพูด — ส่งเสียงเข้า Live stream ต่อเนื่อง")
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastMetricsAt >= 5_000L) {
                            val averageRms = if (readChunks > 0) rmsSum / readChunks else 0.0
                            publishStatus(
                                "AUDIO_METRICS",
                                "รับข้อมูล ${totalBytes / 1024} KB | chunks=$readChunks | " +
                                    "RMS=${averageRms.toInt()} (${if (averageRms > 0) (20.0 * kotlin.math.log10(averageRms / 32768.0)).toInt() else -96} dBFS) | ASR=${lastAsrLatencyMs}ms | TH=${lastTranslationLatencyMs}ms | silent=$silentChunks | " +
                                    "VAD=$vadSegments | queue_drop=$droppedUtterances"
                            )
                            lastMetricsAt = now
                        }
                    } else if (read < 0) {
                        publishStatus("ERROR", "E_AUDIO_READ_FAILED: AudioRecord.read returned $read")
                        Log.e(TAG, "AudioRecord read failed: $read")
                        break
                    }
                }
                segmenter.flush()
            } catch (error: Exception) {
                publishStatus("ERROR", "E_CAPTURE_LOOP_FAILED: " + (error.message ?: error.javaClass.simpleName))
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
        // Keep each completed utterance visually separated. The overlay's
        // ScrollView then advances to the newest wrapped line without merging
        // consecutive translated sentences into one paragraph.
        sourceTranscript = joinSubtitleText(sourceTranscript, source)
        translatedTranscript = joinSubtitleText(translatedTranscript, translated)
        subtitleSequence += 1
        publishStatus("PIPELINE_OVERLAY", "OVERLAY_UPDATED: seq=$subtitleSequence | RMS=${lastAudioRms.toInt()} | ASR=${lastAsrLatencyMs}ms | TH=${lastTranslationLatencyMs}ms")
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
        liveAudioChannel?.close()
        liveAudioChannel = null
        runCatching { liveTranslationClient?.close() }
        liveTranslationClient = null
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
