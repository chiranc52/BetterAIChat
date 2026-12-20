package com.betteraichat.tools

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.betteraichat.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.FloatBuffer
import java.util.Collections
import java.util.Locale

class WakeWordService : Service() {

    private val tag = "WakeWordService"
    private val channelId = "wake_word_channel"
    private val notificationId = 1001

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var audioRecord: AudioRecord? = null
    private var ortEnv: OrtEnvironment? = null
    private var melspecSession: OrtSession? = null
    private var embeddingSession: OrtSession? = null
    private var wakeWordSession: OrtSession? = null

    private var isListening = false
    private val sampleRate = 16000
    private val chunkSize = 1280 // 80ms at 16kHz
    private val wakeThreshold = 0.4f // కొంచెం சென்சிட்டிவா வச்சிருக்கேன்

    // Buffers for openWakeWord pipeline
    private val melBuffer = mutableListOf<FloatArray>()
    private val embeddingBuffer = mutableListOf<FloatArray>()
    private var lastTriggerTime = 0L
    private var lastNotifyTime = 0L
    private var maxScoreSinceNotify = 0f

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundServiceNotification()
        initModelsAndStart()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Jarvis Wake Word",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Listening for 'Hey Jarvis' in the background"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Jarvis Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundServiceNotification() {
        val notification = buildNotification("Listening for 'Hey Jarvis'...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(notificationId, notification)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(notificationId, buildNotification(text))
    }

    private fun loadModelBytes(assetName: String): ByteArray {
        return assets.open(assetName).use { it.readBytes() }
    }

    private fun initModelsAndStart() {
        serviceScope.launch {
            try {
                ortEnv = OrtEnvironment.getEnvironment()
                val options = OrtSession.SessionOptions()

                melspecSession = ortEnv?.createSession(loadModelBytes("melspectrogram.onnx"), options)
                embeddingSession = ortEnv?.createSession(loadModelBytes("embedding_model.onnx"), options)
                wakeWordSession = ortEnv?.createSession(loadModelBytes("hey_jarvis_v0.1.onnx"), options)

                Log.d(tag, "All 3 ONNX models loaded successfully!")
                updateNotification("Models Ready! Say 'Hey Jarvis'")
                startAudioLoop()
            } catch (e: Exception) {
                Log.e(tag, "Failed to initialize ONNX models", e)
                updateNotification("Model Error: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioLoop() {
        val minBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBufferSize, chunkSize * 4)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize
        )

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(tag, "AudioRecord initialization failed")
            updateNotification("Mic Init Failed!")
            return
        }

        audioRecord?.startRecording()
        isListening = true

        val audioBuffer = ShortArray(chunkSize)
        val floatBuffer = FloatArray(chunkSize)

        while (isListening && serviceScope.isActive) {
            val read = audioRecord?.read(audioBuffer, 0, chunkSize) ?: 0
            if (read == chunkSize) {
                for (i in 0 until chunkSize) {
                    floatBuffer[i] = audioBuffer[i].toFloat() / 32768.0f
                }
                processAudioChunk(floatBuffer)
            }
        }
    }

    private fun processAudioChunk(pcmFloat: FloatArray) {
        val env = ortEnv ?: return
        val melSession = melspecSession ?: return
        val embSession = embeddingSession ?: return
        val wwSession = wakeWordSession ?: return

        try {
            // 1. Run Mel-spectrogram model
            val melInputName = melSession.inputNames.iterator().next()
            val melTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(pcmFloat),
                longArrayOf(1, pcmFloat.size.toLong())
            )
            val melResult = melSession.run(Collections.singletonMap(melInputName, melTensor))
            val melOutput = melResult[0].value as Array<Array<Array<FloatArray>>>
            melTensor.close()
            melResult.close()

            // Flatten mel frames (shape: [1, 1, N, 32])
            for (frame in melOutput[0][0]) {
                val scaled = FloatArray(frame.size) { i -> (frame[i] / 10.0f) + 2.0f }
                melBuffer.add(scaled)
            }

            // Need at least 76 mel frames for embedding model
            while (melBuffer.size >= 76) {
                val embInputData = FloatArray(76 * 32)
                for (i in 0 until 76) {
                    System.arraycopy(melBuffer[i], 0, embInputData, i * 32, 32)
                }
                // Slide window by 8 frames
                repeat(8) { melBuffer.removeAt(0) }

                // 2. Run Embedding model
                val embInputName = embSession.inputNames.iterator().next()
                val embTensor = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(embInputData),
                    longArrayOf(1, 76, 32, 1)
                )
                val embResult = embSession.run(Collections.singletonMap(embInputName, embTensor))
                val embOutput = embResult[0].value as Array<Array<Array<FloatArray>>>
                embTensor.close()
                embResult.close()

                val embeddingVector = embOutput[0][0][0] // 96 floats
                embeddingBuffer.add(embeddingVector)

                if (embeddingBuffer.size > 16) {
                    embeddingBuffer.removeAt(0)
                }

                // 3. Run "Hey Jarvis" Wake Word model when we have 16 embeddings
                if (embeddingBuffer.size == 16) {
                    val wwInputData = FloatArray(16 * 96)
                    for (i in 0 until 16) {
                        System.arraycopy(embeddingBuffer[i], 0, wwInputData, i * 96, 96)
                    }

                    val wwInputName = wwSession.inputNames.iterator().next()
                    val wwTensor = OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(wwInputData),
                        longArrayOf(1, 16, 96)
                    )
                    val wwResult = wwSession.run(Collections.singletonMap(wwInputName, wwTensor))
                    val wwScore = (wwResult[0].value as Array<FloatArray>)[0][0]
                    wwTensor.close()
                    wwResult.close()

                    if (wwScore > maxScoreSinceNotify) maxScoreSinceNotify = wwScore
                    val now = System.currentTimeMillis()
                    if (now - lastNotifyTime > 1000L) {
                        lastNotifyTime = now
                        val formatted = String.format(Locale.US, "%.3f", maxScoreSinceNotify)
                        updateNotification("Listening... (Peak Score: $formatted)")
                        maxScoreSinceNotify = 0f
                    }

                    if (wwScore > wakeThreshold) {
                        if (now - lastTriggerTime > 2500L) {
                            lastTriggerTime = now
                            Log.d(tag, "WAKE WORD DETECTED! Score: $wwScore")
                            updateNotification("WAKE WORD DETECTED! (${String.format(Locale.US, "%.2f", wwScore)})")
                            onWakeWordDetected()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Inference error", e)
            updateNotification("Inference Error: ${e.message}")
        }
    }

    private fun onWakeWordDetected() {
        // சின்ன பீப் சவுண்ட் (வாய்ஸ் கேட்டுருச்சுன்னு தெரிய)
        runCatching {
            val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("WAKE_WORD_TRIGGERED", true)
        }
        startActivity(launchIntent)
    }

    override fun onDestroy() {
        isListening = false
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null

        melspecSession?.close()
        embeddingSession?.close()
        wakeWordSession?.close()
        ortEnv?.close()

        serviceScope.cancel()
        super.onDestroy()
    }
}
