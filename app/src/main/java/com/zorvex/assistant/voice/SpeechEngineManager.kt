package com.zorvex.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import java.util.Locale

class SpeechEngineManager(
    private val context: Context,
    private val onStateChanged: (String) -> Unit,
    private val onPartialTranscript: (String) -> Unit,
    private val onTranscript: (String, List<String>, Float) -> Unit,
    private val onError: (String) -> Unit
) : TextToSpeech.OnInitListener {

    @Volatile
    var talkOverEnabled: Boolean = true

    @Volatile
    var continuousModeEnabled: Boolean = true

    @Volatile
    var isListeningNow: Boolean = false
        private set

    @Volatile
    var isSpeakingNow: Boolean = false
        private set

    private var userWantsContinuous = false
    private var activeLanguageTag = "auto"
    private var pendingRestart = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = TextToSpeech(context, this)
    private var ttsReady = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.language = Locale("en", "IN")
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    isSpeakingNow = true
                    if (!talkOverEnabled && isListeningNow) {
                        mainHandler.post {
                            runCatching { speechRecognizer?.cancel() }
                            isListeningNow = false
                        }
                    }
                    onStateChanged("SPEAKING")
                }

                override fun onDone(utteranceId: String?) {
                    isSpeakingNow = false
                    if (userWantsContinuous && continuousModeEnabled) {
                        scheduleContinuousRestart(320L)
                    } else {
                        onStateChanged("STANDBY")
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    isSpeakingNow = false
                    if (userWantsContinuous && continuousModeEnabled) {
                        scheduleContinuousRestart(420L)
                    } else {
                        onStateChanged("STANDBY")
                    }
                }
            })
        }
    }

    fun startListening(languageTag: String = "auto"): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            userWantsContinuous = false
            onError("Microphone permission is required for Speech Recognition.")
            return false to "Microphone permission is required."
        }
        if (!isAvailable()) {
            userWantsContinuous = false
            onError("Android Speech Recognition service is not available on this device.")
            return false to "Android Speech Recognition is unavailable on this device."
        }

        activeLanguageTag = languageTag.ifBlank { "auto" }
        userWantsContinuous = true

        if (!talkOverEnabled && isSpeakingNow) {
            stopSpeaking()
        }

        startRecognizerSession()
        return true to "Continuous Speech Recognition listening (${activeLanguageTag})…"
    }

    private fun startRecognizerSession() {
        mainHandler.post {
            if (!userWantsContinuous) return@post
            pendingRestart = false
            runCatching { speechRecognizer?.destroy() }
            isListeningNow = true

            val resolvedLocale = when (activeLanguageTag.lowercase(Locale.ROOT)) {
                "hi-in", "hi" -> "hi-IN"
                "bn-in", "bn" -> "bn-IN"
                "en-in", "en" -> "en-IN"
                else -> "en-IN" // en-IN handles Hinglish + Indian English accents best; Hindi/Bengali also picked via alternates/chips
            }

            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        isListeningNow = true
                        onStateChanged("LISTENING")
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        isListeningNow = false
                        if (userWantsContinuous) {
                            onStateChanged("THINKING")
                        }
                    }

                    override fun onError(error: Int) {
                        isListeningNow = false
                        val benign = error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        if (userWantsContinuous && continuousModeEnabled && benign) {
                            val delay = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 550L else 280L
                            scheduleContinuousRestart(delay)
                            return
                        }
                        if (!benign) {
                            userWantsContinuous = false
                            onStateChanged("ERROR")
                            onError(describeRecognizerError(error))
                        } else {
                            onStateChanged("STANDBY")
                            onError(describeRecognizerError(error))
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isListeningNow = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                        val best = matches.firstOrNull().orEmpty()
                        val bestScore = scores?.firstOrNull() ?: 0.88f

                        if (best.isNotBlank()) {
                            onTranscript(best, matches, bestScore)
                            if (userWantsContinuous && continuousModeEnabled && !isSpeakingNow) {
                                scheduleContinuousRestart(650L)
                            }
                        } else if (userWantsContinuous && continuousModeEnabled) {
                            scheduleContinuousRestart(300L)
                        } else {
                            onStateChanged("STANDBY")
                            onError("No speech detected. Try speaking clearly.")
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val partial = matches?.firstOrNull().orEmpty()
                        if (partial.isNotBlank()) {
                            onPartialTranscript(partial)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, resolvedLocale)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 700L)
            }
            runCatching { speechRecognizer?.startListening(intent) }.onFailure { err ->
                isListeningNow = false
                userWantsContinuous = false
                onStateChanged("ERROR")
                onError("Could not start Android SpeechRecognizer: ${err.localizedMessage}")
            }
        }
    }

    private fun scheduleContinuousRestart(delayMs: Long) {
        if (!userWantsContinuous || !continuousModeEnabled || pendingRestart) return
        pendingRestart = true
        mainHandler.postDelayed({
            pendingRestart = false
            if (userWantsContinuous && continuousModeEnabled && (talkOverEnabled || !isSpeakingNow)) {
                startRecognizerSession()
            }
        }, delayMs)
    }

    fun resumeContinuousIfNeeded() {
        if (userWantsContinuous && continuousModeEnabled && !isListeningNow && !isSpeakingNow) {
            scheduleContinuousRestart(360L)
        }
    }

    fun stopListening() {
        userWantsContinuous = false
        pendingRestart = false
        mainHandler.post {
            isListeningNow = false
            runCatching { speechRecognizer?.stopListening() }
            runCatching { speechRecognizer?.cancel() }
            onStateChanged("STANDBY")
        }
    }

    fun speak(text: String, languageTag: String = "en-IN") {
        mainHandler.post {
            if (!ttsReady || text.isBlank()) {
                isSpeakingNow = false
                if (userWantsContinuous && continuousModeEnabled) {
                    scheduleContinuousRestart(300L)
                } else {
                    onStateChanged("STANDBY")
                }
                return@post
            }
            val locale = when {
                languageTag.startsWith("bn", ignoreCase = true) -> Locale("bn", "IN")
                languageTag.startsWith("hi", ignoreCase = true) -> Locale("hi", "IN")
                else -> Locale("en", "IN")
            }
            tts?.language = locale
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "zorvex_${System.currentTimeMillis()}")
        }
    }

    fun stopSpeaking() {
        mainHandler.post {
            isSpeakingNow = false
            tts?.stop()
        }
    }

    fun destroy() {
        userWantsContinuous = false
        pendingRestart = false
        mainHandler.post {
            isListeningNow = false
            isSpeakingNow = false
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            tts?.stop()
            tts?.shutdown()
            tts = null
        }
    }

    private fun describeRecognizerError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error in SpeechRecognizer."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for Phone Speech Service."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error in Android Speech Recognition. Retry."
        SpeechRecognizer.ERROR_NO_MATCH -> "Could not recognize speech clearly. Try again."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy; tap Retry."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech input heard."
        else -> "Phone Speech Service error (code $code)."
    }
}
