package com.aagna.os.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * Native 16 kHz PCM16 mono audio engine:
 * - AudioRecord with hardware AcousticEchoCanceler + AudioManager.MODE_IN_COMMUNICATION
 *   emitting 100 ms (3,200 byte) chunks.
 * - Software 300 ms echo cooldown gate (`isSpeakingOrCooldown`) so speakerphone TTS
 *   never self-triggers STT barge-in on budget Android devices.
 * - AudioTrack supporting <20 ms pause/flush barge-in.
 */
class VoiceAudioEngine(
    private val onPcmChunk: (ByteArray) -> Unit,
    private val onRmsLevel: (Float) -> Unit = {},
    context: Context? = null
) {
    private val audioManager: AudioManager? =
        context?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var previousAudioMode: Int? = null

    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var recordJob: Job? = null
    private var track: AudioTrack? = null
    private val trackLock = Any()

    @Volatile private var lastPlaybackWriteMs: Long = 0L

    /** True while TTS audio was written within the last 300 ms (echo tail guard). */
    val isSpeakingOrCooldown: Boolean
        get() = (System.currentTimeMillis() - lastPlaybackWriteMs) < ECHO_COOLDOWN_MS

    @SuppressLint("MissingPermission")
    fun startRecording(scope: CoroutineScope) {
        stopRecording()
        enterCommunicationMode()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES_100MS * 2)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            restoreAudioMode()
            return
        }
        if (AcousticEchoCanceler.isAvailable()) {
            aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
        }
        recorder = rec
        rec.startRecording()

        recordJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(CHUNK_BYTES_100MS)
            while (isActive) {
                val read = rec.read(buf, 0, buf.size)
                if (read > 0) {
                    val out = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                    val rms = computeRms(out)
                    // Software echo gate: suppress low-energy speaker bleed during TTS cooldown,
                    // while still allowing loud human barge-in (> 0.14 RMS) through immediately.
                    if (!isSpeakingOrCooldown || rms >= BARGE_IN_RMS_OVERRIDE) {
                        onPcmChunk(out)
                    }
                    onRmsLevel(rms)
                }
            }
        }
    }

    fun stopRecording() {
        recordJob?.cancel()
        recordJob = null
        try {
            aec?.release()
        } catch (_: Exception) {}
        aec = null
        try {
            recorder?.stop()
        } catch (_: Exception) {}
        try {
            recorder?.release()
        } catch (_: Exception) {}
        recorder = null
        restoreAudioMode()
    }

    private fun enterCommunicationMode() {
        val am = audioManager ?: return
        try {
            if (previousAudioMode == null) {
                previousAudioMode = am.mode
            }
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
        } catch (_: Exception) {}
    }

    private fun restoreAudioMode() {
        val am = audioManager ?: return
        val prev = previousAudioMode ?: return
        previousAudioMode = null
        try {
            am.mode = prev
        } catch (_: Exception) {}
    }

    fun ensurePlaybackTrack(): AudioTrack {
        synchronized(trackLock) {
            val existing = track
            if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) return existing
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_BYTES_100MS * 4)

            val created = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            created.play()
            track = created
            return created
        }
    }

    fun writePcm16(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        lastPlaybackWriteMs = System.currentTimeMillis()
        onRmsLevel(computeRms(bytes))
        val t = ensurePlaybackTrack()
        t.write(bytes, 0, bytes.size, AudioTrack.WRITE_BLOCKING)
        lastPlaybackWriteMs = System.currentTimeMillis()
    }

    /** <20 ms hard barge-in flush. */
    fun flushPlayback() {
        lastPlaybackWriteMs = 0L
        synchronized(trackLock) {
            val t = track ?: return
            try {
                t.pause()
                t.flush()
                t.play()
            } catch (_: Exception) {}
        }
    }

    fun release() {
        stopRecording()
        synchronized(trackLock) {
            try {
                track?.stop()
                track?.release()
            } catch (_: Exception) {}
            track = null
        }
    }

    private fun computeRms(pcm16: ByteArray): Float {
        if (pcm16.size < 2) return 0f
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < pcm16.size) {
            val lo = pcm16[i].toInt() and 0xFF
            val hi = pcm16[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sum += norm * norm
            count++
            i += 2
        }
        return if (count > 0) sqrt(sum / count).toFloat().coerceIn(0f, 1f) else 0f
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_BYTES_100MS = 3_200 // 16000 * 2 * 0.1s
        const val ECHO_COOLDOWN_MS = 300L
        const val BARGE_IN_RMS_OVERRIDE = 0.14f
    }
}
