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
import android.os.IBinder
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import kotlin.concurrent.thread

class AudioCaptureService : Service() {
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var isRunning = false
    private var logFilePath: String? = null
    private var geminiApiKey: String? = null
    @Volatile private var asrEndpoint: String = SenseVoiceClient.DEFAULT_ENDPOINT
    @Volatile private var asrModel: String = SenseVoiceClient.DEFAULT_MODEL
    @Volatile private var asrApiKey: String = ""
    @Volatile private var vadSilenceMs: Double = DEFAULT_VAD_SILENCE_MS
    @Volatile private var vadMaxMs: Double = DEFAULT_VAD_MAX_MS
    @Volatile private var activeSegmenter: VoiceActivitySegmenter? = null
    @Volatile private var translationPrompt: String = ""

    private val settingsStore by lazy { SettingsStore(this) }
    private var overlayController: SubtitleOverlayController? = null
    private var translatedTranscript = ""
    private var subtitleSequence = 0L
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var audioChannel: Channel<ByteArray>? = null
    private var transcriptChannel: Channel<Pair<String, Long>>? = null
    private val contextBuffer = TranslationContextBuffer(capacity = 6)

    // Self-contained deduplicator (no external object mismatch risk)
    private var lastSourceTranscript = ""

    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val updated = settingsStore.load()
            translationPrompt = updated.translationPrompt
            loadRuntimeConfig()
            overlayController?.updateSettings(updated)
        }
    }

    override fun onCreate() {
        super.onCreate()
        loadRuntimeConfig()
        ContextCompat.registerReceiver(
            this, settingsReceiver, IntentFilter(MainActivity.ACTION_SETTINGS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun loadRuntimeConfig() {
        val prefs = getSharedPreferences("asr_config", MODE_PRIVATE)
        asrEndpoint = prefs.getString("endpoint", SenseVoiceClient.DEFAULT_ENDPOINT)
            .orEmpty().ifBlank { SenseVoiceClient.DEFAULT_ENDPOINT }
        asrModel = prefs.getString("model", SenseVoiceClient.DEFAULT_MODEL)
            .orEmpty().ifBlank { SenseVoiceClient.DEFAULT_MODEL }
        asrApiKey = prefs.getString("api_key", "").orEmpty()
        vadSilenceMs = prefs.getInt("vad_silence_ms", DEFAULT_VAD_SILENCE_MS.toInt()).toDouble()
        vadMaxMs = prefs.getInt("vad_max_ms", DEFAULT_VAD_MAX_MS.toInt()).toDouble()
        activeSegmenter?.updateThresholds(vadSilenceMs, vadMaxMs)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == MainActivity.ACTION_SETTINGS_CHANGED) {
            loadRuntimeConfig()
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
        loadRuntimeConfig()

        publishStatus("STARTING", "กำลังเริ่ม SenseVoice + Gemini 3.5 (Zero-Backlog)")
        if (data == null || resultCode != android.app.Activity.RESULT_OK) {
            publishStatus("ERROR", "ไม่มีผลอนุญาต MediaProjection")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Sub7-Live Subtitle", "SenseVoice + Gemini 3.5 Live..."),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = manager.getMediaProjection(resultCode, data)
            if (mediaProjection != null) {
                showOverlay()
                startAudioCapture()
            } else {
                publishStatus("ERROR", "Android ไม่คืนค่า MediaProjection")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        } catch (error: Exception) {
            publishStatus("ERROR", error.message ?: error.javaClass.simpleName)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            publishStatus("ERROR", "ต้องเปิดสิทธิ์แสดงทับแอปอื่น")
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
                lastSourceTranscript = ""
                contextBuffer.clear()
                overlayController?.updateTranscripts("", "", ++subtitleSequence)
            },
            onRestartAppRequested = { },
            onLockStateChanged = { }
        )
        overlayController = controller
        controller.show(settingsStore.load())
        controller.updateStatusColor(Color.rgb(15, 159, 110))
    }

    private fun extractNewDelta(text: String): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        if (clean == lastSourceTranscript) return ""
        val delta = if (lastSourceTranscript.isNotEmpty() && clean.startsWith(lastSourceTranscript)) {
            clean.removePrefix(lastSourceTranscript).trim()
        } else {
            clean
        }
        lastSourceTranscript = clean
        return delta
    }

    private fun startAudioCapture() {
        val projection = mediaProjection ?: run {
            publishStatus("ERROR", "ไม่มี MediaProjection")
            return
        }

        // Rule 1: CONFLATED audio queue -> always keeps ONLY the latest speech chunk (zero audio backlog!)
        isRunning = true; val pcmQueue = Channel<ByteArray>(capacity = Channel.CONFLATED)
        // Rule 2: UNLIMITED text queue drained via Batch Coalescing -> merges pending sentences into 1 fast call!
        val textQueue = Channel<Pair<String, Long>>(capacity = Channel.UNLIMITED)
        audioChannel = pcmQueue
        transcriptChannel = textQueue

        // ── Stage 1 Coroutine: SenseVoice ASR ──────────────────────────────────
        serviceScope.launch {
            for (pcm in pcmQueue) {
                if (!isRunning) break
                val asrStart = SystemClock.elapsedRealtime()
                val source = try {
                    SenseVoiceClient.transcribe(
                        endpoint = asrEndpoint,
                        model = asrModel,
                        apiKey = asrApiKey,
                        pcm = pcm,
                        sampleRate = SAMPLE_RATE
                    )
                } catch (error: Exception) {
                    if (!isRunning) break
                    publishStatus("ASR_ERROR", "SenseVoice: ${error.message ?: error.javaClass.simpleName}")
                    Log.e(TAG, "SenseVoice ASR failed", error)
                    ""
                }
                if (!isRunning) break
                val asrMs = SystemClock.elapsedRealtime() - asrStart
                if (source.isBlank()) {
                    publishStatus("PIPELINE_SILENT", "ข้ามเสียงเงียบ/BGM (${asrMs}ms)")
                    continue
                }
                val delta = extractNewDelta(source)
                if (delta.isBlank()) continue
                textQueue.trySend(delta to asrMs)
            }
        }

        // ── Stage 2 Coroutine: Gemini 3.5 Flash-Lite with Batch Coalescing ─────
        serviceScope.launch {
            while (isRunning) {
                val first = textQueue.receiveCatching().getOrNull() ?: break
                if (!isRunning) break

                // Coalesce any extra transcripts that arrived while translating the previous turn
                val batchTexts = mutableListOf(first.first)
                var latestAsrMs = first.second
                while (batchTexts.size < 4) {
                    val extra = textQueue.tryReceive().getOrNull() ?: break
                    batchTexts.add(extra.first)
                    latestAsrMs = extra.second
                }
                val mergedSource = batchTexts.joinToString(" ")

                if (GeminiClient.isTranslationCoolingDown()) {
                    val waitSeconds = GeminiClient.translationCooldownRemainingMs() / 1000L
                    publishStatus("PIPELINE_PAUSED_QUOTA", "พักโควต้าชั่วคราว เหลือ ${waitSeconds}s")
                    continue
                }

                val transStart = SystemClock.elapsedRealtime()
                publishStatus("PIPELINE_STREAMING", "กำลังแปล: ${mergedSource.take(40)}")

                val translated = try {
                    GeminiClient.streamTranslateTextWithContext(
                        apiKey = geminiApiKey.orEmpty(),
                        sourceText = mergedSource,
                        contextPairs = contextBuffer.snapshot(),
                        sceneSummary = contextBuffer.sceneSummary(),
                        customPrompt = translationPrompt
                    ) { partial ->
                        if (isRunning && partial.isNotBlank()) {
                            withContext(Dispatchers.Main) { previewSubtitle(partial) }
                        }
                    }
                } catch (error: Exception) {
                    if (!isRunning) break
                    val status = if (error is GeminiClient.TranslationQuotaException) {
                        "TRANSLATION_QUOTA_EXCEEDED"
                    } else {
                        "TRANSLATION_ERROR"
                    }
                    publishStatus(status, error.message ?: error.javaClass.simpleName)
                    Log.e(TAG, "Gemini translation failed", error)
                    ""
                }

                if (!isRunning) break
                val totalMs = latestAsrMs + (SystemClock.elapsedRealtime() - transStart)
                val clean = GeminiClient.sanitizeSubtitle(translated)
                if (clean.isBlank()) continue

                contextBuffer.addPair(mergedSource, clean)
                publishStatus("PIPELINE_OVERLAY", "LIVE=${totalMs}ms (ASR=${latestAsrMs}ms)")
                withContext(Dispatchers.Main) { broadcastSubtitle(clean) }
                appendLog(clean)

                if (contextBuffer.totalAdded() % 12 == 0) {
                    val snapshot = contextBuffer.snapshot()
                    val prevSummary = contextBuffer.sceneSummary()
                    val key = geminiApiKey.orEmpty()
                    serviceScope.launch {
                        if (!isRunning) return@launch
                        val updatedSummary = GeminiClient.summarizeSceneContext(key, snapshot, prevSummary)
                        if (isRunning && updatedSummary.isNotBlank()) {
                            contextBuffer.updateSceneSummary(updatedSummary)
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
            publishStatus("ERROR", "AudioRecord buffer size ไม่ถูกต้อง: $minBufferSize")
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
        publishStatus("AUDIO_RUNNING", "จับเสียง 16 kHz → SenseVoice → Gemini 3.5")

        captureThread = thread(name = "AudioCaptureThread", isDaemon = true) {
            val segmenter = VoiceActivitySegmenter(
                sampleRate = SAMPLE_RATE,
                silenceThresholdMs = vadSilenceMs,
                maxUtteranceMs = vadMaxMs,
                softLimitMs = (vadMaxMs * 0.62).coerceIn(900.0, vadMaxMs - 300.0),
                preRollMs = 200.0
            )
            activeSegmenter = segmenter
            val buffer = ByteArray(maxOf(minBufferSize, 2048))
            try {
                while (isRunning && !Thread.currentThread().isInterrupted) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0 && isRunning) {
                        segmenter.push(buffer, read).forEach { utterance ->
                            if (isRunning) {
                                publishStatus("VAD_SPEECH", "ส่งเสียงเข้า SenseVoice (${utterance.size} bytes)")
                                pcmQueue.trySend(utterance)
                            }
                        }
                    } else if (read < 0) {
                        if (isRunning) publishStatus("ERROR", "AudioRecord.read returned $read")
                        break
                    }
                }
                // Rule 3: Do NOT flush trailing audio on stop so nothing leaks after user taps Stop
            } catch (error: Exception) {
                if (isRunning) publishStatus("ERROR", error.message ?: error.javaClass.simpleName)
            } finally {
                activeSegmenter = null
                runCatching { recorder.stop() }
                recorder.release()
                if (audioRecord === recorder) audioRecord = null
            }
        }
    }

    private fun publishStatus(status: String, detail: String) {
        val safeDetail = detail.take(300)
        Log.i(TAG, "STATUS[$status] $safeDetail")
        getSharedPreferences("runtime_diagnostics", MODE_PRIVATE).edit()
            .putString("last_status", status)
            .putString("last_detail", safeDetail)
            .apply()
        sendBroadcast(Intent(MainActivity.ACTION_RUNTIME_STATUS).apply {
            setPackage(packageName)
            putExtra("status", status)
            putExtra("detail", safeDetail)
        })
    }

    private fun previewSubtitle(partial: String) {
        if (!isRunning || partial.isBlank()) return
        val previewOutput = joinWithSingleSpace(translatedTranscript, partial)
        subtitleSequence += 1
        overlayController?.updateTranscripts("", previewOutput, subtitleSequence)
    }

    private fun broadcastSubtitle(translated: String) {
        if (!isRunning) return
        sendBroadcast(Intent(MainActivity.ACTION_NEW_SUBTITLE).apply {
            setPackage(packageName)
            putExtra("subtitle_text", translated)
        })
        translatedTranscript = joinWithSingleSpace(translatedTranscript, translated)
        subtitleSequence += 1
        overlayController?.updateTranscripts("", translatedTranscript, subtitleSequence)
    }

    private fun joinWithSingleSpace(existing: String, next: String): String {
        val left = existing.trim()
        val right = next.trim()
        if (right.isBlank()) return left
        if (left.isBlank()) return right
        return "$left $right".takeLast(6000)
    }

    private fun appendLog(text: String) {
        logFilePath?.let { path ->
            runCatching { FileWriter(File(path), true).use { it.append(text).append(" ") } }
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
        // Rule 3: Instant Stop -> flip flag, cancel all in-flight HTTP immediately, close channels
        isRunning = false
        SenseVoiceClient.cancelAll()
        GeminiClient.cancelAll()
        audioChannel?.close()
        transcriptChannel?.close()
        audioChannel = null
        transcriptChannel = null
        runCatching { audioRecord?.stop() }
        captureThread?.interrupt()
        runCatching { captureThread?.join(300) }
        serviceScope.cancel()
        mediaProjection?.stop()
        mediaProjection = null
        overlayController?.hide()
        overlayController = null
        runCatching { unregisterReceiver(settingsReceiver) }
        publishStatus("STOPPED", "หยุดการทำงานทันทีแล้ว")
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = null

    companion object {
        private const val TAG = "Sub7Live"
        private const val NOTIFICATION_ID = 0x13cf4ed
        private const val SAMPLE_RATE = 16000
        const val DEFAULT_VAD_SILENCE_MS = 240.0
        const val DEFAULT_VAD_MAX_MS = 2600.0
    }
}
