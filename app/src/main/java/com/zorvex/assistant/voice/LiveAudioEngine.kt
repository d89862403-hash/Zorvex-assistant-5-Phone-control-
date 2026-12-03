package com.zorvex.assistant.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Base64
import androidx.core.content.ContextCompat
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

class LiveAudioEngine(
    private val context: Context,
    private val onPcmInputChunk: (String) -> Unit,
    private val onAudioLevel: (Float) -> Unit,
    private val onError: (String) -> Unit
) {

    @Volatile
    var talkOverEnabled: Boolean = true

    private val running = AtomicBoolean(false)
    private val playbackQueue = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var playbackActiveUntilMs: Long = 0L

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null

    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
            focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            flushPlayback()
        }
    }

    fun isRunning(): Boolean = running.get()

    fun isActivelySpeaking(): Boolean {
        return playbackQueue.isNotEmpty() || System.currentTimeMillis() < playbackActiveUntilMs
    }

    fun start(): Boolean {
        if (running.get()) return true

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onError("Microphone permission is required for Gemini Live.")
            return false
        }

        val minCaptureBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minCaptureBuf * 2
            )
        } catch (e: SecurityException) {
            onError("Microphone permission denied: ${e.localizedMessage}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onError("Failed to initialize low-latency microphone capture.")
            return false
        }

        val sessionId = record.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
        }

        val minPlayBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUTPUT_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minPlayBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            record.release()
            track.release()
            onError("Failed to initialize 24kHz PCM audio output.")
            return false
        }

        requestAudioFocus()
        audioRecord = record
        audioTrack = track
        playbackQueue.clear()
        playbackActiveUntilMs = 0L
        running.set(true)

        record.startRecording()
        track.play()

        captureThread = thread(start = true, name = "zorvex-live-mic") {
            val readBuffer = ByteArray(1280) // 40ms @ 16kHz 16-bit mono
            while (running.get()) {
                val read = record.read(readBuffer, 0, readBuffer.size)
                if (read > 0) {
                    // When Talk Over ZORVEX is OFF, pause mic upload while ZORVEX speaks
                    if (!talkOverEnabled && isActivelySpeaking()) {
                        continue
                    }
                    val rms = computePcm16Rms(readBuffer, read)
                    onAudioLevel((rms * 5f).coerceIn(0f, 1f))
                    val b64 = Base64.encodeToString(readBuffer, 0, read, Base64.NO_WRAP)
                    onPcmInputChunk(b64)
                }
            }
        }

        playbackThread = thread(start = true, name = "zorvex-live-speaker") {
            while (running.get()) {
                try {
                    val chunk = playbackQueue.take()
                    if (!running.get() || chunk.isEmpty()) continue
                    val durationMs = ((chunk.size / 2) * 1000L) / OUTPUT_SAMPLE_RATE
                    playbackActiveUntilMs = System.currentTimeMillis() + durationMs + 180L
                    val rms = computePcm16Rms(chunk, chunk.size)
                    onAudioLevel((rms * 4f).coerceIn(0f, 1f))
                    track.write(chunk, 0, chunk.size)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        return true
    }

    fun enqueueOutputPcm(base64Pcm: String) {
        if (!running.get() || base64Pcm.isBlank()) return
        val bytes = Base64.decode(base64Pcm, Base64.DEFAULT)
        if (bytes.isNotEmpty()) {
            playbackActiveUntilMs = System.currentTimeMillis() + 260L
            playbackQueue.offer(bytes)
        }
    }

    fun flushPlayback() {
        playbackQueue.clear()
        playbackActiveUntilMs = 0L
        audioTrack?.let { track ->
            runCatching {
                track.pause()
                track.flush()
                if (running.get()) track.play()
            }
        }
        onAudioLevel(0f)
    }

    fun stop() {
        if (!running.getAndSet(false)) return

        playbackQueue.clear()
        playbackActiveUntilMs = 0L
        playbackQueue.offer(ByteArray(0))

        captureThread?.interrupt()
        playbackThread?.interrupt()
        captureThread = null
        playbackThread = null

        runCatching { audioRecord?.stop() }
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        runCatching { audioRecord?.release() }
        echoCanceler = null
        noiseSuppressor = null
        audioRecord = null

        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null

        abandonAudioFocus()
        onAudioLevel(0f)
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusListener)
        }
    }

    private fun computePcm16Rms(buf: ByteArray, length: Int): Float {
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
        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000
    }
}
