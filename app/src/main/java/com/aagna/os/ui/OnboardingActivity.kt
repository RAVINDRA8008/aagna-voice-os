package com.aagna.os.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.aagna.os.brain.AssistantPersona
import com.aagna.os.brain.KnowsMeGraphStore
import com.aagna.os.config.AagnaConfig
import com.aagna.os.config.VerifiedSpeakers
import com.aagna.os.config.VoiceWarmthPreset
import com.aagna.os.voice.BulbulTtsClient
import com.aagna.os.voice.DuplexState
import com.aagna.os.voice.VoiceAudioEngine
import com.aagna.os.voice.WsOpenStagger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * v6.0 30-Second Interactive "Get to Know Me" Onboarding (One-Shot):
 * 5 calm, zero-scroll steps:
 *   1. Name ("What should I call you?")
 *   2. Home Language (English, Telugu, Hindi, Tamil)
 *   3. Sweetest Voice Picker (1-tap live preview on 24 kHz wideband Sweet Voice!)
 *   4. Personality Vibe (Warm Friend | Chief of Staff | Calm Coach)
 *   5. Daily Rhythm (Wake & Wind-down)
 */
class OnboardingActivity : AppCompatActivity() {

    private lateinit var config: AagnaConfig
    private lateinit var graphStore: KnowsMeGraphStore
    private lateinit var mascot: MascotCanvasView
    private lateinit var progressFill: View
    private lateinit var stepTitle: TextView
    private lateinit var stepSubtitle: TextView
    private lateinit var stepContainer: LinearLayout
    private lateinit var backBtn: Button
    private lateinit var nextBtn: Button

    private var step = 0
    private var chosenName = ""
    private var chosenLang = "en-IN"
    private var chosenSpeaker = VerifiedSpeakers.speakerFor("en-IN")
    private var chosenPreset = VoiceWarmthPreset.SWEET_WARM
    private var chosenPersona = AssistantPersona.COMPANION.key
    private var chosenWake = "07:00"
    private var chosenSleep = "23:00"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
    private val wsStagger = WsOpenStagger(300L)
    private var previewAudio: VoiceAudioEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AagnaConfig(this)
        graphStore = KnowsMeGraphStore(this)
        chosenName = config.userDisplayName
        chosenLang = config.defaultLang
        chosenSpeaker = config.resolveSpeaker(chosenLang)
        chosenPreset = config.voiceWarmthPreset
        chosenPersona = config.personaMode
        chosenWake = config.wakeWindow
        chosenSleep = config.sleepWindow

