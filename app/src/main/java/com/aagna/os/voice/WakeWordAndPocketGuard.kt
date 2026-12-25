package com.aagna.os.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * v7.0 Smart Pocket Mode & Environment Guard:
 * Physically prevents Aagna's wake-word listener from running or false-triggering when:
 * - Phone is inside a pocket / bag / face-down (Proximity sensor NEAR + optional dark Light sensor)
 * - Screen is off (unless user explicitly allows screen-off listening)
 * - An active phone call is in progress (CALL_STATE_RINGING / CALL_STATE_OFFHOOK)
 */
class PocketModeGuard(
    private val context: Context,
    private val allowWhenScreenOff: () -> Boolean = { false },
    private val onBlockedStateChanged: (blocked: Boolean, reason: String) -> Unit = { _, _ -> }
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    private val proximitySensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val lightSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

    @Volatile private var isProximityNear = false
    @Volatile private var latestLux = 100f
    @Volatile private var lastBlocked = false
    @Volatile private var registered = false

    val isInPocket: Boolean
        get() = isProximityNear

    val isScreenOff: Boolean
        get() = powerManager?.isInteractive == false

    val isInPhoneCall: Boolean
        get() {
            val tm = telephonyManager ?: return false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
            return try {
                @Suppress("DEPRECATION")
                tm.callState != TelephonyManager.CALL_STATE_IDLE
            } catch (_: Exception) {
                false
            }
        }

    fun evaluateBlockReason(): String? {
        if (isProximityNear) return "Pocket Mode active (proximity covered)"
        if (isInPhoneCall) return "Active phone call"
        if (isScreenOff && !allowWhenScreenOff()) return "Screen is off"
        if (isProximityNear && latestLux < 5f) return "Pocket Mode active (dark + covered)"
        return null
    }

    val isBlocked: Boolean
        get() = evaluateBlockReason() != null

    fun start() {
        if (registered || sensorManager == null) return
        proximitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        lightSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        registered = true
        notifyIfChanged()
    }

    fun stop() {
        if (!registered) return
        try { sensorManager?.unregisterListener(this) } catch (_: Exception) {}
        registered = false
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                val dist = event.values.firstOrNull() ?: return
                val threshold = (event.sensor.maximumRange).coerceAtMost(5f)
                isProximityNear = dist < threshold
                notifyIfChanged()
            }
            Sensor.TYPE_LIGHT -> {
                latestLux = event.values.firstOrNull() ?: 100f
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun notifyIfChanged() {
        val reason = evaluateBlockReason()
        val blocked = reason != null
        if (blocked != lastBlocked) {
            lastBlocked = blocked
            onBlockedStateChanged(blocked, reason ?: "Ready")
        }
    }
}

/**
 * Pure-Kotlin phonetic fuzzy wake-word matcher for "Hey Aagna" / "Aagna"
 * tuned for Indian English, Telugu, Hindi, and Tamil ASR outputs.
 */
object WakeWordMatcher {
    data class WakeHit(val matchedPhrase: String, val trailingCommand: String)

    private val WAKE_PATTERNS = listOf(
        Regex("""(?i)\b(?:hey|hi|ok|okay|hello|yo|ey|oye)\s+(?:aagna|agna|aagnya|agnya|agnaa|aagnaa|aag|aag na|agnaa|aagya)\b"""),
        Regex("""(?i)^\s*(?:aagna|agna|aagnya|agnya|agnaa|aagnaa)\b"""),
        Regex("""^\s*(?:ఆజ్ఞ|आज्ञा)(?=\s|$|[,.:;!?])"""),
        Regex("""(?i)\b(?:hey|hi|ok|okay)\s+(?:ఆజ్ఞ|आज्ञा)(?=\s|$|[,.:;!?])""")
    )

    fun match(transcript: String): WakeHit? {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) return null
        for (re in WAKE_PATTERNS) {
            val m = re.find(trimmed)
            if (m != null) {
                val after = trimmed.substring(m.range.last + 1)
                    .trimStart(',', '.', '!', '?', ':', ';', '-', ' ')
                    .trim()
                return WakeHit(matchedPhrase = m.value.trim(), trailingCommand = after)
            }
        }
        return null
    }
}

