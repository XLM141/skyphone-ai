package com.skyphone.overlay.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.skyphone.overlay.OverlayLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.math.sqrt

class VoiceUnavailable(message: String) : Exception(message)

/**
 * Speech → text.
 *  - "system": Android SpeechRecognizer, preferring the on-device recognizer (no network, lowest latency).
 *  - "cloud": records locally with voice-activity detection, then one OpenAI-compatible transcription call.
 * If the system recognizer is missing (common on ROMs without Google services) and cloud ASR is
 * configured, it falls back automatically.
 */
class VoiceInput(private val context: Context) {

    suspend fun listen(cfg: AiConfig, onPartial: (String) -> Unit): String? {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw VoiceUnavailable("没有麦克风权限")
        }
        val useCloud = cfg.asrMode == AiConfig.ASR_CLOUD && cfg.cloudAsrConfigured
        if (useCloud) return cloud(cfg, onPartial)
        if (!SpeechRecognizer.isRecognitionAvailable(context) && !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            if (cfg.cloudAsrConfigured) return cloud(cfg, onPartial)
            throw VoiceUnavailable("本机没有系统语音识别，请在设置里填写云端语音识别")
        }
        return system(onPartial)
    }

    private suspend fun system(onPartial: (String) -> Unit): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            val recognizer = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                else SpeechRecognizer.createSpeechRecognizer(context)
            OverlayLog.i("voice: system recognizer onDevice=$onDevice")
            fun finish(text: String?) {
                if (cont.isActive) cont.resume(text)
                runCatching { recognizer.destroy() }
            }
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = onPartial("")
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onPartialResults(partialResults: Bundle?) {
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial)
                }
                override fun onResults(results: Bundle?) =
                    finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
                override fun onError(error: Int) {
                    OverlayLog.w("voice: recognizer error=$error")
                    finish(null)
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
            recognizer.startListening(intent)
            cont.invokeOnCancellation { runCatching { recognizer.cancel(); recognizer.destroy() } }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun cloud(cfg: AiConfig, onPartial: (String) -> Unit): String? {
        val pcm = withContext(Dispatchers.IO) { recordUtterance(onPartial) } ?: return null
        onPartial("识别中…")
        LlmClient.warmUp(cfg)
        return LlmClient.transcribe(cfg, wav(pcm)).ifBlank { null }
    }

    /** Records 16 kHz mono until ~700 ms of silence after speech. Energy-based VAD with noise calibration. */
    @SuppressLint("MissingPermission")
    private suspend fun recordUtterance(onPartial: (String) -> Unit): ByteArray? {
        val rate = 16_000
        val frame = 320 // 20 ms
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, frame * 2 * 10))
        if (rec.state != AudioRecord.STATE_INITIALIZED) throw VoiceUnavailable("麦克风被占用")
        val out = ByteArrayOutputStream()
        val buf = ShortArray(frame)
        val bytes = ByteBuffer.allocate(frame * 2).order(ByteOrder.LITTLE_ENDIAN)
        var noise = 0.0
        var frames = 0
        var speechFrames = 0
        var silenceFrames = 0
        var started = false
        try {
            rec.startRecording()
            onPartial("")
            while (currentCoroutineContext().isActive) {
                val n = rec.read(buf, 0, frame)
                if (n <= 0) continue
                frames++
                var sum = 0.0
                for (i in 0 until n) sum += buf[i] * buf[i].toDouble()
                val rms = sqrt(sum / n)
                if (frames <= 10) { noise += rms / 10; continue }
                val threshold = maxOf(noise * 3.0, 450.0)
                bytes.clear()
                for (i in 0 until n) bytes.putShort(buf[i])
                if (started || rms > threshold) out.write(bytes.array(), 0, n * 2)
                if (rms > threshold) {
                    speechFrames++
                    silenceFrames = 0
                    if (speechFrames >= 3) started = true
                } else if (started) {
                    silenceFrames++
                }
                if (started && silenceFrames >= 35) break        // 700 ms of silence
                if (!started && frames > 300) return null       // 6 s with no speech
                if (frames > 750) break                          // 15 s max
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        return if (started) out.toByteArray() else null
    }

    private fun wav(pcm: ByteArray, rate: Int = 16_000): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2)
            putShort(2); putShort(16); put("data".toByteArray()); putInt(pcm.size)
        }
        return header.array() + pcm
    }
}
