package com.aagna.os.ui

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.aagna.os.accessibility.AagnaAccessibilityService
import com.aagna.os.accessibility.SummaryEntry
import com.aagna.os.accessibility.SummaryHistoryStore
import com.aagna.os.brain.AssistantPersona
import com.aagna.os.brain.CommitmentItem
import com.aagna.os.brain.CommitmentStore
import com.aagna.os.brain.EpisodicMemoryStore
import com.aagna.os.brain.KnowsMeGraphStore
import com.aagna.os.config.VerifiedSpeakers
import com.aagna.os.config.VoiceWarmthPreset
import java.util.Calendar
import com.aagna.os.config.AagnaConfig
import com.aagna.os.os.AagnaNotificationListener
import com.aagna.os.os.OemSurvivalHelper
import com.aagna.os.os.SavedPlace
import com.aagna.os.os.UserVaultStore
import com.aagna.os.voice.BulbulTtsClient
import com.aagna.os.voice.DuplexState
import com.aagna.os.voice.VoiceAudioEngine
import com.aagna.os.voice.WsOpenStagger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Aagna Personal AI OS v5.0 ("Beast Mode") — Living Personal Assistant Hub:
 * - Hero Orb + Persona Switcher (Companion | Chief of Staff | Coach) + Hands-Free Toggle
 * - Today's Commitments & Follow-Ups (auto-extracted from Calls, Voice & Notes + 1-tap "Do It")
 * - What Aagna Remembers (Encrypted Long-Term Episodic Memory Viewer & Quick Add)
 * - 1-Tap Voice Routines + Personal Context Vault + Recordings & Summaries + 8 Device Access Rows
 */
class MainActivity : AppCompatActivity() {

    private lateinit var config: AagnaConfig
    private lateinit var historyStore: SummaryHistoryStore
    private lateinit var vaultStore: UserVaultStore
    private lateinit var memoryStore: EpisodicMemoryStore
    private lateinit var knowsMeGraph: KnowsMeGraphStore
    private lateinit var incognitoBtn: Button
    private lateinit var wakeWordBtn: Button
    private lateinit var greetingTitle: TextView
    private lateinit var commitmentStore: CommitmentStore

    private lateinit var heroMascot: MascotCanvasView
    private lateinit var connBadge: TextView
    private lateinit var commitmentsContainer: LinearLayout
    private lateinit var memoriesContainer: LinearLayout
    private lateinit var historyContainer: LinearLayout
    private lateinit var handsFreeBtn: Button
    private val personaBtns = mutableMapOf<String, Button>()