/**
 * v7.0 Standalone On-Device "Hey Aagna" / "Aagna" Wake-Word Engine:
 * - Zero paid wake-word SDKs, zero idle cloud STT cost.
 * - Prefers Android 12+ on-device SpeechRecognizer when available, with standard fallback.
 * - Hard-wired to PocketModeGuard: immediately stops & sleeps whenever the phone enters a pocket,
 *   screen turns off, or a phone call starts — and resumes cleanly when taken out of pocket.
 * - Supports single-breath handoff: "Hey Aagna, turn on torch" runs immediately!
 */
class AagnaWakeWordEngine(
    private val context: Context,
    private val pocketGuard: PocketModeGuard,
    private val onWakeDetected: (trailingCommand: String) -> Unit,
    private val onStatusChanged: (String) -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var enabled = false
    @Volatile private var pausedForActiveTurn = false
    @Volatile private var listeningCycleActive = false

    private val restartRunnable = Runnable { startCycleIfAllowed() }

    fun setEnabled(enable: Boolean) {
        enabled = enable
        mainHandler.post {
            if (enable) {
                pocketGuard.start()
                startCycleIfAllowed()
            } else {
                stopCycle()
                pocketGuard.stop()
                onStatusChanged("Wake-word OFF")
            }
        }
    }

    /** Pause wake-word while Aagna's main Saaras STT or Bulbul TTS is active. */
    fun setPausedForConversation(paused: Boolean) {
        pausedForActiveTurn = paused
        mainHandler.post {
            if (paused) {
                stopCycle()
            } else if (enabled) {
                scheduleRestart(600L)
            }
        }
    }

    fun onPocketStateChanged(blocked: Boolean, reason: String) {
        mainHandler.post {
            if (blocked) {
                stopCycle()
                onStatusChanged("Paused: $reason")
            } else if (enabled && !pausedForActiveTurn) {
                onStatusChanged("Listening for 'Hey Aagna'")
                scheduleRestart(500L)
            }
        }
    }

    private fun startCycleIfAllowed() {
        mainHandler.removeCallbacks(restartRunnable)
        if (!enabled || pausedForActiveTurn) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onStatusChanged("Mic permission needed for wake-word")
            return
        }
        val blockReason = pocketGuard.evaluateBlockReason()
        if (blockReason != null) {
            onStatusChanged("Paused: $blockReason")
            scheduleRestart(3_000L)
            return
        }
        if (listeningCycleActive) return

        val sr = ensureRecognizer() ?: run {
            onStatusChanged("On-device recognizer unavailable")
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        try {
            listeningCycleActive = true
            onStatusChanged("Listening for 'Hey Aagna'")
            sr.startListening(intent)
        } catch (_: Exception) {
            listeningCycleActive = false
            scheduleRestart(2_000L)
        }
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }
        val created = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else if (SpeechRecognizer.isRecognitionAvailable(context)) {
                SpeechRecognizer.createSpeechRecognizer(context)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } ?: return null

        created.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                listeningCycleActive = false
            }
            override fun onError(error: Int) {
                listeningCycleActive = false
                if (enabled && !pausedForActiveTurn) {
                    val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1800L else 700L
                    scheduleRestart(delayMs)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                handleCandidates(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION), isFinal = false)
            }
            override fun onResults(results: Bundle?) {
                listeningCycleActive = false
                val triggered = handleCandidates(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION), isFinal = true)
                if (!triggered && enabled && !pausedForActiveTurn) {
                    scheduleRestart(350L)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = created
        return created
    }

    private fun handleCandidates(candidates: List<String>?, isFinal: Boolean): Boolean {
        if (!enabled || pausedForActiveTurn || pocketGuard.isBlocked) return false
        val list = candidates.orEmpty()
        for (text in list) {
            val hit = WakeWordMatcher.match(text)
            if (hit != null) {
                // On partial results, wait briefly if user is still speaking a trailing command,
                // or trigger immediately on exact "Hey Aagna" / final result.
                if (isFinal || hit.trailingCommand.isEmpty()) {
                    pausedForActiveTurn = true
                    stopCycle()
                    onWakeDetected(hit.trailingCommand)
                    return true
                }
            }
        }
        return false
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun stopCycle() {
        mainHandler.removeCallbacks(restartRunnable)
        listeningCycleActive = false
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    fun release() {
        enabled = false
        mainHandler.post {
            stopCycle()
            pocketGuard.stop()
        }
    }
}
