package com.aagna.os.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.aagna.os.accessibility.AagnaAccessibilityService
import com.aagna.os.config.AagnaConfig

/**
 * Apple HIG 1-screen setup (opaque elevated dark cards, zero Liquid Glass on content layer).
 * Controls: API Key input, optional expressive model field, Accessibility, Overlay, Mic,
 * Battery optimization bypass, and Launch Mascot.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var config: AagnaConfig
    private lateinit var statusA11y: TextView
    private lateinit var statusOverlay: TextView
    private lateinit var statusMic: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AagnaConfig(this)

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(36))
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "Aagna Voice OS"
            setTextColor(Color.WHITE)
            textSize = 34f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = -0.02f
        }
        val subtitle = TextView(this).apply {
            text = "Standalone on-device voice agent powered by Sarvam AI"
            setTextColor(Color.parseColor("#99EBEBF5"))
            textSize = 15f
            setPadding(0, dp(4), 0, dp(22))
        }
        root.addView(title)
        root.addView(subtitle)

        // Card 1: Credentials (stored locally in EncryptedSharedPreferences)
        val keyCard = surfaceCard()
        keyCard.addView(sectionLabel("Sarvam API Key"))
        val keyInput = EditText(this).apply {
            hint = "Paste SARVAM_API_KEY"
            setHintTextColor(Color.parseColor("#99EBEBF5"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(config.sarvamApiKey)
            background = fieldDrawable()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minHeight = dp(44)
        }
        keyCard.addView(keyInput)

        keyCard.addView(sectionLabel("Optional: Sarvam's latest TTS model (async sign-offs only)").apply {
            setPadding(0, dp(14), 0, dp(6))
        })
        val exprInput = EditText(this).apply {
            hint = "Leave empty to use bulbul:v4-flash"
            setHintTextColor(Color.parseColor("#99EBEBF5"))
            setTextColor(Color.WHITE)
            setText(config.customExpressiveTtsModel)
            background = fieldDrawable()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minHeight = dp(44)
        }
        keyCard.addView(exprInput)

        val saveBtn = secondaryButton("Save Credentials") {
            config.sarvamApiKey = keyInput.text.toString()
            config.customExpressiveTtsModel = exprInput.text.toString()
            Toast.makeText(this, "Saved securely on device", Toast.LENGTH_SHORT).show()
        }
        keyCard.addView(saveBtn)
        root.addView(keyCard)

        // Card 1.5: Default Voice Language
        val langCard = surfaceCard()
        langCard.addView(sectionLabel("Default Voice Language"))
        val langRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val langButtons = mutableMapOf<String, Button>()
        listOf("te-IN" to "Telugu", "hi-IN" to "Hindi", "ta-IN" to "Tamil", "en-IN" to "English").forEach { (code, name) ->
            val btn = Button(this).apply {
                text = name
                textSize = 12f
                minHeight = dp(44)
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) }
                setOnClickListener {
                    config.defaultLang = code
                    config.defaultSpeaker = config.resolveSpeaker(code)
                    langButtons.forEach { (k, b) ->
                        val active = k == code
                        b.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#3F9EFF"))
                        b.background = GradientDrawable().apply {
                            cornerRadius = dp(12).toFloat()
                            setColor(Color.parseColor(if (active) "#0974DF" else "#2C2C2E"))
                        }
                    }
                    Toast.makeText(this@MainActivity, "$name (${config.resolveSpeaker(code)})", Toast.LENGTH_SHORT).show()
                }
            }
            val active = config.defaultLang == code
            btn.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#3F9EFF"))
            btn.background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor(if (active) "#0974DF" else "#2C2C2E"))
            }
            langButtons[code] = btn
            langRow.addView(btn)
        }
        langCard.addView(langRow)
        root.addView(langCard)

        // Card 2: Required Permissions
        val permCard = surfaceCard()
        permCard.addView(sectionLabel("Device Permissions"))
        statusA11y = statusLine()
        statusOverlay = statusLine()
        statusMic = statusLine()

        permCard.addView(statusA11y)
        permCard.addView(secondaryButton("Enable Accessibility Service") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        permCard.addView(statusOverlay)
        permCard.addView(secondaryButton("Allow Floating Mascot Overlay") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })
        permCard.addView(statusMic)
        permCard.addView(secondaryButton("Allow Microphone") {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 10)
        })
        permCard.addView(secondaryButton("Disable Battery Optimization (MIUI / OEM)") {
            requestIgnoreBatteryOptimizations()
        })
        root.addView(permCard)

        // Prominent single primary CTA (HIG color budget: 1 prominent button per screen)
        val launchBtn = Button(this).apply {
            text = "Launch Floating Mascot"
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#0974DF"))
            }
            minHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(18) }
            setOnClickListener { launchMascot() }
        }
        root.addView(launchBtn)

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    private fun refreshStatuses() {
        val a11yOk = AagnaAccessibilityService.isEnabled
        statusA11y.text = "Accessibility Control: ${if (a11yOk) "Active" else "Not enabled"}"
        statusA11y.setTextColor(Color.parseColor(if (a11yOk) "#30D158" else "#FF9F0A"))

        val ovOk = Settings.canDrawOverlays(this)
        statusOverlay.text = "Overlay Permission: ${if (ovOk) "Granted" else "Required"}"
        statusOverlay.setTextColor(Color.parseColor(if (ovOk) "#30D158" else "#FF9F0A"))

        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        statusMic.text = "Microphone: ${if (micOk) "Granted" else "Required"}"
        statusMic.setTextColor(Color.parseColor(if (micOk) "#30D158" else "#FF9F0A"))
    }

    private fun launchMascot() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant Overlay permission first", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, OverlayMascotService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        moveTaskToBack(true)
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(i)
            } else {
                Toast.makeText(this, "Already exempt from battery optimization", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun surfaceCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.parseColor("#1C1C1E"))
        }
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) }
    }

    private fun fieldDrawable() = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(Color.parseColor("#2C2C2E"))
    }

    private fun sectionLabel(txt: String) = TextView(this).apply {
        text = txt
        setTextColor(Color.WHITE)
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 0, 0, dp(6))
    }

    private fun statusLine() = TextView(this).apply {
        textSize = 13f
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun secondaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setTextColor(Color.parseColor("#3F9EFF"))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor("#2C2C2E"))
        }
        minHeight = dp(44)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }
}
