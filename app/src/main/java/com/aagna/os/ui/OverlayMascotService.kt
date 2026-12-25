package com.aagna.os.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.aagna.os.accessibility.AagnaAccessibilityService
import com.aagna.os.accessibility.KeylessWebSearchTool
import com.aagna.os.accessibility.PcmWavRecorder
import com.aagna.os.accessibility.SarvamRecordingSummarizer
import com.aagna.os.accessibility.SummaryEntry
import com.aagna.os.accessibility.SummaryHistoryStore
import com.aagna.os.accessibility.VisionGroundingEngine
import com.aagna.os.agent.AgentLoopEngine
import com.aagna.os.agent.LocalizedCopy
import com.aagna.os.agent.PendingSafetyHold
import com.aagna.os.agent.PrismSafetyGate
import com.aagna.os.agent.SarvamBuddyClient
import com.aagna.os.agent.SarvamPlannerClient
import com.aagna.os.agent.SarvamTranslateClient
import com.aagna.os.brain.AssistantPersona
import com.aagna.os.brain.CommitmentStore
import com.aagna.os.brain.EpisodicMemoryStore
import com.aagna.os.brain.IntentMode
import com.aagna.os.brain.BackgroundMemoryDistiller
import com.aagna.os.brain.KnowsMeGraphStore
import com.aagna.os.voice.AagnaWakeWordEngine
import com.aagna.os.voice.PocketModeGuard
import com.aagna.os.security.PrivacyEgressInterceptor
import android.content.res.Configuration
import com.aagna.os.brain.PersonalBrainEngine
import com.aagna.os.brain.ScreenCopilotEngine
import com.aagna.os.brain.SmartReplyOption
import com.aagna.os.config.AagnaConfig
import com.aagna.os.os.AagnaNotificationListener
import kotlinx.coroutines.delay
import com.aagna.os.config.CostTracker
import com.aagna.os.config.VerifiedSpeakers
import com.aagna.os.os.CallStateAutoPill
import com.aagna.os.os.ClipboardActionChip
import com.aagna.os.os.ClipboardDetector
import com.aagna.os.os.DeviceControlTools
import com.aagna.os.os.RoutineEngine
import com.aagna.os.os.UserVaultStore
import com.aagna.os.voice.BulbulTtsClient
import com.aagna.os.voice.DuplexState
import com.aagna.os.voice.DuplexVoiceManager
import com.aagna.os.voice.ExpressiveTtsClient
import com.aagna.os.voice.SaarasSttClient
import com.aagna.os.voice.VoiceAudioEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Aagna Voice OS v4.0 ("Beast Mode") — Apple Liquid Glass Universal Command Center Overlay:
 * - State 1: Docked right-edge Liquid Glass orb tab (spring settle drag) + Quick Settings Tile wake.
 * - State 2: Expanded Voice + 1-Tap Keyboard Command Capsule with Smart Clipboard Action Chips,
 *   Live Plan Timeline, Working Memory Chips, 4-pill Utility Dock (Explain | Record | Translate | Stop),
 *   and Apple HIG Destructive Safety Gate Hold Card.
 * - State 3: Slim Dynamic Top Pill with live step counter (`Step 3/20 · ...`), Pause, and Stop.
 * - Proactive Call-State Auto-Record Pill (appears automatically on active phone calls).
 */
