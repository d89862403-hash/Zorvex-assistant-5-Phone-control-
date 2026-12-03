package com.zorvex.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Battery-conscious foreground wake-word detector.
 *
 * Android OS restricts third-party apps from running screen-off DSP hotword
 * detection (CAPTURE_AUDIO_HOTWORD is privileged/OEM-only). Instead, this engine:
 * 1. Runs a low-power on-device acoustic VAD loop on 16kHz PCM only while the
 *    foreground service is active and the screen is interactive.
 * 2. Invokes Android's SpeechRecognizer only when sustained vocal energy exceeds
 *    the adaptive ambient noise floor (avoiding continuous cloud streaming).
 * 3. Automatically yields the microphone whenever Gemini Live or manual speech
 *    recognition is active.
 */
class WakeWordEngine(
    private val context: Context,
    private val onWakeWordDetected: (String) -> Unit,
    private val onStateChanged: (Boolean, String) -> Unit
) {

    private val running = AtomicBoolean(false)
    private val pausedForActiveVoice = AtomicBoolean(false)
    private val verifyingSpeech = AtomicBoolean(false)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private var audioRecord: AudioRecord? = null
    private var vadThread: Thread? = null
    private var verifierRecognizer: SpeechRecognizer? = null
    private var lastTriggerMs = 0L

    fun isRunning(): Boolean = running.get()

    fun isPaused(): Boolean = pausedForActiveVoice.get()

    fun start(): Pair<Boolean, String> {
        if (running.get()) {
            return true to "Foreground wake-word detection is active."
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false to "Microphone permission is required for foreground wake-word detection."
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            return false to "Android Speech Recognition service is unavailable on this device for wake-word verification."
        }

        running.set(true)
        pausedForActiveVoice.set(false)
        verifyingSpeech.set(false)
        startVadLoop()
        onStateChanged(true, "Listening for 'Hey ZORVEX' while foreground service is active")
        return true to "Wake word active (foreground mic + low-power voice gate; screen-off hotword is restricted by Android OS)."
    }

    fun pauseForActiveSpeech() {
        if (!running.get()) return
        pausedForActiveVoice.set(true)
        releaseVadAudioRecord()
        mainHandler.post {
            runCatching { verifierRecognizer?.destroy() }
            verifierRecognizer = null
            verifyingSpeech.set(false)
        }
    }

    fun resumeAfterActiveSpeech() {
        if (!running.get()) return
        pausedForActiveVoice.set(false)
        if (vadThread == null || vadThread?.isAlive != true) {
            startVadLoop()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        pausedForActiveVoice.set(false)
        verifyingSpeech.set(false)
        vadThread?.interrupt()
        vadThread = null
        releaseVadAudioRecord()
        mainHandler.post {
            runCatching { verifierRecognizer?.destroy() }
            verifierRecognizer = null
        }
        onStateChanged(false, "Wake word stopped")
    }

    private fun startVadLoop() {
        if (!running.get() || pausedForActiveVoice.get()) return
        vadThread?.interrupt()
        vadThread = thread(start = true, name = "zorvex-wakeword-vad") {
            var ambientFloor = 0.012f
            var consecutiveSpeechFrames = 0

            while (running.get() && !Thread.currentThread().isInterrupted) {
                if (pausedForActiveVoice.get() || verifyingSpeech.get()) {
                    releaseVadAudioRecord()
                    runCatching { Thread.sleep(220) }
                    continue
                }

                // Battery safeguard: do not continuously capture audio while screen is off
                val screenOn = powerManager?.isInteractive ?: true
                if (!screenOn) {
                    releaseVadAudioRecord()
                    consecutiveSpeechFrames = 0
                    runCatching { Thread.sleep(600) }
                    continue
                }

                val record = ensureAudioRecord()
                if (record == null) {
                    runCatching { Thread.sleep(500) }
                    continue
                }

                val buf = ByteArray(1920) // ~60ms @ 16kHz 16-bit mono
                val read = runCatching { record.read(buf, 0, buf.size) }.getOrDefault(-1)
                if (read > 0) {
                    val rms = computeRms(buf, read)
                    val threshold = maxOf(ambientFloor * 2.5f, 0.026f)
                    if (rms > threshold) {
                        consecutiveSpeechFrames += 1
                    } else {
                        consecutiveSpeechFrames = 0
                        ambientFloor = (ambientFloor * 0.92f) + (rms * 0.08f)
                    }

                    val now = System.currentTimeMillis()
                    if (consecutiveSpeechFrames >= 2 && now - lastTriggerMs > 3000L) {
                        consecutiveSpeechFrames = 0
                        // Release AudioRecord before starting SpeechRecognizer so mic is free
                        releaseVadAudioRecord()
                        triggerPhraseVerification()
                    }
                }

                val sleepMs = if (powerManager?.isPowerSaveMode == true) 110L else 25L
                runCatching { Thread.sleep(sleepMs) }
            }

            releaseVadAudioRecord()
        }
    }

    private fun ensureAudioRecord(): AudioRecord? {
        audioRecord?.let { existing ->
            if (existing.state == AudioRecord.STATE_INITIALIZED) return existing
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3840)

        return try {
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording()
                audioRecord = rec
                rec
            } else {
                rec.release()
                null
            }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun releaseVadAudioRecord() {
        audioRecord?.let { rec ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        audioRecord = null
    }

    private fun triggerPhraseVerification() {
        if (!running.get() || pausedForActiveVoice.get()) return
        if (!verifyingSpeech.compareAndSet(false, true)) return

        mainHandler.post {
            if (!running.get() || pausedForActiveVoice.get()) {
                verifyingSpeech.set(false)
                return@post
            }

            runCatching { verifierRecognizer?.destroy() }
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            verifierRecognizer = recognizer

            val finishVerification = { matchedPhrase: String? ->
                runCatching { recognizer.destroy() }
                if (verifierRecognizer === recognizer) {
                    verifierRecognizer = null
                }
                verifyingSpeech.set(false)
                if (!matchedPhrase.isNullOrBlank() && running.get() && !pausedForActiveVoice.get()) {
                    lastTriggerMs = System.currentTimeMillis()
                    onWakeWordDetected(matchedPhrase)
                }
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onPartialResults(partialResults: Bundle?) {
                    val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
                    val match = partials.firstOrNull { isWakePhrase(it) }
                    if (match != null) {
                        finishVerification(match)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val match = matches?.firstOrNull { isWakePhrase(it) }
                    finishVerification(match)
                }

                override fun onError(error: Int) {
                    finishVerification(null)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }

            runCatching { recognizer.startListening(intent) }.onFailure {
                finishVerification(null)
            }
        }
    }

    private fun isWakePhrase(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.contains("zorvex") ||
            lower.contains("jorvex") ||
            lower.contains("zorvec") ||
            lower.contains("ज़ोरवेक्स") ||
            lower.contains("जोरवेक्स")
    }

    private fun computeRms(buf: ByteArray, length: Int): Float {
        var sumSq = 0.0
        val samples = length / 2
        if (samples <= 0) return 0f
        var i = 0
        while (i + 1 < length) {
            val low = buf[i].toInt() and 0xFF
            val high = buf[i + 1].toInt()
            val sample = (high shl 8) or low
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        return sqrt(sumSq / samples).toFloat()
    }

    companion object {
        private const val SAMPLE_RATE = 16000
    }
}
