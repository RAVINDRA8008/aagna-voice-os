package com.aagna.os.os

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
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
import java.net.URLEncoder

/**
 * v6.0 Beast Mode — Smart Call-State Auto-Record Pill + Post-Call Magic Action Sheet:
 * - During active call (CALL_STATE_OFFHOOK), shows 1-tap "Record Call (Speaker)" Liquid Glass pill.
 * - After call finishes summarizing, morphs the visible overlay into a Post-Call Magic Sheet
 *   ("WA Recap" | "Calendar" | "Done") — 100% compliant with Android 15 BAL restrictions!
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

    /**
     * v6.0 Post-Call Magic Action Sheet: shows 1-tap WA Recap & Calendar Event buttons
     * inside the visible floating overlay (zero background-activity-launch violation on Android 15).
     */
    fun showPostCallMagicActions(summaryText: String) {
        mainHandler.post {
            hidePill()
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
                    tintRimColor = LiquidGlassTokens.WARM_PEACH,
                    strokeWidthPx = dp(1).toFloat().coerceAtLeast(1.5f),
                    enableNoiseGrain = false
                )
                setPadding(dp(10), dp(6), dp(8), dp(6))
            }

            val waBtn = magicBtn("WA Recap", LiquidGlassTokens.STATUS_OK) {
                val encoded = URLEncoder.encode(summaryText.take(360), "UTF-8")
                val waIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/?text=$encoded")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try { context.startActivity(waIntent) } catch (_: Exception) {}
                hidePill()
            }
            val calBtn = magicBtn("Add Event", LiquidGlassTokens.WARM_PEACH) {
                val calIntent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, "Call Follow-Up")
                    putExtra(CalendarContract.Events.DESCRIPTION, summaryText.take(400))
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try { context.startActivity(calIntent) } catch (_: Exception) {}
                hidePill()
            }
            val closeBtn = magicBtn("Done", LiquidGlassTokens.TEXT_SECONDARY) { hidePill() }

            container.addView(waBtn)
            container.addView(calBtn)
            container.addView(closeBtn)
            pillView = container
            try { wm.addView(container, lp) } catch (_: Exception) { pillView = null }
            mainHandler.postDelayed({ hidePill() }, 18_000L)
        }
    }

    private fun magicBtn(label: String, color: Int, onClick: () -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        stateListAnimator = null
        setTextColor(color)
        setBackgroundColor(Color.TRANSPARENT)
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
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
                    } else {
                        hidePill()
                    }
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