class OverlayMascotService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private lateinit var config: AagnaConfig
    private val costTracker = CostTracker()
    private val httpClient = OkHttpClient.Builder()
        .addInterceptor(PrivacyEgressInterceptor())
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private lateinit var duplex: DuplexVoiceManager
    private lateinit var audioEngine: VoiceAudioEngine
    private lateinit var stt: SaarasSttClient
    private lateinit var tts: BulbulTtsClient
    private lateinit var expressiveTts: ExpressiveTtsClient
    private lateinit var translateClient: SarvamTranslateClient
    private lateinit var webSearchTool: KeylessWebSearchTool
    private lateinit var summarizer: SarvamRecordingSummarizer
    private lateinit var historyStore: SummaryHistoryStore
    private lateinit var visionEngine: VisionGroundingEngine
    private lateinit var vaultStore: UserVaultStore
    private lateinit var routineEngine: RoutineEngine
    private lateinit var deviceControls: DeviceControlTools
    private lateinit var clipboardDetector: ClipboardDetector
    private lateinit var callAutoPill: CallStateAutoPill
    private lateinit var memoryStore: EpisodicMemoryStore
    private lateinit var knowsMeGraph: KnowsMeGraphStore
    private lateinit var memoryDistiller: BackgroundMemoryDistiller
    private lateinit var pocketGuard: PocketModeGuard
    private lateinit var wakeWordEngine: AagnaWakeWordEngine
    private lateinit var commitmentStore: CommitmentStore
    private lateinit var personalBrain: PersonalBrainEngine
    private lateinit var screenCopilot: ScreenCopilotEngine
    private lateinit var agentLoop: AgentLoopEngine

    private var activeRecorder: PcmWavRecorder? = null
    private var activeRecordingFile: File? = null
    private var activeRecordingLabel: String = "Voice Note"

    private var rootView: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var useBlurBehind = false
    private var savedTabY = 0
    private var isKeyboardMode = false

    private lateinit var tabMascot: MascotCanvasView
    private lateinit var heroMascot: MascotCanvasView
    private lateinit var pillMascot: MascotCanvasView

    private var collapsedTab: LinearLayout? = null
    private var expandedDrawer: LinearLayout? = null
    private var dynamicPill: LinearLayout? = null
    private var dynamicPillText: TextView? = null
    private var pillPauseBtn: Button? = null
    private var statusBadge: TextView? = null
    private var keyboardToggleBtn: Button? = null
    private var keyboardRow: LinearLayout? = null
    private var commandInput: EditText? = null
    private var captionView: TextView? = null
    private var stepFeedView: TextView? = null
    private var clipboardScroll: HorizontalScrollView? = null
    private var clipboardRow: LinearLayout? = null
    private var memoryScroll: HorizontalScrollView? = null
    private var memoryRow: LinearLayout? = null
    private var recordBtn: Button? = null
    private var telemetryView: TextView? = null
    private var safetyBox: LinearLayout? = null
    private var safetyTitleView: TextView? = null

    private var isListening = false
    @Volatile private var activeLang: String = "te-IN"

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        config = AagnaConfig(this)
        activeLang = config.defaultLang
        translateClient = SarvamTranslateClient(httpClient)
        webSearchTool = KeylessWebSearchTool(httpClient)
        summarizer = SarvamRecordingSummarizer(httpClient)
        historyStore = SummaryHistoryStore(this)
        visionEngine = VisionGroundingEngine(httpClient)
        vaultStore = UserVaultStore(this)
        routineEngine = RoutineEngine(this, vaultStore)
        deviceControls = DeviceControlTools(this)
        clipboardDetector = ClipboardDetector(this)
        memoryStore = EpisodicMemoryStore(this)
        knowsMeGraph = KnowsMeGraphStore(this)
        commitmentStore = CommitmentStore(this)
        personalBrain = PersonalBrainEngine(httpClient, memoryStore, commitmentStore, knowsMeGraph)
        memoryDistiller = BackgroundMemoryDistiller(
            httpClient = httpClient,
            graphStore = knowsMeGraph,
            apiKeyProvider = { config.sarvamApiKey },
            isIncognitoProvider = { config.incognitoMode }
        )
        memoryDistiller.start(scope)
        pocketGuard = PocketModeGuard(
            context = this,
            allowWhenScreenOff = { !config.pocketModeGuardEnabled },
            onBlockedStateChanged = { blocked, reason ->
                if (::wakeWordEngine.isInitialized) wakeWordEngine.onPocketStateChanged(blocked, reason)
            }
        )
        wakeWordEngine = AagnaWakeWordEngine(
            context = this,
            pocketGuard = pocketGuard,
            onWakeDetected = { trailingCmd ->
                scope.launch {
                    rootView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (trailingCmd.isNotBlank()) {
                        expandDrawer(autoListen = false)
                        startGoal(trailingCmd, activeLang)
                    } else {
                        expandDrawer(autoListen = true)
                    }
                }
            }
        )
        if (config.wakeWordEnabled) wakeWordEngine.setEnabled(true)
        screenCopilot = ScreenCopilotEngine(httpClient)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        useBlurBehind = LiquidGlassTokens.isCrossWindowBlurAvailable(wm)

        duplex = DuplexVoiceManager(
            onFlushAudio = { audioEngine.flushPlayback() },
            onCloseTtsWs = { tts.closeActive() },
            onStateChange = { st -> scope.launch { syncMascotState(st) } }
        )
        tts = BulbulTtsClient(httpClient, duplex.wsStagger)
        expressiveTts = ExpressiveTtsClient(httpClient, tts)
        audioEngine = VoiceAudioEngine(
            onPcmChunk = { bytes -> stt.sendPcmChunk(bytes) },
            onRmsLevel = { rms ->
                scope.launch {
                    tabMascot.rmsLevel = rms
                    heroMascot.rmsLevel = rms
                    pillMascot.rmsLevel = rms
                }
            },
            context = this
        )
        stt = SaarasSttClient(
            httpClient = httpClient,
            wsStagger = duplex.wsStagger,
            onSpeechStart = {
                if (duplex.state == DuplexState.SPEAKING && !audioEngine.isSpeakingOrCooldown) {
                    duplex.triggerBargeIn()
                }
            },
            onTranscript = { text, isFinal, lang ->
                scope.launch {
                    val detected = VerifiedSpeakers.resolveDetectedLang(text, lang, activeLang)
                    activeLang = detected
                    refreshStatusBadge(duplex.state)
                    captionView?.text = text
                    dynamicPillText?.text = text.take(28)
                    if (isFinal) {
                        rootView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        if (agentLoop.pendingHold != null) {
                            handleVoiceConfirmation(text, detected)
                        } else {
                            startGoal(text, detected)
                        }
                    }
                }
            },
            onSessionEnd = { dur, lat ->
                costTracker.recordStt(dur, lat)
                refreshTelemetry()
            },
            onError = { err ->
                scope.launch {
                    isListening = false
                    audioEngine.stopRecording()
                    duplex.setState(DuplexState.IDLE)
                    captionView?.text = err
                }
            }
        )
        agentLoop = AgentLoopEngine(
            context = this,
            config = config,
            costTracker = costTracker,
            planner = SarvamPlannerClient(httpClient),
            buddy = SarvamBuddyClient(httpClient),
            safetyGate = PrismSafetyGate(httpClient),
            webSearchTool = webSearchTool,
            summarizer = summarizer,
            historyStore = historyStore,
            visionEngine = visionEngine,
            vaultStore = vaultStore,
            memoryStore = memoryStore,
            commitmentStore = commitmentStore,
            routineEngine = routineEngine,
            deviceControls = deviceControls,
            onStatus = { msg ->
                scope.launch {
                    captionView?.text = msg
                    dynamicPillText?.text = msg.take(30)
                }
            },
            onStepUpdate = { stepNum, maxSteps, completed, active ->
                scope.launch {
                    renderStepFeed(completed, active)
                    val prefix = if (stepNum > 0) "Step $stepNum/$maxSteps · " else ""
                    dynamicPillText?.text = "$prefix$active".take(34)
                }
            },
            onMemoryUpdate = { facts ->
                scope.launch { renderMemoryChips(facts) }
            },
            onRecordCommand = { act, label ->
                scope.launch {
                    if (act == "stop") stopRecordingAndSummarize()
                    else startLocalRecording(label)
                }
            },
            onSpeak = { txt, expressive -> speakText(txt, expressive) },
            onSafetyHold = { hold -> scope.launch { showSafetyHold(hold) } },
            onHandoff = { reason ->
                scope.launch {
                    duplex.setState(DuplexState.HANDOFF)
                    captionView?.text = reason
                    expandDrawer(autoListen = false)
                }
            },
            onTelemetry = { refreshTelemetry() }
        )

        callAutoPill = CallStateAutoPill(
            context = this,
            onStartSpeakerCallRecording = { startLocalRecording("Phone Call (Speaker)") },
            onStopCallRecording = { stopRecordingAndSummarize() }
        )
        callAutoPill.startMonitoring()

        mountOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_WAKE_LISTEN) {
            expandDrawer(autoListen = true)
            return START_STICKY
        }
        val quickGoal = intent?.getStringExtra(EXTRA_RUN_GOAL)?.trim()
        if (!quickGoal.isNullOrEmpty()) {
            val lang = VerifiedSpeakers.resolveDetectedLang(quickGoal, "", activeLang)
            activeLang = lang
            startGoal(quickGoal, lang)
        }
        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "aagna_voice_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Aagna Voice OS", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Aagna Personal AI OS v5.0")
            .setContentText("Companion Brain, Memory, Smart Reply & Full OS Control active")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (hasMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMic) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else 0

        ServiceCompat.startForeground(this, 101, notif, fgsType)
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun glassBg(
        radiusDp: Int,
        tintRim: Int = LiquidGlassTokens.SPECULAR_TOP,
        isPill: Boolean = false
    ): LiquidGlassDrawable {
        val fill = when {
            isPill -> LiquidGlassTokens.GLASS_FILL_PILL
            useBlurBehind -> LiquidGlassTokens.GLASS_FILL_BLUR_ON
            else -> LiquidGlassTokens.GLASS_FILL_FALLBACK
        }
        return LiquidGlassDrawable(
            cornerRadiusPx = dp(radiusDp).toFloat(),
            fillColor = fill,
            tintRimColor = tintRim,
            strokeWidthPx = dp(1).toFloat().coerceAtLeast(1.5f),
            enableNoiseGrain = !useBlurBehind
        )
    }

    private fun pillBtnDrawable(fillHex: String, strokeHex: String = "#38FFFFFF"): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(99).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(1, Color.parseColor(strokeHex))
        }

    private fun mountOverlay() {
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            y = 0
        }
        LiquidGlassTokens.applyCrossWindowBlur(wm, lp, dp(22))
        params = lp

        val container = FrameLayout(this).apply {
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_OUTSIDE && isKeyboardMode) {
                    setOverlayFocusable(false)
                }
                false
            }
        }
        tabMascot = MascotCanvasView(this)
        heroMascot = MascotCanvasView(this)
        pillMascot = MascotCanvasView(this)

        // 1. Docked Right-Edge Liquid Glass Tab (56dp x 82dp)
        val tab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = glassBg(28, LiquidGlassTokens.ACCENT_CORE)
            elevation = dp(16).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(82))
            addView(tabMascot, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        attachDragAndTap(tab)
        collapsedTab = tab

        // 2. Slim Dynamic Top Pill while executing (Step Counter + Pause + Stop)
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = glassBg(24, LiquidGlassTokens.ACCENT_CORE, isPill = true)
            elevation = dp(18).toFloat()
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = FrameLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(46))
        }
        pill.addView(pillMascot, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) })
        dynamicPillText = TextView(this).apply {
            text = "Aagna OS"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            maxLines = 1
            setOnClickListener { expandDrawer(autoListen = false) }
        }
        pill.addView(dynamicPillText)

        pillPauseBtn = Button(this).apply {
            text = "Pause"
            isAllCaps = false
            textSize = 11f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.STATUS_WARN)
            setPadding(dp(8), 0, dp(8), 0)
            background = pillBtnDrawable("#24FBBF24", "#55FBBF24")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)
            ).apply { marginStart = dp(8) }
            setOnClickListener { togglePause() }
        }
        pill.addView(pillPauseBtn)

        val pillStopBtn = Button(this).apply {
            text = "Stop"
            isAllCaps = false
            textSize = 11f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.STATUS_DANGER)
            setPadding(dp(8), 0, dp(8), 0)
            background = pillBtnDrawable("#28FF5470", "#55FF5470")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)
            ).apply { marginStart = dp(6) }
            setOnClickListener {
                stopAll()
                expandDrawer(autoListen = false)
            }
        }
        pill.addView(pillStopBtn)
        dynamicPill = pill

        // 3. Expanded Liquid Glass Universal Command Capsule
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            background = glassBg(32, LiquidGlassTokens.SPECULAR_TOP)
            elevation = dp(24).toFloat()
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = FrameLayout.LayoutParams(dp(306), WindowManager.LayoutParams.WRAP_CONTENT)
        }

        // Top bar: live status pill + Type toggle + Close
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        statusBadge = TextView(this).apply {
            text = "●  Listening"
            setTextColor(LiquidGlassTokens.STATUS_OK)
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillBtnDrawable("#2234D399", "#4434D399")
        }
        val spacer = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        keyboardToggleBtn = Button(this).apply {
            text = "Type"
            isAllCaps = false
            textSize = 11.5f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.ACCENT_CORE)
            setPadding(dp(10), 0, dp(10), 0)
            background = pillBtnDrawable("#1E5AC8FA", "#445AC8FA")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
            ).apply { marginEnd = dp(4) }
            setOnClickListener { setOverlayFocusable(!isKeyboardMode) }
        }
        val closeBtn = Button(this).apply {
            text = "×"
            textSize = 20f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener { collapseDrawer() }
        }
        topBar.addView(statusBadge)
        topBar.addView(spacer)
        topBar.addView(keyboardToggleBtn)
        topBar.addView(closeBtn)
        drawer.addView(topBar)

        heroMascot.layoutParams = LinearLayout.LayoutParams(dp(92), dp(92)).apply {
            topMargin = dp(4)
            bottomMargin = dp(2)
        }
        heroMascot.setOnClickListener { toggleListening() }
        drawer.addView(heroMascot)

        // Optional Keyboard Input Row
        keyboardRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        commandInput = EditText(this).apply {
            hint = "Type any task or paste URL..."
            setHintTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 13.5f
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = pillBtnDrawable("#22FFFFFF", "#555AC8FA")
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitTypedCommand()
                    true
                } else false
            }
        }
        val sendCmdBtn = Button(this).apply {
            text = "Go"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            setTextColor(Color.WHITE)
            background = pillBtnDrawable("#5AC8FA", "#00000000")
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(36)).apply { marginStart = dp(6) }
            setOnClickListener { submitTypedCommand() }
        }
        keyboardRow?.addView(commandInput)
        keyboardRow?.addView(sendCmdBtn)
        drawer.addView(keyboardRow)

        // Airy live caption
        captionView = TextView(this).apply {
            text = "Ask me to do anything on your phone"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 14.5f
            gravity = Gravity.CENTER
            lineHeight = dp(20)
            setPadding(dp(4), dp(2), dp(4), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        drawer.addView(captionView)

        // v4.0 Smart Clipboard Contextual Action Chips
        clipboardRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        clipboardScroll = HorizontalScrollView(this).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(clipboardRow)
        }
        drawer.addView(clipboardScroll)

        // Working Memory Chips Strip
        memoryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        memoryScroll = HorizontalScrollView(this).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(memoryRow)
        }
        drawer.addView(memoryScroll)

        // Live Step-by-Step Action Feed
        stepFeedView = TextView(this).apply {
            visibility = View.GONE
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 11.5f
            lineHeight = dp(16)
            fontFeatureSettings = "tnum"
            background = pillBtnDrawable("#1AFFFFFF", "#26FFFFFF")
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        drawer.addView(stepFeedView)

        // Apple HIG Destructive Safety Gate: Hold card
        safetyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = LiquidGlassDrawable(
                cornerRadiusPx = dp(20).toFloat(),
                fillColor = 0x38FF5470,
                tintRimColor = LiquidGlassTokens.STATUS_DANGER,
                strokeWidthPx = dp(1).toFloat().coerceAtLeast(1.5f),
                enableNoiseGrain = false
            )
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        safetyTitleView = TextView(this).apply {
            setTextColor(0xFFFFD1D9.toInt())
            textSize = 12.5f
            gravity = Gravity.CENTER
            lineHeight = dp(17)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        safetyBox?.addView(safetyTitleView)

        val confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val cancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            stateListAnimator = null
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = pillBtnDrawable("#E11D48", "#00000000")
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                agentLoop.pendingHold = null
        personalBrain.clearSession()
                safetyBox?.visibility = View.GONE
                duplex.setState(DuplexState.IDLE)
                captionView?.text = LocalizedCopy.cancelled(activeLang)
            }
        }
        val confirmBtn = Button(this).apply {
            text = "Confirm"
            isAllCaps = false
            stateListAnimator = null
            setTextColor(0xFF06281E.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = pillBtnDrawable("#34D399", "#00000000")
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(6) }
            setOnClickListener {
                safetyBox?.visibility = View.GONE
                scope.launch { agentLoop.confirmAndExecutePending() }
            }
        }
        confirmRow.addView(cancelBtn)
        confirmRow.addView(confirmBtn)
        safetyBox?.addView(confirmRow)
        drawer.addView(safetyBox)

        // 4-Pill Quick Floating Utility Dock: Explain | Record | Translate | Stop
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        actionsRow.addView(makeGlassPill("Explain", LiquidGlassTokens.ACCENT_CORE) { explainCurrentScreen() })
        recordBtn = makeGlassPill("Record", LiquidGlassTokens.STATUS_WARN) { toggleLocalRecording() }
        actionsRow.addView(recordBtn)
        actionsRow.addView(makeGlassPill("Reply", LiquidGlassTokens.STATUS_OK) { runScreenCopilot("Suggest 3 natural replies for this conversation.") })
        actionsRow.addView(makeGlassPill("Stop", LiquidGlassTokens.STATUS_DANGER) { stopAll() })
        drawer.addView(actionsRow)

        telemetryView = TextView(this).apply {
            text = "0ms · ₹0.0000"
            setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
            textSize = 10.5f
            fontFeatureSettings = "tnum"
            setPadding(0, dp(10), 0, 0)
        }
        drawer.addView(telemetryView)

        expandedDrawer = drawer
        container.addView(tab)
        container.addView(pill)
        container.addView(drawer)
        rootView = container
        wm.addView(container, lp)
    }

    private fun refreshClipboardChips() {
        val chips = clipboardDetector.inspectNow()
        renderClipboardChips(chips)
    }

    private fun renderClipboardChips(chips: List<ClipboardActionChip>) {
        val row = clipboardRow ?: return
        row.removeAllViews()
        if (chips.isEmpty()) {
            clipboardScroll?.visibility = View.GONE
            return
        }
        for (chip in chips) {
            val btn = Button(this).apply {
                text = chip.label
                isAllCaps = false
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                stateListAnimator = null
                setTextColor(LiquidGlassTokens.STATUS_OK)
                setPadding(dp(12), 0, dp(12), 0)
                background = pillBtnDrawable("#2234D399", "#5534D399")
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    clipboardScroll?.visibility = View.GONE
                    startGoal(chip.promptToRun, activeLang)
                }
            }
            row.addView(btn)
        }
        clipboardScroll?.visibility = View.VISIBLE
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        if (isKeyboardMode == focusable) return
        isKeyboardMode = focusable
        val lp = params ?: return
        val rv = rootView ?: return
        val input = commandInput ?: return

        if (focusable) {
            stopListeningOnly()
            lp.flags = lp.flags and (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM).inv()
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            keyboardRow?.visibility = View.VISIBLE
            keyboardToggleBtn?.text = "Mic"
        } else {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            keyboardRow?.visibility = View.GONE
            keyboardToggleBtn?.text = "Type"
        }

        try { wm.updateViewLayout(rv, lp) } catch (_: Exception) {}

        if (focusable) {
            input.isFocusable = true
            input.isFocusableInTouchMode = true
            input.requestFocus()
            input.postDelayed({
                refreshClipboardChips()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }, 60L)
        }
    }

    private fun submitTypedCommand() {
        val text = commandInput?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        commandInput?.setText("")
        setOverlayFocusable(false)
        val lang = VerifiedSpeakers.resolveDetectedLang(text, "", activeLang)
        activeLang = lang
        startGoal(text, lang)
    }

    private fun togglePause() {
        agentLoop.isPaused = !agentLoop.isPaused
        pillPauseBtn?.text = if (agentLoop.isPaused) "Resume" else "Pause"
        dynamicPillText?.text = if (agentLoop.isPaused) "Paused · Take over screen" else "Resuming..."
    }

    private fun toggleLocalRecording() {
        if (activeRecorder?.isRecording == true) {
            stopRecordingAndSummarize()
        } else {
            startLocalRecording("Voice / Call Note")
        }
    }

    private fun startLocalRecording(label: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            captionView?.text = "Grant Microphone permission in Aagna app first"
            return
        }
        stopListeningOnly()
        val file = File(filesDir, "recordings/rec_${System.currentTimeMillis()}.wav")
        val rec = PcmWavRecorder(file)
        val ok = rec.start(useVoiceRecognition = true) { silenced ->
            if (silenced) {
                scope.launch { captionView?.text = "Audio silenced by call — turn on Speakerphone" }
            }
        }
        if (ok) {
            activeRecorder = rec
            activeRecordingFile = file
            activeRecordingLabel = label
            recordBtn?.text = "End Rec"
            recordBtn?.setTextColor(LiquidGlassTokens.STATUS_DANGER)
            captionView?.text = "Recording $label... Tap End Rec to transcribe & summarize"
        } else {
            captionView?.text = "Could not start recorder"
        }
    }

    private fun stopRecordingAndSummarize() {
        val rec = activeRecorder ?: return
        val file = activeRecordingFile ?: return
        val label = activeRecordingLabel
        activeRecorder = null
        val durationSec = rec.stop()
        recordBtn?.text = "Record"
        recordBtn?.setTextColor(LiquidGlassTokens.STATUS_WARN)

        if (durationSec <= 0 || !file.exists()) {
            captionView?.text = "Recording too short"
            return
        }
        captionView?.text = "Transcribing ${durationSec}s with Sarvam AI..."
        duplex.setState(DuplexState.THINKING)
        scope.launch {
            val transcript = summarizer.transcribeWav(config.sarvamApiKey, file, cacheDir)
            if (transcript.isBlank()) {
                captionView?.text = "No speech detected in recording"
                duplex.setState(DuplexState.IDLE)
                return@launch
            }
            captionView?.text = "Summarizing transcript..."
            val (spoken, detailed) = summarizer.summarizeText(
                config.sarvamApiKey,
                transcript,
                "Summarize this recording with TL;DR, Key Points, Action Items, and Dates/Amounts.",
                activeLang
            )
            commitmentStore.ingestActionItemsFromSummary(detailed, source = "Call/Note")
            historyStore.add(
                SummaryEntry(
                    kind = "Recording",
                    title = "$label (${durationSec}s)",
                    body = "$detailed\n\nTranscript:\n$transcript",
                    spokenSummary = spoken,
                    durationSec = durationSec
                )
            )
            captionView?.text = spoken
            callAutoPill.showPostCallMagicActions(detailed)
            duplex.nextTurnId()
            speakText(spoken, expressive = true)
        }
    }

    private fun explainCurrentScreen() {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            captionView?.text = "Enable Accessibility in Settings first"
            return
        }
        captionView?.text = "Reading & explaining screen..."
        duplex.setState(DuplexState.THINKING)
        duplex.nextTurnId()
        scope.launch {
            val corpus = a11y.captureMultiScreenCorpus(maxScreens = 4)
            if (corpus.isBlank()) {
                captionView?.text = "Nothing readable on this screen"
                duplex.setState(DuplexState.IDLE)
                return@launch
            }
            val (spoken, detailed) = summarizer.summarizeText(
                config.sarvamApiKey,
                corpus,
                "Explain and summarize what is on this screen clearly.",
                activeLang
            )
            historyStore.add(SummaryEntry(kind = "Screen", title = "Screen Explanation", body = detailed, spokenSummary = spoken))
            captionView?.text = spoken
            speakText(spoken, expressive = true)
        }
    }

    private fun renderMemoryChips(facts: Map<String, String>) {
        val row = memoryRow ?: return
        row.removeAllViews()
        if (facts.isEmpty()) {
            memoryScroll?.visibility = View.GONE
            return
        }
        facts.forEach { (k, v) ->
            val chip = TextView(this).apply {
                text = "$k: $v"
                setTextColor(LiquidGlassTokens.ACCENT_CORE)
                textSize = 11f
                fontFeatureSettings = "tnum"
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = pillBtnDrawable("#225AC8FA", "#445AC8FA")
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            }
            row.addView(chip)
        }
        memoryScroll?.visibility = View.VISIBLE
    }

    private fun makeGlassPill(label: String, textColor: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            setTextColor(textColor)
            setPadding(dp(3), 0, dp(3), 0)
            background = pillBtnDrawable("#1EFFFFFF", "#33FFFFFF")
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            }
            setOnClickListener {
                rootView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }

    private fun renderStepFeed(completed: List<String>, active: String) {
        val lines = mutableListOf<String>()
        completed.takeLast(3).forEach { lines.add("✓  $it") }
        if (active.isNotBlank()) lines.add("▸  $active")
        if (lines.isEmpty()) {
            stepFeedView?.visibility = View.GONE
        } else {
            stepFeedView?.text = lines.joinToString("\n")
            stepFeedView?.visibility = View.VISIBLE
        }
    }

    private fun attachDragAndTap(view: View) {
        var initialY = 0
        var initialTouchY = 0f
        var moved = false
        view.setOnTouchListener { v, ev ->
            val lp = params ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = lp.y
                    initialTouchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (ev.rawY - initialTouchY).toInt()
                    if (kotlin.math.abs(dy) > dp(8)) moved = true
                    lp.y = initialY + dy
                    savedTabY = lp.y
                    try { wm.updateViewLayout(rootView, lp) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expandDrawer(autoListen = true)
                    } else {
                        v.scaleX = 0.94f
                        v.scaleY = 1.06f
                        SpringAnimation(v, DynamicAnimation.SCALE_X, 1f).apply {
                            spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                            spring.dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
                            start()
                        }
                        SpringAnimation(v, DynamicAnimation.SCALE_Y, 1f).apply {
                            spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                            spring.dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
                            start()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun updateWindowAnchor(gravity: Int, yOffset: Int, blurDp: Int) {
        val lp = params ?: return
        val rv = rootView ?: return
        lp.gravity = gravity
        lp.y = yOffset
        LiquidGlassTokens.applyCrossWindowBlur(wm, lp, dp(blurDp))
        try { wm.updateViewLayout(rv, lp) } catch (_: Exception) {}
    }

    private fun syncMascotState(st: DuplexState) {
        if (::wakeWordEngine.isInitialized && config.wakeWordEnabled) {
            wakeWordEngine.setPausedForConversation(st != DuplexState.IDLE)
        }
        tabMascot.state = st
        heroMascot.state = st
        pillMascot.state = st
        refreshStatusBadge(st)
    }

    private fun refreshStatusBadge(st: DuplexState) {
        val langName = LocalizedCopy.langDisplayName(activeLang)
        val (label, colorInt) = when (st) {
            DuplexState.LISTENING -> "●  Listening · $langName" to LiquidGlassTokens.STATUS_OK
            DuplexState.THINKING -> "●  Working · $langName" to LiquidGlassTokens.ACCENT_CORE
            DuplexState.SPEAKING -> "●  Speaking · $langName" to LiquidGlassTokens.ACCENT_VIOLET
            DuplexState.BARGE_IN -> "●  Listening" to LiquidGlassTokens.STATUS_WARN
            DuplexState.SAFETY_HOLD -> "●  Confirm Action" to LiquidGlassTokens.STATUS_DANGER
            DuplexState.HANDOFF -> "●  Your Turn" to LiquidGlassTokens.STATUS_WARN
            DuplexState.IDLE -> "●  Tap Orb" to LiquidGlassTokens.TEXT_SECONDARY
        }
        statusBadge?.text = label
        statusBadge?.setTextColor(colorInt)
    }

    private fun expandDrawer(autoListen: Boolean) {
        collapsedTab?.visibility = View.GONE
        dynamicPill?.visibility = View.GONE
        expandedDrawer?.visibility = View.VISIBLE
        updateWindowAnchor(Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL, 0, blurDp = 28)
        expandedDrawer?.let { v ->
            v.scaleX = 0.92f
            v.scaleY = 0.92f
            SpringAnimation(v, DynamicAnimation.SCALE_X, 1f).apply {
                spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                start()
            }
            SpringAnimation(v, DynamicAnimation.SCALE_Y, 1f).apply {
                spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                start()
            }
        }
        rootView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        refreshClipboardChips()
        if (autoListen && !isListening) startListening()
    }

    private fun collapseDrawer() {
        setOverlayFocusable(false)
        stopListeningOnly()
        expandedDrawer?.visibility = View.GONE
        dynamicPill?.visibility = View.GONE
        collapsedTab?.visibility = View.VISIBLE
        updateWindowAnchor(Gravity.END or Gravity.CENTER_VERTICAL, savedTabY, blurDp = 18)
    }

    private fun showDynamicPill(initialText: String) {
        setOverlayFocusable(false)
        collapsedTab?.visibility = View.GONE
        expandedDrawer?.visibility = View.GONE
        dynamicPillText?.text = initialText.take(30)
        pillPauseBtn?.text = "Pause"
        dynamicPill?.visibility = View.VISIBLE
        updateWindowAnchor(Gravity.TOP or Gravity.CENTER_HORIZONTAL, dp(42), blurDp = 20)
    }

    private fun toggleListening() {
        if (isKeyboardMode) setOverlayFocusable(false)
        if (isListening) {
            stopListeningOnly()
            stt.finishUtterance()
            duplex.setState(DuplexState.THINKING)
        } else {
            startListening()
        }
    }

    private fun startListening() {
        duplex.triggerBargeIn()
        isListening = true
        duplex.setState(DuplexState.LISTENING)
        captionView?.text = "Go ahead, I'm listening"
        stepFeedView?.visibility = View.GONE
        scope.launch {
            if (config.sarvamApiKey.isBlank()) {
                captionView?.text = "Add Sarvam API key in Aagna app"
                isListening = false
                return@launch
            }
            stt.connect(config.sarvamApiKey, scope, knowsMeGraph.extractDynamicKeyterms())
            audioEngine.startRecording(scope)
        }
    }

    private fun stopListeningOnly() {
        isListening = false
        audioEngine.stopRecording()
    }

    private fun stopAll() {
        setOverlayFocusable(false)
        rootView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        stopListeningOnly()
        stt.close()
        agentLoop.isPaused = false
        agentLoop.pendingHold = null
        safetyBox?.visibility = View.GONE
        stepFeedView?.visibility = View.GONE
        memoryScroll?.visibility = View.GONE
        clipboardScroll?.visibility = View.GONE
        duplex.triggerBargeIn()
        duplex.setState(DuplexState.IDLE)
        dynamicPill?.visibility = View.GONE
        captionView?.text = LocalizedCopy.cancelled(activeLang)
    }

    private fun startGoal(goal: String, langCode: String) {
        stopListeningOnly()
        stt.close()
        val tid = duplex.nextTurnId()
        duplex.setState(DuplexState.THINKING)

        when (personalBrain.classifyIntent(goal)) {
            IntentMode.CONVERSATION -> {
                expandDrawer(autoListen = false)
                captionView?.text = "Thinking..."
                scope.launch {
                    val persona = AssistantPersona.fromKey(config.personaMode)
                    var streamedAny = false
                    audioEngine.prepareForSweetPlayback()
                    val reply = personalBrain.converse(
                        apiKey = config.sarvamApiKey,
                        utterance = goal,
                        langCode = langCode,
                        persona = persona,
                        userName = config.userDisplayName,
                        personalVaultCtx = vaultStore.getSnapshot().toPlannerContextString(),
                        unreadNotifSummary = AagnaNotificationListener.formatDigestForSpeech(),
                        incognitoMode = config.incognitoMode,
                        onSentenceReady = { sentence ->
                            if (duplex.isCurrentTurn(tid)) {
                                streamedAny = true
                                duplex.setState(DuplexState.SPEAKING)
                                scope.launch { captionView?.text = sentence }
                                tts.synthesizeStream(
                                    apiKey = config.sarvamApiKey,
                                    text = sentence,
                                    langCode = langCode,
                                    speaker = config.resolveSpeaker(langCode),
                                    turnId = tid,
                                    isCurrentTurn = duplex::isCurrentTurn,
                                    onAudioChunk = { audioEngine.writePcm16(it) },
                                    preset = config.voiceWarmthPreset
                                )
                            }
                        }
                    )
                    if (!duplex.isCurrentTurn(tid)) return@launch
                    val chips = linkedMapOf<String, String>()
                    reply.rememberedFact?.let { chips["Remembered"] = it.take(36) }
                    reply.addedCommitment?.let { chips["Added To-Do"] = it.take(36) }
                    if (config.incognitoMode) chips["Private"] = "Memory paused"
                    if (chips.isNotEmpty()) renderMemoryChips(chips)
                    memoryDistiller.submitTurn(goal, reply.spokenReply)
                    captionView?.text = reply.spokenReply
                    if (streamedAny) {
                        audioEngine.finishPlaybackUtterance()
                        if (duplex.isCurrentTurn(tid) && duplex.state == DuplexState.SPEAKING) {
                            duplex.setState(DuplexState.IDLE)
                        }
                    } else {
                        speakText(reply.spokenReply, expressive = true, paceOverride = reply.mood.paceMultiplier)
                    }
                    if (duplex.isCurrentTurn(tid) && config.handsFreeContinuous && reply.shouldContinueListening && expandedDrawer?.visibility == View.VISIBLE) {
                        delay(350L)
                        if (duplex.isCurrentTurn(tid) && !isListening && !isKeyboardMode) {
                            startListening()
                        }
                    }
                }
            }
            IntentMode.SCREEN_COPILOT -> {
                runScreenCopilot(goal)
            }
            IntentMode.OS_ACTION -> {
                showDynamicPill(goal)
                scope.launch {
                    agentLoop.runGoal(scope, goal, langCode, tid, duplex::isCurrentTurn)
                }
            }
        }
    }

    private fun runScreenCopilot(question: String) {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            captionView?.text = "Enable Accessibility in Settings first"
            return
        }
        expandDrawer(autoListen = false)
        captionView?.text = "Reading screen context..."
        duplex.setState(DuplexState.THINKING)
        val tid = duplex.nextTurnId()
        scope.launch {
            val corpus = a11y.captureMultiScreenCorpus(maxScreens = 2)
                .ifBlank { AagnaNotificationListener.formatDigestForSpeech() }
            if (corpus.isBlank()) {
                captionView?.text = "No readable screen or chat found"
                duplex.setState(DuplexState.IDLE)
                return@launch
            }
            val advice = screenCopilot.adviseOrDraftReplies(
                apiKey = config.sarvamApiKey,
                screenCorpus = corpus,
                userQuestion = question,
                langCode = activeLang,
                persona = AssistantPersona.fromKey(config.personaMode),
                personalContext = vaultStore.getSnapshot().toPlannerContextString()
            )
            if (!duplex.isCurrentTurn(tid)) return@launch
            captionView?.text = advice.spokenAnswer
            if (advice.replies.isNotEmpty()) {
                renderSmartReplyChips(advice.replies)
            }
            speakText(advice.spokenAnswer, expressive = true)
        }
    }

    private fun renderSmartReplyChips(replies: List<SmartReplyOption>) {
        val row = clipboardRow ?: return
        row.removeAllViews()
        for (opt in replies) {
            val btn = Button(this).apply {
                text = "${opt.tone}: ${opt.text.take(26)}"
                isAllCaps = false
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                stateListAnimator = null
                setTextColor(LiquidGlassTokens.ACCENT_CORE)
                setPadding(dp(12), 0, dp(12), 0)
                background = pillBtnDrawable("#225AC8FA", "#555AC8FA")
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    clipboardScroll?.visibility = View.GONE
                    scope.launch {
                        val a11y = AagnaAccessibilityService.instance
                        val typed = a11y?.typeText(opt.text, submit = false) == true
                        captionView?.text = if (typed) "Drafted reply — tap Send when ready" else "Copied reply to clipboard"
                        if (!typed) {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("Aagna Reply", opt.text))
                        }
                    }
                }
            }
            row.addView(btn)
        }
        clipboardScroll?.visibility = View.VISIBLE
    }

    private fun translateScreenAloud() {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            captionView?.text = "Enable Accessibility in Settings first"
            return
        }
        val screen = a11y.readPrunedScreen()
        val items = screen.nodes
            .map { it.text.trim() }
            .filter { it.length >= 2 && !it.startsWith("[") && !it.startsWith("#") }
            .distinct()
            .take(5)
        if (items.isEmpty()) return
        captionView?.text = "Translating..."
        duplex.nextTurnId()
        scope.launch {
            val translated = translateClient.translate(config.sarvamApiKey, items.joinToString(", "), activeLang)
            speakText(translated, expressive = true)
        }
    }

    private fun handleVoiceConfirmation(utterance: String, langCode: String) {
        val hold = agentLoop.pendingHold ?: return
        scope.launch {
            val outcome = PrismSafetyGate(httpClient).classifyConfirmation(
                config.sarvamApiKey, utterance, hold.action.targetText, langCode
            )
            safetyBox?.visibility = View.GONE
            if (outcome == com.aagna.os.agent.ConfirmOutcome.APPROVE) {
                agentLoop.confirmAndExecutePending()
            } else {
                agentLoop.pendingHold = null
                duplex.setState(DuplexState.IDLE)
                captionView?.text = LocalizedCopy.cancelled(activeLang)
            }
        }
    }

    private fun showSafetyHold(hold: PendingSafetyHold) {
        duplex.setState(DuplexState.SAFETY_HOLD)
        safetyTitleView?.text = String.format(
            Locale.US,
            "SAFETY GATE · %.0f%% risk\n%s",
            hold.verdict.noulScore * 100,
            hold.action.targetText.ifEmpty { hold.action.toolName }
        )
        safetyBox?.visibility = View.VISIBLE
        expandDrawer(autoListen = false)
    }

    private suspend fun speakText(text: String, expressive: Boolean, paceOverride: Double? = null) {
        val clean = DuplexVoiceManager.stripTtsTags(text, stripBrackets = true)
        if (clean.isEmpty()) return
        val tid = duplex.currentTurnId()
        val lang = activeLang
        audioEngine.prepareForSweetPlayback()
        duplex.setState(DuplexState.SPEAKING)
        if (expressive && config.expressiveTtsEnabled) {
            expressiveTts.synthesizeAsync(
                config = config,
                text = clean,
                langCode = lang,
                turnId = tid,
                isCurrentTurn = duplex::isCurrentTurn,
                onAudioChunk = { audioEngine.writePcm16(it) },
                onCaption = { c -> scope.launch { captionView?.text = c } }
            )
        } else {
            val ttfa = tts.synthesizeStream(
                apiKey = config.sarvamApiKey,
                text = clean,
                langCode = lang,
                speaker = config.resolveSpeaker(lang),
                turnId = tid,
                isCurrentTurn = duplex::isCurrentTurn,
                onAudioChunk = { audioEngine.writePcm16(it) },
                onCaption = { c -> scope.launch { captionView?.text = c } },
                preset = config.voiceWarmthPreset,
                paceOverride = paceOverride
            )
            costTracker.recordTts(clean.length.toLong(), ttfa)
            refreshTelemetry()
        }
        audioEngine.finishPlaybackUtterance()
        if (duplex.isCurrentTurn(tid) && duplex.state == DuplexState.SPEAKING) {
            duplex.setState(DuplexState.IDLE)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val rv = rootView ?: return
        val lp = params ?: return
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds
        } else {
            null
        }
        if (bounds != null) {
            lp.y = lp.y.coerceIn(0, (bounds.height() - 160).coerceAtLeast(0))
            try { wm.updateViewLayout(rv, lp) } catch (_: IllegalArgumentException) {}
        }
    }

    private fun refreshTelemetry() {
        val s = costTracker.snapshot()
        scope.launch {
            telemetryView?.text = String.format(
                Locale.US,
                "UI %.0fms · 105b %.0fms · prism %.0fms · %s",
                s.uiTreeMs, s.plannerMs, s.prismMs, s.formatInr()
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        callAutoPill.stopMonitoring()
        if (::wakeWordEngine.isInitialized) wakeWordEngine.release()
        if (::memoryDistiller.isInitialized) memoryDistiller.stop()
        setOverlayFocusable(false)
        activeRecorder?.stop()
        scope.cancel()
        stt.close()
        tts.closeActive()
        audioEngine.release()
        rootView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_RUN_GOAL = "com.aagna.os.EXTRA_RUN_GOAL"
        const val ACTION_WAKE_LISTEN = "com.aagna.os.ACTION_WAKE_LISTEN"
    }
}
