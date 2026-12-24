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
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.aagna.os.accessibility.AagnaAccessibilityService
import com.aagna.os.config.AagnaConfig
import com.aagna.os.voice.BulbulTtsClient
import com.aagna.os.voice.DuplexState
import com.aagna.os.voice.VoiceAudioEngine
import com.aagna.os.voice.WsOpenStagger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Apple HIG dark-mode flagship setup & launch screen:
 * - Animated Mascot hero header + live Sarvam connection status pill
 * - Zero manual key pasting when built with local.properties
 * - One-tap Live Voice Test (plays real Sarvam speech instantly)
 * - Inset grouped permission rows with crisp dot indicators & hairline dividers
 * - Segmented language selector + collapsible advanced credentials card
 */
class MainActivity : AppCompatActivity() {

    private lateinit var config: AagnaConfig
    private lateinit var heroMascot: MascotCanvasView
    private lateinit var connBadge: TextView
    private lateinit var rowA11yDot: View
    private lateinit var rowA11yState: TextView
    private lateinit var rowOvDot: View
    private lateinit var rowOvState: TextView
    private lateinit var rowMicDot: View
    private lateinit var rowMicState: TextView
    private lateinit var launchBtn: Button
    private lateinit var testVoiceBtn: Button
    private lateinit var credsBody: LinearLayout

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
    private val wsStagger = WsOpenStagger(300L)
    private var previewAudio: VoiceAudioEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AagnaConfig(this)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isVerticalScrollBarEnabled = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(44), dp(20), dp(40))
        }
        scroll.addView(root)

        // Hero Mascot + Title
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8), 0, dp(22))
        }
        heroMascot = MascotCanvasView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(92))
        }
        hero.addView(heroMascot)

        val title = TextView(this).apply {
            text = "Aagna"
            setTextColor(Color.WHITE)
            textSize = 34f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = -0.025f
            setPadding(0, dp(8), 0, dp(2))
        }
        hero.addView(title)

        val subtitle = TextView(this).apply {
            text = "Voice-controlled Android powered by Sarvam AI"
            setTextColor(Color.parseColor("#99EBEBF5"))
            textSize = 15f
            gravity = Gravity.CENTER
        }
        hero.addView(subtitle)

        connBadge = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        hero.addView(connBadge)
        root.addView(hero)

        // Primary CTA + Live Voice Test side-by-side
        launchBtn = Button(this).apply {
            text = "Launch Floating Mascot"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = pillDrawable("#0A84FF", 16)
            stateListAnimator = null
            minHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { bottomMargin = dp(10) }
            setOnClickListener { launchMascot() }
        }
        root.addView(launchBtn)

        testVoiceBtn = Button(this).apply {
            text = "Test Aagna Voice"
            isAllCaps = false
            setTextColor(Color.parseColor("#0A84FF"))
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = borderedCardDrawable("#1C1C1E", "#38383A", 14)
            stateListAnimator = null
            minHeight = dp(46)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { bottomMargin = dp(22) }
            setOnClickListener { playVoiceGreeting() }
        }
        root.addView(testVoiceBtn)

        // Section: Language Segmented Control
        root.addView(groupHeader("LANGUAGE"))
        val langCard = insetGroupCard()
        val segContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pillDrawable("#2C2C2E", 11)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val langBtns = mutableMapOf<String, Button>()
        listOf("te-IN" to "Telugu", "hi-IN" to "Hindi", "ta-IN" to "Tamil", "en-IN" to "English").forEach { (code, name) ->
            val btn = Button(this).apply {
                text = name
                isAllCaps = false
                textSize = 13f
                stateListAnimator = null
                setPadding(dp(2), 0, dp(2), 0)
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
                setOnClickListener {
                    config.defaultLang = code
                    config.defaultSpeaker = config.resolveSpeaker(code)
                    updateSegmentStyles(langBtns, code)
                }
            }
            langBtns[code] = btn
            segContainer.addView(btn)
        }
        updateSegmentStyles(langBtns, config.defaultLang)
        langCard.addView(segContainer)
        val speakerHint = TextView(this).apply {
            text = "Live duplex: bulbul:v4-flash · Code-mix STT: saaras:v4 · Safety: sarvam-prism"
            setTextColor(Color.parseColor("#80EBEBF5"))
            textSize = 12f
            setPadding(dp(2), dp(10), dp(2), dp(2))
        }
        langCard.addView(speakerHint)
        root.addView(langCard)

        // Section: Permissions (Apple Inset Grouped Rows)
        root.addView(groupHeader("DEVICE ACCESS"))
        val permCard = insetGroupCard(padV = 4)

        val a11yRow = statusRow("Accessibility Control", "Read screen & perform taps") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        rowA11yDot = a11yRow.first
        rowA11yState = a11yRow.second
        permCard.addView(a11yRow.third)
        permCard.addView(hairline())

        val ovRow = statusRow("Floating Overlay", "Show mascot over other apps") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        rowOvDot = ovRow.first
        rowOvState = ovRow.second
        permCard.addView(ovRow.third)
        permCard.addView(hairline())

        val micRow = statusRow("Microphone", "16 kHz voice commands & barge-in") {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 10)
        }
        rowMicDot = micRow.first
        rowMicState = micRow.second
        permCard.addView(micRow.third)
        permCard.addView(hairline())

        val batRow = statusRow("Battery Saver Exempt", "Keep Aagna alive on MIUI / OEM") {
            requestIgnoreBatteryOptimizations()
        }
        batRow.first.background = dotDrawable("#0A84FF")
        batRow.second.text = "Set"
        batRow.second.setTextColor(Color.parseColor("#0A84FF"))
        permCard.addView(batRow.third)
        root.addView(permCard)

        // Section: Collapsible Advanced Credentials (auto-collapsed when key already loaded!)
        root.addView(groupHeader("ADVANCED"))
        val credsCard = insetGroupCard()
        val credsToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(4))
            setOnClickListener {
                credsBody.visibility = if (credsBody.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        val credsLabel = TextView(this).apply {
            text = "API Key & Custom Voice Model"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val credsChevron = TextView(this).apply {
            text = if (config.sarvamApiKey.isNotBlank()) "Configured  ›" else "Required  ›"
            setTextColor(Color.parseColor(if (config.sarvamApiKey.isNotBlank()) "#30D158" else "#FF9F0A"))
            textSize = 13f
        }
        credsToggle.addView(credsLabel)
        credsToggle.addView(credsChevron)
        credsCard.addView(credsToggle)

        credsBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (config.sarvamApiKey.isBlank()) View.VISIBLE else View.GONE
            setPadding(0, dp(12), 0, 0)
        }
        val keyInput = EditText(this).apply {
            hint = "SARVAM_API_KEY"
            setHintTextColor(Color.parseColor("#80EBEBF5"))
            setTextColor(Color.WHITE)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(config.sarvamApiKey)
            background = pillDrawable("#2C2C2E", 11)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(44)
        }
        credsBody.addView(keyInput)

        val exprInput = EditText(this).apply {
            hint = "Optional: Sarvam's latest TTS model"
            setHintTextColor(Color.parseColor("#80EBEBF5"))
            setTextColor(Color.WHITE)
            textSize = 14f
            setText(config.customExpressiveTtsModel)
            background = pillDrawable("#2C2C2E", 11)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(44)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        credsBody.addView(exprInput)

        val saveBtn = Button(this).apply {
            text = "Save Locally"
            isAllCaps = false
            setTextColor(Color.parseColor("#0A84FF"))
            textSize = 14f
            stateListAnimator = null
            background = pillDrawable("#2C2C2E", 11)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                config.sarvamApiKey = keyInput.text.toString()
                config.customExpressiveTtsModel = exprInput.text.toString()
                credsBody.visibility = View.GONE
                refreshStatuses()
                Toast.makeText(this@MainActivity, "Saved securely on device", Toast.LENGTH_SHORT).show()
            }
        }
        credsBody.addView(saveBtn)
        credsCard.addView(credsBody)
        root.addView(credsCard)

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewAudio?.release()
    }

    private fun refreshStatuses() {
        val hasKey = config.sarvamApiKey.isNotBlank()
        if (hasKey) {
            connBadge.text = "●  Sarvam AI Connected"
            connBadge.setTextColor(Color.parseColor("#30D158"))
            connBadge.background = pillDrawable("#1E30D158", 99)
        } else {
            connBadge.text = "●  Add API Key Below"
            connBadge.setTextColor(Color.parseColor("#FF9F0A"))
            connBadge.background = pillDrawable("#1EFF9F0A", 99)
        }

        val a11yOk = AagnaAccessibilityService.isEnabled
        setRowStatus(rowA11yDot, rowA11yState, a11yOk)

        val ovOk = Settings.canDrawOverlays(this)
        setRowStatus(rowOvDot, rowOvState, ovOk)

        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        setRowStatus(rowMicDot, rowMicState, micOk)
    }

    private fun setRowStatus(dot: View, label: TextView, ok: Boolean) {
        dot.background = dotDrawable(if (ok) "#30D158" else "#FF9F0A")
        label.text = if (ok) "Active" else "Enable"
        label.setTextColor(Color.parseColor(if (ok) "#30D158" else "#0A84FF"))
    }

    private fun playVoiceGreeting() {
        val key = config.sarvamApiKey
        if (key.isBlank()) {
            credsBody.visibility = View.VISIBLE
            Toast.makeText(this, "Enter your Sarvam API key first", Toast.LENGTH_SHORT).show()
            return
        }
        val lang = config.defaultLang
        val greeting = when (lang) {
            "te-IN" -> "నమస్కారం! నేను ఆజ్ఞ. మీ ఫోన్‌లో ఏ సహాయం కావాలి?"
            "hi-IN" -> "नमस्ते! मैं आज्ञा हूँ। आज आपके फ़ोन पर क्या करूँ?"
            "ta-IN" -> "வணக்கம்! நான் ஆக்ஞா. உங்கள் போனில் என்ன உதவி வேண்டும்?"
            else -> "Hey! I am Aagna, ready to control your phone by voice."
        }
        heroMascot.state = DuplexState.SPEAKING
        testVoiceBtn.text = "Speaking..."
        testVoiceBtn.isEnabled = false

        val audio = previewAudio ?: VoiceAudioEngine({}).also { previewAudio = it }
        val tts = BulbulTtsClient(httpClient, wsStagger)
        lifecycleScope.launch(Dispatchers.IO) {
            val ttfa = tts.synthesizeStream(
                apiKey = key,
                text = greeting,
                langCode = lang,
                speaker = config.resolveSpeaker(lang),
                turnId = 1L,
                isCurrentTurn = { true },
                onAudioChunk = { audio.writePcm16(it) }
            )
            runOnUiThread {
                heroMascot.state = DuplexState.IDLE
                testVoiceBtn.text = "Test Aagna Voice (${ttfa.toInt()} ms)"
                testVoiceBtn.isEnabled = true
            }
        }
    }

    private fun launchMascot() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Enable Floating Overlay first", Toast.LENGTH_SHORT).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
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
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        } else {
            Toast.makeText(this, "Already exempt from battery optimization", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSegmentStyles(btns: Map<String, Button>, activeCode: String) {
        btns.forEach { (code, b) ->
            val active = code == activeCode
            b.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#99EBEBF5"))
            b.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
            b.background = if (active) pillDrawable("#48484A", 9) else null
        }
    }

    private fun statusRow(titleText: String, descText: String, onClick: () -> Unit): Triple<View, TextView, LinearLayout> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(12), dp(2), dp(12))
            minimumHeight = dp(56)
            setOnClickListener { onClick() }
        }
        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(12) }
            background = dotDrawable("#FF9F0A")
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = titleText
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        textCol.addView(TextView(this).apply {
            text = descText
            setTextColor(Color.parseColor("#80EBEBF5"))
            textSize = 12f
        })
        val badge = TextView(this).apply {
            text = "Enable"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        row.addView(dot)
        row.addView(textCol)
        row.addView(badge)
        return Triple(dot, badge, row)
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun groupHeader(label: String) = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor("#80EBEBF5"))
        textSize = 12f
        letterSpacing = 0.05f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(6), dp(2), dp(6), dp(7))
    }

    private fun insetGroupCard(padV: Int = 14) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = borderedCardDrawable("#1C1C1E", "#2C2C2E", 18)
        setPadding(dp(14), dp(padV), dp(14), dp(padV))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(20) }
    }

    private fun hairline() = View(this).apply {
        setBackgroundColor(Color.parseColor("#2C2C2E"))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 1
        ).apply { marginStart = dp(21) }
    }

    private fun pillDrawable(colorHex: String, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(Color.parseColor(colorHex))
    }

    private fun borderedCardDrawable(fillHex: String, strokeHex: String, radiusDp: Int) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(1, Color.parseColor(strokeHex))
        }

    private fun dotDrawable(colorHex: String) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor(colorHex))
    }
}