    private lateinit var rowA11yDot: View
    private lateinit var rowA11yState: TextView
    private lateinit var rowOvDot: View
    private lateinit var rowOvState: TextView
    private lateinit var rowNotifDot: View
    private lateinit var rowNotifState: TextView
    private lateinit var rowDndDot: View
    private lateinit var rowDndState: TextView
    private lateinit var rowMicDot: View
    private lateinit var rowMicState: TextView
    private lateinit var rowContactsDot: View
    private lateinit var rowContactsState: TextView
    private lateinit var rowCallDot: View
    private lateinit var rowCallState: TextView
    private lateinit var rowBatDot: View
    private lateinit var rowBatState: TextView
    private lateinit var launchBtn: Button
    private lateinit var testVoiceBtn: Button
    private lateinit var vaultBody: LinearLayout
    private lateinit var credsBody: LinearLayout
    private lateinit var credsChevron: TextView

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
    private val wsStagger = WsOpenStagger(300L)
    private var previewAudio: VoiceAudioEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AagnaConfig(this)
        historyStore = SummaryHistoryStore(this)
        vaultStore = UserVaultStore(this)
        memoryStore = EpisodicMemoryStore(this)
        knowsMeGraph = KnowsMeGraphStore(this)
        commitmentStore = CommitmentStore(this)
        if (!config.onboardingCompletedV6) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }

        window.statusBarColor = LiquidGlassTokens.SURFACE_BG
        window.navigationBarColor = LiquidGlassTokens.SURFACE_BG

        val scroll = ScrollView(this).apply {
            setBackgroundColor(LiquidGlassTokens.SURFACE_BG)
            isVerticalScrollBarEnabled = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(42), dp(20), dp(40))
        }
        scroll.addView(root)

        // Hero Mascot + Title
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(20))
        }
        heroMascot = MascotCanvasView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(106))
        }
        hero.addView(heroMascot)

        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val timeGreet = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            in 17..20 -> "Good evening"
            else -> "Good night"
        }
        val who = config.userDisplayName.ifBlank { knowsMeGraph.load().identity.displayName }
        greetingTitle = TextView(this).apply {
            text = if (who.isNotBlank()) "$timeGreet, $who" else "Aagna OS"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 34f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = -0.025f
            setPadding(0, dp(6), 0, dp(2))
        }
        hero.addView(greetingTitle)

        val subtitle = TextView(this).apply {
            text = "v7.0 Hey Aagna Wake-Word · Pocket Guard · 24 kHz Sweet Voice · Knows-Me"
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 13.5f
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

        // Primary CTA: Activate Aagna OS
        launchBtn = Button(this).apply {
            text = "Activate Aagna OS"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(LiquidGlassTokens.ACCENT_CORE, LiquidGlassTokens.ACCENT_INDIGO)
            ).apply { cornerRadius = dp(18).toFloat() }
            stateListAnimator = null
            minHeight = dp(54)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
            ).apply { bottomMargin = dp(10) }
            setOnClickListener { launchMascot(null) }
        }
        root.addView(launchBtn)

        testVoiceBtn = Button(this).apply {
            text = "Preview Sweet Voice (24 kHz)"
            isAllCaps = false
            setTextColor(LiquidGlassTokens.ACCENT_CORE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = glassCardDrawable(16)
            stateListAnimator = null
            minHeight = dp(46)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { bottomMargin = dp(20) }
            setOnClickListener { playVoiceGreeting() }
        }
        root.addView(testVoiceBtn)

        // Section: Assistant Persona & Hands-Free Mode
        root.addView(groupHeader("ASSISTANT PERSONALITY & FLOW"))
        val personaCard = insetGroupCard(padV = 12)
        val personaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        AssistantPersona.values().forEach { p ->
            val btn = Button(this).apply {
                text = p.label
                isAllCaps = false
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) }
                setOnClickListener {
                    config.personaMode = p.key
                    refreshPersonaUi()
                }
            }
            personaBtns[p.key] = btn
            personaRow.addView(btn)
        }
        personaCard.addView(personaRow)

        handsFreeBtn = Button(this).apply {
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            )
            setOnClickListener {
                config.handsFreeContinuous = !config.handsFreeContinuous
                refreshPersonaUi()
            }
        }
        personaCard.addView(handsFreeBtn)

        incognitoBtn = Button(this).apply {
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                config.incognitoMode = !config.incognitoMode
                refreshPersonaUi()
            }
        }
        personaCard.addView(incognitoBtn)

        wakeWordBtn = Button(this).apply {
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                config.wakeWordEnabled = !config.wakeWordEnabled
                refreshPersonaUi()
            }
        }
        personaCard.addView(wakeWordBtn)

        val voicePresetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        VoiceWarmthPreset.values().forEach { vp ->
            voicePresetRow.addView(Button(this).apply {
                text = vp.label.substringBefore(" ")
                isAllCaps = false
                textSize = 11.5f
                stateListAnimator = null
                val isSel = config.voiceWarmthPreset == vp
                setTextColor(if (isSel) Color.parseColor("#2B1810") else LiquidGlassTokens.TEXT_SECONDARY)
                background = pillDrawable(if (isSel) "#FFBEA3" else "#1E2638", 99)
                layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(4) }
                setOnClickListener {
                    config.voiceWarmthPreset = vp
                    Toast.makeText(this@MainActivity, "Voice set to ${vp.label}", Toast.LENGTH_SHORT).show()
                    playVoiceGreeting()
                }
            })
        }
        personaCard.addView(voicePresetRow)

        val rerunBtn = Button(this).apply {
            text = "Customize Name, Language & Sweet Voice"
            isAllCaps = false
            textSize = 12.5f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.WARM_PEACH)
            background = pillDrawable("#1E2638", 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                startActivity(Intent(this@MainActivity, OnboardingActivity::class.java))
            }
        }
        personaCard.addView(rerunBtn)
        root.addView(personaCard)

        // Section: Today's Commitments & Follow-Ups
        root.addView(groupHeader("TODAY'S COMMITMENTS & FOLLOW-UPS"))
        commitmentsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }
        root.addView(commitmentsContainer)

        // Section: What Aagna Remembers (Episodic Memory)
        root.addView(groupHeader("WHAT AAGNA REMEMBERS"))
        val memCard = insetGroupCard(padV = 12)
        val addMemRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val memInput = EditText(this).apply {
            hint = "Teach Aagna a fact (e.g. Exam on May 14, Amma loves filter coffee)"
            setHintTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 13f
            background = pillDrawable("#1E2638", 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addMemBtn = Button(this).apply {
            text = "Save"
            isAllCaps = false
            textSize = 12.5f
            stateListAnimator = null
            setTextColor(Color.WHITE)
            background = pillDrawable("#5AC8FA", 12)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(36)).apply { marginStart = dp(6) }
            setOnClickListener {
                val txt = memInput.text.toString().trim()
                if (txt.isNotEmpty()) {
                    memoryStore.remember("general", txt)
                    knowsMeGraph.distillFromUtteranceFast(txt, false) ?: knowsMeGraph.addEpisode(txt, explicitUser = true)
                    memInput.setText("")
                    refreshMemoriesUi()
                }
            }
        }
        addMemRow.addView(memInput)
        addMemRow.addView(addMemBtn)
        memCard.addView(addMemRow)
        memoriesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        memCard.addView(memoriesContainer)
        memCard.addView(Button(this).apply {
            text = "Open 5-Tab Memory Center (People, Goals, Allergies)  ›"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.WARM_PEACH)
            background = pillDrawable("#1E2638", 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { topMargin = dp(10) }
            setOnClickListener { startActivity(Intent(this@MainActivity, MemoryCenterActivity::class.java)) }
        })
        root.addView(memCard)

        // Section: OEM Survival & Health Watchdog (Xiaomi / OnePlus / Realme / Vivo / Samsung)
        root.addView(groupHeader("OEM SURVIVAL & HEALTH"))
        val oemCard = insetGroupCard(padV = 12)
        val oemProf = OemSurvivalHelper.detectProfile(this)
        oemCard.addView(TextView(this).apply {
            text = "${oemProf.brandLabel} · ${oemProf.severity}"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        oemCard.addView(TextView(this).apply {
            text = OemSurvivalHelper.healthSummary(this@MainActivity) + "\n" + oemProf.steps.joinToString("\n")
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 12.5f
            setPadding(0, dp(6), 0, dp(10))
        })
        oemCard.addView(Button(this).apply {
            text = "Open OEM Autostart & Battery Settings"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.STATUS_OK)
            background = pillDrawable("#1E2638", 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40))
            setOnClickListener { OemSurvivalHelper.openOemSurvivalSettings(this@MainActivity) }
        })
        root.addView(oemCard)

        // Section: 1-Tap Beast Mode Routines
        root.addView(groupHeader("1-TAP VOICE ROUTINES"))
        val routineScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20) }
        }
        val routineRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "Morning Brief" to "Morning brief",
            "Driving Mode" to "Driving mode",
            "Focus Mode" to "Focus mode",
            "Heading Home" to "Heading home"
        ).forEach { (label, trigger) ->
            routineRow.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                stateListAnimator = null
                setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
                setPadding(dp(16), 0, dp(16), 0)
                background = glassCardDrawable(99)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)
                ).apply { marginEnd = dp(8) }
                setOnClickListener { launchMascot(trigger) }
            })
        }
        routineScroll.addView(routineRow)
        root.addView(routineScroll)

        // Section: Personal Context Vault
        root.addView(groupHeader("PERSONAL CONTEXT VAULT"))
        val vaultCard = insetGroupCard()
        val vaultToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(4))
            setOnClickListener {
                vaultBody.visibility = if (vaultBody.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        vaultToggle.addView(TextView(this).apply {
            text = "Name, Home, Office, Usual Food & Cab"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        vaultToggle.addView(TextView(this).apply {
            text = "Edit  ›"
            setTextColor(LiquidGlassTokens.ACCENT_CORE)
            textSize = 13f
        })
        vaultCard.addView(vaultToggle)

        val snap = vaultStore.getSnapshot()
        vaultBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
        }
        val nameInput = vaultField("Your Preferred Name (for personal greetings)", config.userDisplayName)
        val homeInput = vaultField("Home Address (e.g. Jubilee Hills, Hyderabad)", snap.places["home"]?.address.orEmpty())
        val officeInput = vaultField("Office Address", snap.places["office"]?.address.orEmpty())
        val foodInput = vaultField("Usual Food / Dietary Pref (e.g. Veg Masala Dosa)", snap.favoriteFood)
        val cabInput = vaultField("Preferred Cab (Auto / Mini / Sedan / Bike)", snap.preferredCabType)
        vaultBody.addView(nameInput)
        vaultBody.addView(homeInput)
        vaultBody.addView(officeInput)
        vaultBody.addView(foodInput)
        vaultBody.addView(cabInput)

        val saveVaultBtn = Button(this).apply {
            text = "Save Personal Vault"
            isAllCaps = false
            setTextColor(LiquidGlassTokens.STATUS_OK)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            background = pillDrawable("#1E2638", 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                config.userDisplayName = nameInput.text.toString().trim()
                val cur = vaultStore.getSnapshot()
                val places = cur.places.toMutableMap()
                homeInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
                    places["home"] = SavedPlace("home", it)
                }
                officeInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
                    places["office"] = SavedPlace("office", it)
                }
                vaultStore.saveSnapshot(
                    cur.copy(
                        places = places,
                        favoriteFood = foodInput.text.toString().trim(),
                        preferredCabType = cabInput.text.toString().trim()
                    )
                )
                vaultBody.visibility = View.GONE
                Toast.makeText(this@MainActivity, "Personal Vault saved securely", Toast.LENGTH_SHORT).show()
            }
        }
        vaultBody.addView(saveVaultBtn)
        vaultCard.addView(vaultBody)
        root.addView(vaultCard)

        // Section: Recordings, Summaries & Task Logs
        root.addView(groupHeader("RECORDINGS & SUMMARIES"))
        historyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }
        root.addView(historyContainer)

        // Section: Official Mobilerun Portal Pairing (127.0.0.1:8080/8081, zero cloud)
        root.addView(groupHeader("MOBILERUN PORTAL (LOCAL)"))
        val portalCard = insetGroupCard()
        val portalInstalled = com.aagna.os.portal.MobilerunPortalClient.isPortalInstalled(this)
        val portalStatus = TextView(this).apply {
            text = when {
                !portalInstalled -> "Not installed — tap below to download official APK"
                config.isPortalConfigured -> "Installed • Token saved (tap Test Connection)"
                else -> "Installed • Enable local servers & paste auth token"
            }
            setTextColor(Color.parseColor(if (portalInstalled && config.isPortalConfigured) "#5EEAD4" else "#FBD38D"))
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        }
        portalCard.addView(portalStatus)

        val portalChecklist = TextView(this).apply {
            text = "1. Enable Mobilerun Portal Accessibility\n2. Enable Mobilerun Keyboard (100% reliable typing)\n3. Enable Local HTTP (8080) & WS (8081) and copy Auth Token"
            setTextColor(Color.parseColor("#B8B2C2"))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        portalCard.addView(portalChecklist)

        val portalBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dlOrOpenBtn = Button(this).apply {
            text = if (portalInstalled) "Open Portal" else "Download Portal APK"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            background = pillDrawable("#0A84FF", 12)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                if (com.aagna.os.portal.MobilerunPortalClient.isPortalInstalled(this@MainActivity)) {
                    packageManager.getLaunchIntentForPackage(com.aagna.os.portal.MobilerunPortalClient.PORTAL_PACKAGE)
                        ?.let { startActivity(it) }
                } else {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(com.aagna.os.portal.MobilerunPortalClient.PORTAL_RELEASES_URL)))
                }
            }
        }
        portalBtnRow.addView(dlOrOpenBtn)
        portalCard.addView(portalBtnRow)

        val portalTokenInput = EditText(this).apply {
            hint = "Paste Portal Auth Token"
            setHintTextColor(Color.parseColor("#918B9C"))
            setTextColor(Color.WHITE)
            textSize = 13f
            setText(config.portalAuthToken)
            background = pillDrawable("#2C2C2E", 11)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(44)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        portalCard.addView(portalTokenInput)

        val testPortalBtn = Button(this).apply {
            text = "Save & Test Portal Connection"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.parseColor("#5EEAD4"))
            background = pillDrawable("#2C2C2E", 11)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                config.portalAuthToken = portalTokenInput.text.toString().trim()
                portalStatus.text = "Testing 127.0.0.1:${config.portalHttpPort}..."
                val client = com.aagna.os.portal.MobilerunPortalClient(
                    httpPort = config.portalHttpPort,
                    wsPort = config.portalWsPort,
                    tokenProvider = { config.portalAuthToken }
                )
                lifecycleScope.launch {
                    val pingRes = client.ping()
                    if (pingRes.getOrDefault(false)) {
                        val st = client.getUiState()
                        if (st.rawError == null) {
                            portalStatus.text = "Portal Connected (127.0.0.1:${config.portalHttpPort}) • ${st.elements.size} elements ready"
                            portalStatus.setTextColor(Color.parseColor("#5EEAD4"))
                        } else {
                            portalStatus.text = st.rawError
                            portalStatus.setTextColor(Color.parseColor("#F28B72"))
                        }
                    } else {
                        portalStatus.text = "Portal HTTP server off — open Portal Settings & enable port ${config.portalHttpPort}"
                        portalStatus.setTextColor(Color.parseColor("#F28B72"))
                    }
                }
            }
        }
        portalCard.addView(testPortalBtn)
        root.addView(portalCard)

        // Section: Device Access (8 Apple Inset Grouped Rows)
        root.addView(groupHeader("DEVICE ACCESS"))
        val permCard = insetGroupCard(padV = 4)

        val a11yRow = statusRow("Accessibility & Vision", "Operate ANY app + Smart Reply + Vision fallback") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        rowA11yDot = a11yRow.first; rowA11yState = a11yRow.second
        permCard.addView(a11yRow.third); permCard.addView(hairline())

        val ovRow = statusRow("Floating Overlay", "Liquid Glass orb & Call-Record auto-pill") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        rowOvDot = ovRow.first; rowOvState = ovRow.second
        permCard.addView(ovRow.third); permCard.addView(hairline())

        val notifRow = statusRow("Notification Access", "Unread digest & direct WhatsApp background reply") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        rowNotifDot = notifRow.first; rowNotifState = notifRow.second
        permCard.addView(notifRow.third); permCard.addView(hairline())

        val dndRow = statusRow("Do Not Disturb Policy", "Silent mode & Focus/Driving routines") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
        rowDndDot = dndRow.first; rowDndState = dndRow.second
        permCard.addView(dndRow.third); permCard.addView(hairline())

        val micRow = statusRow("Microphone", "Hands-free companion, barge-in & call recorder") {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 10)
        }
        rowMicDot = micRow.first; rowMicState = micRow.second
        permCard.addView(micRow.third); permCard.addView(hairline())

        val contactsRow = statusRow("Contacts", "Resolve names for WhatsApp, SMS & calls") {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), 11)
        }
        rowContactsDot = contactsRow.first; rowContactsState = contactsRow.second
        permCard.addView(contactsRow.third); permCard.addView(hairline())

        val callRow = statusRow("Phone & Call State", "Direct calls + automatic call-record pill") {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE),
                12
            )
        }
        rowCallDot = callRow.first; rowCallState = callRow.second
        permCard.addView(callRow.third); permCard.addView(hairline())

        val batRow = statusRow("Battery Saver Exempt", "Keep Aagna alive on MIUI / ColorOS / OneUI") {
            requestIgnoreBatteryOptimizations()
        }
        rowBatDot = batRow.first; rowBatState = batRow.second
        permCard.addView(batRow.third)
        root.addView(permCard)

        // Section: Collapsible NDA-Safe Credentials
        root.addView(groupHeader("SARVAM AI CREDENTIALS"))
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
            text = "API Key & Voice Model"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        credsChevron = TextView(this).apply { textSize = 13f }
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
            setHintTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(config.sarvamApiKey)
            background = pillDrawable("#1E2638", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(44)
        }
        credsBody.addView(keyInput)

        val exprInput = EditText(this).apply {
            hint = "Optional: Sarvam's latest TTS model"
            setHintTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 14f
            setText(config.customExpressiveTtsModel)
            background = pillDrawable("#1E2638", 12)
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
            setTextColor(LiquidGlassTokens.ACCENT_CORE)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            background = pillDrawable("#1E2638", 12)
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
        refreshPersonaUi()
    }

    private fun refreshPersonaUi() {
        val active = config.personaMode
        personaBtns.forEach { (key, btn) ->
            val selected = key.equals(active, ignoreCase = true)
            btn.setTextColor(if (selected) Color.WHITE else LiquidGlassTokens.TEXT_SECONDARY)
            btn.background = pillDrawable(if (selected) "#5AC8FA" else "#1E2638", 99)
        }
        val hf = config.handsFreeContinuous
        handsFreeBtn.text = if (hf) "Hands-Free Continuous Talk: ON" else "Hands-Free Continuous Talk: OFF"
        handsFreeBtn.setTextColor(if (hf) LiquidGlassTokens.STATUS_OK else LiquidGlassTokens.TEXT_SECONDARY)
        handsFreeBtn.background = pillDrawable(if (hf) "#1E34D399" else "#1E2638", 12)
        val incog = config.incognitoMode
        incognitoBtn.text = if (incog) "Private Voice Mode: ON (Memory Paused)" else "Private Voice Mode: OFF (Learning Active)"
        incognitoBtn.setTextColor(if (incog) LiquidGlassTokens.STATUS_WARN else LiquidGlassTokens.TEXT_SECONDARY)
        incognitoBtn.background = pillDrawable(if (incog) "#26FBD38D" else "#1E2638", 12)
        val ww = config.wakeWordEnabled
        wakeWordBtn.text = if (ww) "'Hey Aagna' Wake-Word: ON (Pocket Guard Active)" else "'Hey Aagna' Wake-Word: OFF"
        wakeWordBtn.setTextColor(if (ww) LiquidGlassTokens.WARM_CYAN else LiquidGlassTokens.TEXT_SECONDARY)
        wakeWordBtn.background = pillDrawable(if (ww) "#229CE3EB" else "#1E2638", 12)
    }

    private fun refreshCommitmentsUi() {
        commitmentsContainer.removeAllViews()
        val items = commitmentStore.listOpen(limit = 6)
        if (items.isEmpty()) {
            val emptyCard = insetGroupCard(padV = 12)
            emptyCard.addView(TextView(this).apply {
                text = "No open commitments. Promises from your recorded calls, meetings, and voice conversations appear here automatically."
                setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
                textSize = 12.5f
                lineHeight = dp(17)
            })
            commitmentsContainer.addView(emptyCard)
            return
        }
        val card = insetGroupCard(padV = 8)
        items.forEachIndexed { idx, item ->
            card.addView(buildCommitmentRow(item))
            if (idx < items.lastIndex) card.addView(hairline())
        }
        commitmentsContainer.addView(card)
    }

    private fun buildCommitmentRow(item: CommitmentItem): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = item.title
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        val subText = listOfNotNull(item.source.takeIf { it.isNotBlank() }, item.dueHint.takeIf { it.isNotBlank() }).joinToString(" · ")
        if (subText.isNotBlank()) {
            col.addView(TextView(this).apply {
                text = subText
                setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
                textSize = 11.5f
            })
        }
        val doBtn = Button(this).apply {
            text = "Do It"
            isAllCaps = false
            textSize = 11.5f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.ACCENT_CORE)
            background = pillDrawable("#1E5AC8FA", 99)
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(30)).apply { marginEnd = dp(6) }
            setOnClickListener { launchMascot(item.title) }
        }
        val doneBtn = Button(this).apply {
            text = "Done"
            isAllCaps = false
            textSize = 11.5f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.STATUS_OK)
            background = pillDrawable("#1E34D399", 99)
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(30))
            setOnClickListener {
                commitmentStore.toggleComplete(item.id)
                refreshCommitmentsUi()
            }
        }
        row.addView(col)
        row.addView(doBtn)
        row.addView(doneBtn)
        return row
    }

    private fun refreshMemoriesUi() {
        memoriesContainer.removeAllViews()
        val mems = memoryStore.listAll().take(6)
        if (mems.isEmpty()) {
            memoriesContainer.addView(TextView(this).apply {
                text = "Say 'Remember that...' anytime or add facts above so Aagna knows your world."
                setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
                textSize = 12.5f
            })
            return
        }
        mems.forEach { m ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            row.addView(TextView(this).apply {
                text = m.text
                setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = "×"
                textSize = 15f
                stateListAnimator = null
                setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
                setBackgroundColor(Color.TRANSPARENT)
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    memoryStore.forget(m.id)
                    refreshMemoriesUi()
                }
            })
            memoriesContainer.addView(row)
        }
    }

    private fun vaultField(hintText: String, initial: String): EditText = EditText(this).apply {
        hint = hintText
        setHintTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
        setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
        textSize = 13.5f
        setText(initial)
        background = pillDrawable("#1E2638", 12)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        minHeight = dp(42)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
        refreshCommitmentsUi()
        refreshMemoriesUi()
        refreshHistoryFeed()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewAudio?.release()
    }

    private fun refreshHistoryFeed() {
        historyContainer.removeAllViews()
        val entries = historyStore.list(limit = 6)
        if (entries.isEmpty()) {
            val emptyCard = insetGroupCard(padV = 14)
            emptyCard.addView(TextView(this).apply {
                text = "Your voice recordings, call/meeting summaries, screen explanations, and completed tasks will appear here."
                setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
                textSize = 13f
                lineHeight = dp(18)
            })
            historyContainer.addView(emptyCard)
            return
        }
        val fmt = SimpleDateFormat("dd MMM · HH:mm", Locale.US)
        for (e in entries) {
            historyContainer.addView(buildHistoryCard(e, fmt.format(Date(e.timestampMs))))
        }
    }

    private fun buildHistoryCard(entry: SummaryEntry, timeStr: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassCardDrawable(18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = entry.kind.uppercase(Locale.US)
            setTextColor(LiquidGlassTokens.ACCENT_CORE)
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = pillDrawable("#1E5AC8FA", 99)
        })
        header.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        header.addView(TextView(this).apply {
            text = timeStr
            setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            textSize = 11f
            fontFeatureSettings = "tnum"
        })
        card.addView(header)

        card.addView(TextView(this).apply {
            text = entry.title
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(2))
        })
        card.addView(TextView(this).apply {
            text = entry.body.take(260)
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 12.5f
            maxLines = 4
            lineHeight = dp(17)
        })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        btnRow.addView(miniActionBtn("Copy") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(entry.title, entry.body))
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        })
        btnRow.addView(miniActionBtn("Share") {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, entry.title)
                putExtra(Intent.EXTRA_TEXT, entry.body)
            }
            startActivity(Intent.createChooser(send, "Share Summary"))
        })
        btnRow.addView(miniActionBtn("Speak") {
            speakPreviewText(entry.spokenSummary.ifBlank { entry.body.take(220) })
        })
        card.addView(btnRow)
        return card
    }

    private fun miniActionBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 11.5f
        stateListAnimator = null
        setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
        background = pillDrawable("#1EFFFFFF", 99)
        layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun refreshStatuses() {
        val hasKey = config.sarvamApiKey.isNotBlank()
        if (hasKey) {
            connBadge.text = "●  Sarvam AI Connected"
            connBadge.setTextColor(LiquidGlassTokens.STATUS_OK)
            connBadge.background = pillDrawable("#1E34D399", 99)
            credsChevron.text = "Configured  ›"
            credsChevron.setTextColor(LiquidGlassTokens.STATUS_OK)
        } else {
            connBadge.text = "●  Add API Key Below"
            connBadge.setTextColor(LiquidGlassTokens.STATUS_WARN)
            connBadge.background = pillDrawable("#1EFBBF24", 99)
            credsChevron.text = "Required  ›"
            credsChevron.setTextColor(LiquidGlassTokens.STATUS_WARN)
        }

        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        setRowStatus(rowA11yDot, rowA11yState, AagnaAccessibilityService.isEnabled)
        setRowStatus(rowOvDot, rowOvState, Settings.canDrawOverlays(this))
        setRowStatus(rowNotifDot, rowNotifState, AagnaNotificationListener.isPermissionGranted(this))
        setRowStatus(rowDndDot, rowDndState, nm.isNotificationPolicyAccessGranted)
        setRowStatus(
            rowMicDot, rowMicState,
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
        setRowStatus(
            rowContactsDot, rowContactsState,
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        )
        setRowStatus(
            rowCallDot, rowCallState,
            ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        )
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        setRowStatus(rowBatDot, rowBatState, pm.isIgnoringBatteryOptimizations(packageName))
    }

    private fun setRowStatus(dot: View, label: TextView, ok: Boolean) {
        dot.background = dotDrawable(if (ok) LiquidGlassTokens.STATUS_OK else LiquidGlassTokens.STATUS_WARN)
        label.text = if (ok) "Active" else "Enable"
        label.setTextColor(if (ok) LiquidGlassTokens.STATUS_OK else LiquidGlassTokens.ACCENT_CORE)
    }

    private fun playVoiceGreeting() {
        val lang = config.defaultLang
        val namePart = config.userDisplayName.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
        val greeting = when (lang) {
            "te-IN" -> "నమస్కారం$namePart! నేను ఆజ్ఞ. ఈరోజు నీకు ఏ సహాయం కావాలి?"
            "hi-IN" -> "नमस्ते$namePart! मैं आज्ञा हूँ। आज क्या करना है, बताओ?"
            "ta-IN" -> "வணக்கம்$namePart! நான் ஆக்ஞா. இன்னைக்கு உங்களுக்கு என்ன உதவி வேணும்?"
            else -> "Hey$namePart! I'm Aagna, your personal AI assistant. Talk to me or tell me what to handle."
        }
        speakPreviewText(greeting)
    }

    private fun speakPreviewText(text: String) {
        val key = config.sarvamApiKey
        if (key.isBlank()) {
            credsBody.visibility = View.VISIBLE
            Toast.makeText(this, "Enter your Sarvam API key first", Toast.LENGTH_SHORT).show()
            return
        }
        val lang = config.defaultLang
        heroMascot.state = DuplexState.SPEAKING
        testVoiceBtn.text = "Speaking..."
        testVoiceBtn.isEnabled = false

        val audio = previewAudio ?: VoiceAudioEngine({}, context = this).also { previewAudio = it }
        val tts = BulbulTtsClient(httpClient, wsStagger)
        lifecycleScope.launch(Dispatchers.IO) {
            val ttfa = tts.synthesizeStream(
                apiKey = key,
                text = text,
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

    private fun launchMascot(quickGoal: String?) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Enable Floating Overlay first", Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val intent = Intent(this, OverlayMascotService::class.java).apply {
            if (!quickGoal.isNullOrBlank()) {
                putExtra(OverlayMascotService.EXTRA_RUN_GOAL, quickGoal)
            }
        }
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
            background = dotDrawable(LiquidGlassTokens.STATUS_WARN)
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = titleText
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        textCol.addView(TextView(this).apply {
            text = descText
            setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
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
        setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
        textSize = 11.5f
        letterSpacing = 0.06f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(6), dp(2), dp(6), dp(7))
    }

    private fun insetGroupCard(padV: Int = 14) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = glassCardDrawable(20)
        setPadding(dp(14), dp(padV), dp(14), dp(padV))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(20) }
    }

    private fun glassCardDrawable(radiusDp: Int) = LiquidGlassDrawable(
        cornerRadiusPx = dp(radiusDp).toFloat(),
        fillColor = LiquidGlassTokens.CARD_ELEVATED,
        tintRimColor = 0x44FFFFFF,
        strokeWidthPx = dp(1).toFloat().coerceAtLeast(1f),
        enableNoiseGrain = true
    )

    private fun hairline() = View(this).apply {
        setBackgroundColor(0x1EFFFFFF)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 1
        ).apply { marginStart = dp(21) }
    }

    private fun pillDrawable(colorHex: String, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(Color.parseColor(colorHex))
    }

    private fun dotDrawable(colorInt: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(colorInt)
    }
}
