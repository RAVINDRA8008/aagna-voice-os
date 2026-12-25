package com.aagna.os.os

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.aagna.os.ui.LiquidGlassDrawable
import com.aagna.os.ui.LiquidGlassTokens

/**
 * Pillar 2c (Aagna v4.0 Beast Mode) — Smart Call-State Auto-Record Pill:
 * - Listens to active phone call state via API 31+ TelephonyCallback.CallStateListener
 *   (with legacy PhoneStateListener fallback on API 26-30).
 * - When a call goes active (CALL_STATE_OFFHOOK), shows a compact floating 1-tap
 *   "Record Call (Speaker)" Liquid Glass pill.
 * - Tapping it turns on Speakerphone via AudioManager (API 31+ setCommunicationDevice /
 *   pre-31 isSpeakerphoneOn) and starts local WAV recording + Sarvam AI summary on stop,
 *   satisfying Android 15's visible-interaction rule for microphone recording.
 * - Automatically dismisses when the call returns to CALL_STATE_IDLE.
 */
class CallStateAutoPill(
    private val context: Context,
    private val onStartSpeakerCallRecording: () -> Unit,
    private val onStopCallRecording: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    private var pillView: LinearLayout? = null
    private var pillButton: Button? = null
    @Volatile private var isRecordingCall = false

    fun startMonitoring() {
        if (tm == null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                registerApi31Callback(tm)
            } else {
                registerLegacyListener(tm)
            }
        } catch (_: Exception) {}
    }

    fun stopMonitoring() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && telephonyCallback != null) {
                tm?.unregisterTelephonyCallback(telephonyCallback as TelephonyCallback)
                telephonyCallback = null
            } else if (legacyListener != null) {
                @Suppress("DEPRECATION")
                tm?.listen(legacyListener, PhoneStateListener.LISTEN_NONE)
                legacyListener = null
            }
        } catch (_: Exception) {}
        mainHandler.post { hidePill() }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerApi31Callback(manager: TelephonyManager) {
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                handleCallState(state)
            }
        }
        telephonyCallback = cb
        manager.registerTelephonyCallback(context.mainExecutor, cb)
    }

    @Suppress("DEPRECATION")
    private fun registerLegacyListener(manager: TelephonyManager) {
        val listener = object : PhoneStateListener() {
            @Deprecated("Deprecated in Java")
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                handleCallState(state)
            }
        }
        legacyListener = listener
        manager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
    }

    private fun handleCallState(state: Int) {
        mainHandler.post {
            when (state) {
                TelephonyManager.CALL_STATE_OFFHOOK -> showPill()
                TelephonyManager.CALL_STATE_IDLE -> {
                    if (isRecordingCall) {
                        isRecordingCall = false
                        onStopCallRecording()
                    }
                    hidePill()
                }
            }
        }
    }

    private fun enableSpeakerphone() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    audioManager.setCommunicationDevice(speaker)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = true
            }
        } catch (_: Exception) {}
    }

    private fun showPill() {
        if (pillView != null) return
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(96)
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = LiquidGlassDrawable(
                cornerRadiusPx = dp(22).toFloat(),
                fillColor = LiquidGlassTokens.GLASS_FILL_PILL,
                tintRimColor = LiquidGlassTokens.STATUS_WARN,
                strokeWidthPx = dp(1).toFloat().coerceAtLeast(1.5f),
                enableNoiseGrain = false
            )
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }

        val recBtn = Button(context).apply {
            text = "Record Call (Speaker)"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.STATUS_WARN)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(4), 0, dp(8), 0)
            setOnClickListener {
                if (!isRecordingCall) {
                    isRecordingCall = true
                    enableSpeakerphone()
                    text = "Stop & Summarize"
                    setTextColor(LiquidGlassTokens.STATUS_DANGER)
                    onStartSpeakerCallRecording()
                } else {
                    isRecordingCall = false
                    text = "Record Call (Speaker)"
                    setTextColor(LiquidGlassTokens.STATUS_WARN)
                    onStopCallRecording()
                }
            }
        }
        val dismissBtn = Button(context).apply {
            text = "×"
            textSize = 16f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x22FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            setPadding(0, 0, 0, 0)
            setOnClickListener { hidePill() }
        }
        container.addView(recBtn)
        container.addView(dismissBtn)
        pillButton = recBtn
        pillView = container
        try { wm.addView(container, lp) } catch (_: Exception) { pillView = null }
    }

    private fun hidePill() {
        pillView?.let { v ->
            try { wm.removeView(v) } catch (_: Exception) {}
        }
        pillView = null
        pillButton = null
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()
}
