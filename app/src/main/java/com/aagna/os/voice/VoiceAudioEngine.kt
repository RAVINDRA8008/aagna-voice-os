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
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * v6.0 Warmth & Click-Free PCM16 DSP Processor:
 * - Applies -1.4 dB gain trim (0.85x) so speaker never clips harshly
 * - Soft-saturation tanh knee above +/-0.70 to round off any metallic sibilant peaks
 * - 15 ms raised-cosine (Hann) fade-in at utterance start to eliminate pop/click attacks
 * - Odd-byte alignment carry-over so split PCM chunks never corrupt sample framing
 */
class WarmthDspProcessor(private val sampleRate: Int = VoiceAudioEngine.PLAYBACK_SAMPLE_RATE) {
    private val fadeSamples = (sampleRate * 0.015).toInt().coerceAtLeast(1) // 360 samples at 24 kHz
    private var samplesProcessedInUtterance = 0
    private var hasCarryByte = false
    private var carryByte: Byte = 0

    fun resetUtterance() {
        samplesProcessedInUtterance = 0
        hasCarryByte = false
        carryByte = 0
    }

    fun processChunk(raw: ByteArray): ByteArray {
        if (raw.isEmpty()) return raw
        val combined = if (hasCarryByte) {
            ByteArray(raw.size + 1).also {
                it[0] = carryByte
                System.arraycopy(raw, 0, it, 1, raw.size)
                hasCarryByte = false
            }
        } else {
            raw
        }

        val usableLen = if (combined.size % 2 == 1) {
            carryByte = combined[combined.size - 1]
            hasCarryByte = true
            combined.size - 1
        } else {
            combined.size
        }
        if (usableLen <= 0) return ByteArray(0)

        val out = ByteArray(usableLen)
        var i = 0
        while (i < usableLen) {
            val lo = combined[i].toInt() and 0xFF
            val hi = combined[i + 1].toInt()
            val sampleInt = (hi shl 8) or lo
            var x = (sampleInt / 32768.0) * GAIN_TRIM

            // Gentle soft-limiter knee above +/- 0.70 (eliminates harsh peaks without pumping)
            if (x > SOFT_KNEE) {
                x = SOFT_KNEE + (1.0 - SOFT_KNEE) * tanh((x - SOFT_KNEE) / (1.0 - SOFT_KNEE))
            } else if (x < -SOFT_KNEE) {
                x = -SOFT_KNEE + (1.0 - SOFT_KNEE) * tanh((x + SOFT_KNEE) / (1.0 - SOFT_KNEE))
            }

            // 15 ms raised-cosine (Hann) fade-in at start of utterance
            if (samplesProcessedInUtterance < fadeSamples) {
                val frac = samplesProcessedInUtterance.toDouble() / fadeSamples.toDouble()
                val env = 0.5 * (1.0 - cos(PI * frac))
                x *= env
            }
            samplesProcessedInUtterance++

            val clamped = (x * 32767.0).roundToInt().coerceIn(-32768, 32767)
            out[i] = (clamped and 0xFF).toByte()
            out[i + 1] = ((clamped shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    /** Generates 40 ms of zero-padded silence tail so speaker amp settles cleanly. */
    fun silenceTailBytes(): ByteArray = ByteArray((sampleRate * 0.040).toInt() * 2)

    companion object {
        const val GAIN_TRIM = 0.85
        const val SOFT_KNEE = 0.70
    }
}

/**
 * v6.0 Dual-Rate Sweet Voice Audio Engine:
 * - Recording: 16 kHz PCM16 mono (`AudioRecord` + hardware `AcousticEchoCanceler`) for Saaras v4 STT.
 * - Playback: 24 kHz Wideband PCM16 mono (`AudioTrack` with `USAGE_MEDIA` + `MODE_NORMAL` +
 *   `WarmthDspProcessor`) so Aagna's voice sounds genuinely warm, sweet, and hi-fi on phone speakers
 *   instead of narrowband voice-call telephony DSP.
 * - Clean audio mode switching (serialized under `modeLock`) with API 31+ `clearCommunicationDevice()`.
 */
class VoiceAudioEngine(
    private val onPcmChunk: (ByteArray) -> Unit,
    private val onRmsLevel: (Float) -> Unit = {},
    context: Context? = null
) {
    private val audioManager: AudioManager? =
        context?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var previousAudioMode: Int? = null
    private val modeLock = Any()

    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var recordJob: Job? = null
    private var track: AudioTrack? = null
    private val trackLock = Any()
    private val warmthDsp = WarmthDspProcessor(PLAYBACK_SAMPLE_RATE)

    @Volatile private var lastPlaybackWriteMs: Long = 0L

    /** True while TTS audio was written within the last 300 ms (echo tail guard). */
    val isSpeakingOrCooldown: Boolean
        get() = (System.currentTimeMillis() - lastPlaybackWriteMs) < ECHO_COOLDOWN_MS

    @SuppressLint("MissingPermission")
    fun startRecording(scope: CoroutineScope) {
        stopRecording()
        enterCommunicationMode()

        val minBuf = AudioRecord.getMinBufferSize(
            RECORD_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES_100MS * 2)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            RECORD_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            restoreNormalMediaMode()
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
        try { aec?.release() } catch (_: Exception) {}
        aec = null
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        restoreNormalMediaMode()
    }

    /** Call before starting a new TTS utterance to ensure warm media routing & clean fade-in. */
    fun prepareForSweetPlayback() {
        restoreNormalMediaMode()
        warmthDsp.resetUtterance()
    }

    /** Writes 40 ms clean silence tail at utterance end so amp settles without click. */
    fun finishPlaybackUtterance() {
        val tail = warmthDsp.silenceTailBytes()
        synchronized(trackLock) {
            val t = track ?: return
            if (t.state == AudioTrack.STATE_INITIALIZED) {
                try { t.write(tail, 0, tail.size, AudioTrack.WRITE_BLOCKING) } catch (_: Exception) {}
            }
        }
    }

    private fun enterCommunicationMode() = synchronized(modeLock) {
        val am = audioManager ?: return
        try {
            if (previousAudioMode == null) previousAudioMode = am.mode
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
        } catch (_: Exception) {}
    }

    /** Restores MODE_NORMAL + clears SCO/communication device so TTS uses warm hi-fi media speaker. */
    private fun restoreNormalMediaMode() = synchronized(modeLock) {
        val am = audioManager ?: return
        try {
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            previousAudioMode = null
        } catch (_: Exception) {}
    }

    fun ensurePlaybackTrack(): AudioTrack {
        synchronized(trackLock) {
            val existing = track
            if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) return existing
            val minBuf = AudioTrack.getMinBufferSize(
                PLAYBACK_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(PLAYBACK_BUFFER_MIN_BYTES)

            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(PLAYBACK_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            val created = builder.build()
            created.play()
            track = created
            return created
        }
    }

    fun writePcm16(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val warmBytes = warmthDsp.processChunk(bytes)
        if (warmBytes.isEmpty()) return
        lastPlaybackWriteMs = System.currentTimeMillis()
        onRmsLevel(computeRms(warmBytes))
        val t = ensurePlaybackTrack()
        t.write(warmBytes, 0, warmBytes.size, AudioTrack.WRITE_BLOCKING)
        lastPlaybackWriteMs = System.currentTimeMillis()
    }

    /** <20 ms hard barge-in flush. */
    fun flushPlayback() {
        lastPlaybackWriteMs = 0L
        warmthDsp.resetUtterance()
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
        const val RECORD_SAMPLE_RATE = 16_000
        const val PLAYBACK_SAMPLE_RATE = 24_000
        const val CHUNK_BYTES_100MS = 3_200 // 16000 * 2 * 0.1s
        const val PLAYBACK_BUFFER_MIN_BYTES = 7_680 // ~160 ms at 24 kHz PCM16 mono
        const val ECHO_COOLDOWN_MS = 300L
        const val BARGE_IN_RMS_OVERRIDE = 0.14f
    }
}