        window.statusBarColor = LiquidGlassTokens.SURFACE_BG
        window.navigationBarColor = LiquidGlassTokens.SURFACE_BG

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(LiquidGlassTokens.SURFACE_BG)
            setPadding(dp(22), dp(42), dp(22), dp(28))
        }

        // Top chrome: Back | Progress Bar | Skip
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }
        backBtn = Button(this).apply {
            text = "Back"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { if (step > 0) { step--; renderStep() } }
        }
        val track = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(4), 1f).apply {
                marginStart = dp(8); marginEnd = dp(8)
            }
            background = GradientDrawable().apply {
                setColor(0xFF282436.toInt())
                cornerRadius = dp(4).toFloat()
            }
        }
        progressFill = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(4), 0.2f)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(LiquidGlassTokens.WARM_PEACH, LiquidGlassTokens.WARM_LAVENDER)
            ).apply { cornerRadius = dp(4).toFloat() }
        }
        track.addView(progressFill)
        val skipBtn = Button(this).apply {
            text = "Skip"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { completeOnboarding() }
        }
        topBar.addView(backBtn)
        topBar.addView(track)
        topBar.addView(skipBtn)
        root.addView(topBar)

        // Centered Living Mascot
        mascot = MascotCanvasView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(92)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        }
        root.addView(mascot)

        stepTitle = TextView(this).apply {
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 24f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }
        stepSubtitle = TextView(this).apply {
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(20))
        }
        root.addView(stepTitle)
        root.addView(stepSubtitle)

        stepContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(stepContainer)

        nextBtn = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.parseColor("#2B1810"))
            stateListAnimator = null
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(LiquidGlassTokens.WARM_PEACH, LiquidGlassTokens.WARM_LAVENDER)
            ).apply { cornerRadius = dp(99).toFloat() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            )
            setOnClickListener {
                performHaptic(HapticFeedbackConstants.CLOCK_TICK)
                if (step < 4) {
                    step++
                    renderStep()
                } else {
                    completeOnboarding()
                }
            }
        }
        root.addView(nextBtn)

        setContentView(root)
        renderStep()
    }

    private fun renderStep() {
        stepContainer.removeAllViews()
        backBtn.visibility = if (step == 0) View.INVISIBLE else View.VISIBLE
        nextBtn.text = if (step == 4) "Meet Aagna" else "Continue"
        (progressFill.layoutParams as LinearLayout.LayoutParams).weight = (step + 1) / 5f
        progressFill.requestLayout()

        when (step) {
            0 -> renderNameStep()
            1 -> renderLanguageStep()
            2 -> renderVoiceStep()
            3 -> renderPersonaStep()
            4 -> renderRoutineStep()
        }
    }

    private fun renderNameStep() {
        mascot.state = DuplexState.IDLE
        stepTitle.text = "Hi, I'm Aagna."
        stepSubtitle.text = "What should I call you?"
        val input = EditText(this).apply {
            hint = "Your first name (e.g. Ravi)"
            setHintTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 16f
            setText(chosenName)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(LiquidGlassTokens.CARD_ELEVATED)
                cornerRadius = dp(18).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
            )
        }
        stepContainer.addView(input)
        nextBtn.setOnClickListener {
            chosenName = input.text.toString().trim()
            performHaptic(HapticFeedbackConstants.CLOCK_TICK)
            step = 1
            renderStep()
        }
    }

    private fun renderLanguageStep() {
        val greetName = chosenName.ifBlank { "friend" }
        stepTitle.text = "Lovely to meet you, $greetName."
        stepSubtitle.text = "Which language feels like home?"
        val langs = listOf(
            "en-IN" to "English (India)",
            "te-IN" to "తెలుగు · Telugu",
            "hi-IN" to "हिन्दी · Hindi",
            "ta-IN" to "தமிழ் · Tamil"
        )
        langs.forEach { (code, label) ->
            stepContainer.addView(optionCard(label, if (code == "en-IN") "Natural Hinglish/Tenglish ready" else "Native script + English code-mix", chosenLang == code) {
                chosenLang = code
                chosenSpeaker = VerifiedSpeakers.speakerFor(code)
                renderStep()
            })
        }
        nextBtn.setOnClickListener {
            performHaptic(HapticFeedbackConstants.CLOCK_TICK)
            step = 2
            renderStep()
        }
    }

    private fun renderVoiceStep() {
        stepTitle.text = "Pick the voice that feels kindest."
        stepSubtitle.text = "24 kHz wideband warm audio — tap to select & preview."
        val speakers = VerifiedSpeakers.optionsFor(chosenLang)
        speakers.forEach { opt ->
            stepContainer.addView(optionCard(opt.displayName, opt.vibe, chosenSpeaker == opt.id) {
                chosenSpeaker = opt.id
                renderStep()
                previewVoice(opt.id)
            })
        }
        nextBtn.setOnClickListener {
            performHaptic(HapticFeedbackConstants.CLOCK_TICK)
            step = 3
            renderStep()
        }
    }

    private fun renderPersonaStep() {
        stepTitle.text = "How should I show up for you?"
        stepSubtitle.text = "You can switch vibes anytime in 1 tap."
        AssistantPersona.values().forEach { p ->
            val sub = when (p) {
                AssistantPersona.COMPANION -> "Warm, gentle, supportive everyday companion"
                AssistantPersona.CHIEF_OF_STAFF -> "Calm, crisp, proactive action & planning"
                AssistantPersona.COACH -> "Encouraging mentor & study partner"
            }
            stepContainer.addView(optionCard(p.label, sub, chosenPersona == p.key) {
                chosenPersona = p.key
                renderStep()
            })
        }
        nextBtn.setOnClickListener {
            performHaptic(HapticFeedbackConstants.CLOCK_TICK)
            step = 4
            renderStep()
        }
    }

    private fun renderRoutineStep() {
        stepTitle.text = "When does your day flow?"
        stepSubtitle.text = "Helps Aagna time your calm Morning & Evening check-ins."
        stepContainer.addView(TextView(this).apply {
            text = "Morning starts around"
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        })
        stepContainer.addView(chipRow(listOf("06:00", "07:00", "08:00", "09:00"), chosenWake) {
            chosenWake = it; renderStep()
        })
        stepContainer.addView(TextView(this).apply {
            text = "Wind down around"
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 13f
            setPadding(0, dp(18), 0, dp(8))
        })
        stepContainer.addView(chipRow(listOf("21:30", "22:30", "23:00", "00:00"), chosenSleep) {
            chosenSleep = it; renderStep()
        })
        nextBtn.setOnClickListener {
            performHaptic(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
            completeOnboarding()
        }
    }

    private fun optionCard(title: String, subtitle: String, selected: Boolean, onTap: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(if (selected) 0xFF282338.toInt() else LiquidGlassTokens.CARD_ELEVATED)
                cornerRadius = dp(18).toFloat()
                if (selected) setStroke(dp(2), LiquidGlassTokens.WARM_PEACH)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            addView(TextView(this@OnboardingActivity).apply {
                text = title
                setTextColor(if (selected) LiquidGlassTokens.WARM_PEACH else LiquidGlassTokens.TEXT_PRIMARY)
                textSize = 15.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            })
            addView(TextView(this@OnboardingActivity).apply {
                text = subtitle
                setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
                textSize = 12.5f
                setPadding(0, dp(2), 0, 0)
            })
            setOnClickListener {
                performHaptic(HapticFeedbackConstants.CLOCK_TICK)
                onTap()
            }
        }
    }

    private fun chipRow(values: List<String>, selected: String, onSelect: (String) -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            values.forEach { v ->
                val isSel = v == selected
                addView(Button(this@OnboardingActivity).apply {
                    text = v
                    isAllCaps = false
                    textSize = 13f
                    stateListAnimator = null
                    setTextColor(if (isSel) Color.parseColor("#2B1810") else LiquidGlassTokens.TEXT_PRIMARY)
                    background = GradientDrawable().apply {
                        setColor(if (isSel) LiquidGlassTokens.WARM_PEACH else LiquidGlassTokens.CARD_ELEVATED)
                        cornerRadius = dp(99).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
                    setOnClickListener { onSelect(v) }
                })
            }
        }
    }

    private fun previewVoice(speakerId: String) {
        if (config.sarvamApiKey.isBlank()) return
        val name = chosenName.ifBlank { "friend" }
        val sample = when (chosenLang) {
            "te-IN" -> "హాయ్ $name, నేను ఆజ్ఞ. మీకు సహాయం చేయడానికి ఎప్పుడూ సిద్ధంగా ఉన్నాను."
            "hi-IN" -> "हाय $name, मैं आज्ञा हूँ। मैं हमेशा आपकी मदद के लिए यहाँ हूँ।"
            "ta-IN" -> "வணக்கம் $name, நான் ஆக்ஞா. உங்களுக்கு உதவ தயாராக இருக்கிறேன்."
            else -> "Hi $name, I'm Aagna. I'm right here whenever you need a hand."
        }
        mascot.state = DuplexState.SPEAKING
        lifecycleScope.launch(Dispatchers.IO) {
            val audio = previewAudio ?: VoiceAudioEngine(
                onPcmChunk = {},
                onRmsLevel = { rms -> runOnUiThread { mascot.rmsLevel = rms } },
                context = this@OnboardingActivity
            ).also { previewAudio = it }
            audio.prepareForSweetPlayback()
            val tts = BulbulTtsClient(httpClient, wsStagger)
            tts.synthesizeStream(
                apiKey = config.sarvamApiKey,
                text = sample,
                langCode = chosenLang,
                speaker = speakerId,
                turnId = 1L,
                isCurrentTurn = { true },
                onAudioChunk = { pcm -> audio.writePcm16(pcm) },
                preset = chosenPreset
            )
            audio.finishPlaybackUtterance()
            runOnUiThread { mascot.state = DuplexState.IDLE }
        }
    }

    private fun completeOnboarding() {
        val finalName = chosenName.trim()
        config.userDisplayName = finalName
        config.defaultLang = chosenLang
        config.defaultSpeaker = chosenSpeaker
        config.voiceWarmthPreset = chosenPreset
        config.personaMode = chosenPersona
        config.wakeWindow = chosenWake
        config.sleepWindow = chosenSleep
        config.onboardingCompletedV6 = true

        graphStore.updateIdentity {
            it.copy(
                displayName = finalName.ifBlank { it.displayName },
                languagesCsv = chosenLang,
                wakeWindow = chosenWake,
                sleepWindow = chosenSleep
            )
        }
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewAudio?.release()
    }

    private fun performHaptic(code: Int) {
        window?.decorView?.performHapticFeedback(code)
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()
}
