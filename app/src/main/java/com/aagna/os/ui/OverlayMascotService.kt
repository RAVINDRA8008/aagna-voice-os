package com.aagna.os.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.aagna.os.accessibility.AagnaAccessibilityService
import com.aagna.os.agent.AgentLoopEngine
import com.aagna.os.agent.LocalizedCopy
import com.aagna.os.agent.PendingSafetyHold
import com.aagna.os.agent.PrismSafetyGate
import com.aagna.os.agent.SarvamBuddyClient
import com.aagna.os.agent.SarvamPlannerClient
import com.aagna.os.agent.SarvamTranslateClient
import com.aagna.os.config.AagnaConfig
import com.aagna.os.config.CostTracker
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
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Foreground overlay service rendering the Apple HIG Liquid Glass Edge-Sidebar Mascot:
 * - Collapsed: 52dp x 76dp frosted right-edge tab (vertically draggable)
 * - Expanded: 288dp frosted drawer (28dp radius, 1px specular border)
 * - Auto-tucks to a slim top status pill during taps; auto-expands on SAFETY GATE: HOLD
 */
class OverlayMascotService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private lateinit var config: AagnaConfig
    private val costTracker = CostTracker()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private lateinit var duplex: DuplexVoiceManager
    private lateinit var audioEngine: VoiceAudioEngine
    private lateinit var stt: SaarasSttClient
    private lateinit var tts: BulbulTtsClient
    private lateinit var expressiveTts: ExpressiveTtsClient
    private lateinit var agentLoop: AgentLoopEngine

    private var rootView: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private lateinit var mascotView: MascotCanvasView
    private var collapsedTab: LinearLayout? = null
    private var expandedDrawer: LinearLayout? = null
    private var captionView: TextView? = null
    private var telemetryView: TextView? = null
    private var safetyBox: LinearLayout? = null
    private var safetyTitleView: TextView? = null
    private var isExpanded = false
    private var isListening = false
    private var telemetryExpanded = false
    @Volatile private var activeLang: String = "te-IN"
    private lateinit var translateClient: SarvamTranslateClient
    private var langBadge: TextView? = null
    private var dynamicPill: LinearLayout? = null
    private var dynamicPillText: TextView? = null
    private var dynamicMascot: MascotCanvasView? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        config = AagnaConfig(this)
        activeLang = config.defaultLang
        translateClient = SarvamTranslateClient(httpClient)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        duplex = DuplexVoiceManager(
            onFlushAudio = { audioEngine.flushPlayback() },
            onCloseTtsWs = { tts.closeActive() },
            onStateChange = { st ->
                scope.launch {
                    mascotView.state = st
                    dynamicMascot?.state = st
                }
            }
        )
        tts = BulbulTtsClient(httpClient, duplex.wsStagger)
        expressiveTts = ExpressiveTtsClient(httpClient, tts)
        audioEngine = VoiceAudioEngine(
            onPcmChunk = { bytes -> stt.sendPcmChunk(bytes) },
            onRmsLevel = { rms -> scope.launch { mascotView.rmsLevel = rms } }
        )
        stt = SaarasSttClient(
            httpClient = httpClient,
            wsStagger = duplex.wsStagger,
            onSpeechStart = {
                if (duplex.state == DuplexState.SPEAKING) duplex.triggerBargeIn()
            },
            onTranscript = { text, isFinal, lang ->
                scope.launch {
                    val detected = com.aagna.os.config.VerifiedSpeakers.resolveDetectedLang(text, lang, activeLang)
                    activeLang = detected
                    refreshLangBadge()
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
            }
        )
        agentLoop = AgentLoopEngine(
            config = config,
            costTracker = costTracker,
            planner = SarvamPlannerClient(httpClient),
            buddy = SarvamBuddyClient(httpClient),
            safetyGate = PrismSafetyGate(httpClient),
            onStatus = { msg -> scope.launch { captionView?.text = msg } },
            onSpeak = { txt, expressive -> speakText(txt, expressive) },
            onSafetyHold = { hold -> scope.launch { showSafetyHold(hold) } },
            onHandoff = { reason ->
                scope.launch {
                    duplex.setState(DuplexState.HANDOFF)
                    captionView?.text = reason
                    expandDrawer()
                }
            },
            onTelemetry = { refreshTelemetry() }
        )

        mountOverlay()
    }

    private fun startForegroundNotification() {
        val channelId = "aagna_voice_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Aagna Voice OS", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Aagna Voice OS")
            .setContentText("Floating mascot ready over your apps")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        startForeground(101, notif)
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    private fun liquidGlassDrawable(radiusDp: Int, strokeColor: String = "#55FFFFFF"): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor("#C21C1C1E")) // Regular Liquid Glass frosted dark fill
            setStroke(dp(1), Color.parseColor(strokeColor))
        }

    private fun mountOverlay() {
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            y = 0
        }
        params = lp

        val container = FrameLayout(this)
        mascotView = MascotCanvasView(this)

        // Collapsed Edge Tab: 52dp x 76dp
        val tab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = liquidGlassDrawable(26, "#70FFFFFF")
            layoutParams = FrameLayout.LayoutParams(dp(54), dp(78))
            elevation = dp(12).toFloat()
            addView(mascotView, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        attachDragAndTap(tab)
        collapsedTab = tab

        // Expanded Drawer: 300dp wide, 28dp concentric radius, elevated frosted Liquid Glass
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = liquidGlassDrawable(28, "#66FFFFFF")
            elevation = dp(20).toFloat()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = FrameLayout.LayoutParams(dp(300), WindowManager.LayoutParams.WRAP_CONTENT)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Aagna"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f)
        }
        langBadge = TextView(this).apply {
            text = "Auto"
            setTextColor(Color.parseColor("#32D74B"))
            textSize = 11f
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#2432D74B"))
            }
        }
        val closeBtn = Button(this).apply {
            text = "Done"
            isAllCaps = false
            setTextColor(Color.parseColor("#3F9EFF"))
            textSize = 14f
            stateListAnimator = null
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = dp(44)
            minHeight = dp(40)
            setOnClickListener { collapseDrawer() }
        }
        header.addView(title)
        header.addView(langBadge)
        header.addView(closeBtn)
        drawer.addView(header)

        // One-tap Quick App launchers inside the floating drawer
        val appRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(8))
        }
        listOf(
            "Swiggy" to "in.swiggy.android",
            "WhatsApp" to "com.whatsapp",
            "Uber" to "com.ubercab",
            "Blinkit" to "com.grofers.customerapp"
        ).forEach { (label, pkg) ->
            val chip = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11f
                stateListAnimator = null
                setTextColor(Color.parseColor("#EBEBF5"))
                setPadding(dp(2), 0, dp(2), 0)
                background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(Color.parseColor("#3A3A3C"))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(4) }
                setOnClickListener {
                    val ok = AagnaAccessibilityService.instance?.startApp(pkg) ?: false
                    captionView?.text = if (ok) "Opening $label..." else "Enable Accessibility to launch $label."
                    if (ok) collapseDrawer()
                }
            }
            appRow.addView(chip)
        }
        drawer.addView(appRow)

        captionView = TextView(this).apply {
            text = "Tap Listen to speak in Telugu, Hindi, Tamil, or English."
            setTextColor(Color.parseColor("#EBEBF5"))
            textSize = 14f
            setPadding(0, dp(4), 0, dp(8))
        }
        drawer.addView(captionView)

        // Text command bar (no manual language buttons — auto-detects on Run too)
        val cmdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val cmdInput = EditText(this).apply {
            hint = "Ask Aagna anything..."
            setHintTextColor(Color.parseColor("#80EBEBF5"))
            setTextColor(Color.WHITE)
            textSize = 13f
            setSingleLine(true)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
            setOnFocusChangeListener { _, hasFocus -> setOverlayFocusable(hasFocus) }
            setOnClickListener { setOverlayFocusable(true) }
        }
        val runBtn = Button(this).apply {
            text = "Go"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#FF9F0A"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(40))
            setOnClickListener {
                val txt = cmdInput.text.toString().trim()
                if (txt.isNotEmpty()) {
                    cmdInput.setText("")
                    setOverlayFocusable(false)
                    val detected = com.aagna.os.config.VerifiedSpeakers.resolveDetectedLang(txt, "auto", activeLang)
                    activeLang = detected
                    refreshLangBadge()
                    if (agentLoop.pendingHold != null) {
                        handleVoiceConfirmation(txt, detected)
                    } else {
                        startGoal(txt, detected)
                    }
                }
            }
        }
        cmdRow.addView(cmdInput)
        cmdRow.addView(runBtn)
        drawer.addView(cmdRow)

        // Quick actions row: Read screen + Translate + Stop
        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val readBtn = Button(this).apply {
            text = "Read"
            isAllCaps = false
            textSize = 12f
            stateListAnimator = null
            setTextColor(Color.parseColor("#3F9EFF"))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) }
            setOnClickListener { readScreenAloud() }
        }
        val translateBtn = Button(this).apply {
            text = "Translate"
            isAllCaps = false
            textSize = 12f
            stateListAnimator = null
            setTextColor(Color.parseColor("#32D74B"))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) }
            setOnClickListener { translateScreenAloud() }
        }
        val stopBtn = Button(this).apply {
            text = "Stop"
            isAllCaps = false
            textSize = 12f
            stateListAnimator = null
            setTextColor(Color.parseColor("#FF453A"))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(38))
            setOnClickListener {
                rootView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                isListening = false
                audioEngine.stopRecording()
                stt.close()
                agentLoop.pendingHold = null
                safetyBox?.visibility = View.GONE
                duplex.triggerBargeIn()
                duplex.setState(DuplexState.IDLE)
                captionView?.text = LocalizedCopy.cancelled(activeLang)
                dynamicPill?.visibility = View.GONE
            }
        }
        utilRow.addView(readBtn)
        utilRow.addView(translateBtn)
        utilRow.addView(stopBtn)
        drawer.addView(utilRow)

        // Safety Gate: Hold card (hidden until triggered)
        safetyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = liquidGlassDrawable(18, "#FFFF453A")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        safetyTitleView = TextView(this).apply {
            setTextColor(Color.parseColor("#FF453A"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        }
        safetyBox?.addView(safetyTitleView)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val cancelBtn = Button(this).apply {
            text = "Cancel"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#D83B31"))
            }
            minHeight = dp(44)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                agentLoop.pendingHold = null
                safetyBox?.visibility = View.GONE
                duplex.setState(DuplexState.IDLE)
                captionView?.text = "Action cancelled."
            }
        }
        val confirmBtn = Button(this).apply {
            text = "Confirm"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#30D158"))
            }
            minHeight = dp(44)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(6) }
            setOnClickListener {
                safetyBox?.visibility = View.GONE
                scope.launch { agentLoop.confirmAndExecutePending() }
            }
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(confirmBtn)
        safetyBox?.addView(btnRow)
        drawer.addView(safetyBox)

        val micBtn = Button(this).apply {
            text = "Listen / Stop"
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#0A84FF"))
            }
            minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(10) }
            setOnClickListener { toggleListening() }
        }
        drawer.addView(micBtn)

        telemetryView = TextView(this).apply {
            text = "UI 0ms | 105b 0ms | prism 0ms | ₹0.0000"
            setTextColor(Color.parseColor("#99EBEBF5"))
            textSize = 11f
            fontFeatureSettings = "tnum"
            setPadding(0, dp(10), 0, 0)
        }
        drawer.addView(telemetryView)

        // Slim Dynamic Top Pill shown while executing taps (never blocks Send/Pay buttons)
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = liquidGlassDrawable(22, "#66FFFFFF")
            elevation = dp(14).toFloat()
            setPadding(dp(8), dp(5), dp(12), dp(5))
            layoutParams = FrameLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, dp(38)
            )
            setOnClickListener { expandDrawer() }
        }
        dynamicMascot = MascotCanvasView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(7) }
        }
        dynamicPillText = TextView(this).apply {
            text = "Working..."
            setTextColor(Color.WHITE)
            textSize = 12f
            fontFeatureSettings = "tnum"
        }
        pill.addView(dynamicMascot)
        pill.addView(dynamicPillText)
        dynamicPill = pill

        expandedDrawer = drawer
        container.addView(tab)
        container.addView(pill)
        container.addView(drawer)
        rootView = container
        wm.addView(container, lp)
    }

    private fun attachDragAndTap(view: View) {
        var initialY = 0
        var initialTouchY = 0f
        var moved = false
        view.setOnTouchListener { _, ev ->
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
                    wm.updateViewLayout(rootView, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expandDrawer()
                        if (!isListening) toggleListening()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        val lp = params ?: return
        lp.flags = if (focusable) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        rootView?.let { try { wm.updateViewLayout(it, lp) } catch (_: Exception) {} }
    }

    private fun readScreenAloud() {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            captionView?.text = "Enable Accessibility Service first."
            return
        }
        val screen = a11y.readPrunedScreen()
        val items = screen.nodes.mapNotNull { it.text.takeIf(String::isNotBlank) }.take(6)
        val summary = if (items.isNotEmpty()) {
            "<happy>On screen right now: ${items.joinToString(", ")}."
        } else {
            "I don't see readable text on this screen right now."
        }
        duplex.nextTurnId()
        scope.launch { speakText(summary, expressive = true) }
    }

    private fun expandDrawer() {
        isExpanded = true
        collapsedTab?.visibility = View.GONE
        dynamicPill?.visibility = View.GONE
        expandedDrawer?.visibility = View.VISIBLE
        rootView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun collapseDrawer() {
        isExpanded = false
        expandedDrawer?.visibility = View.GONE
        dynamicPill?.visibility = View.GONE
        collapsedTab?.visibility = View.VISIBLE
    }

    private fun toggleListening() {
        if (isListening) {
            isListening = false
            audioEngine.stopRecording()
            stt.finishUtterance()
            duplex.setState(DuplexState.THINKING)
            return
        }
        duplex.triggerBargeIn()
        isListening = true
        duplex.setState(DuplexState.LISTENING)
        scope.launch {
            if (config.sarvamApiKey.isBlank()) {
                captionView?.text = "Add your SARVAM_API_KEY in Aagna Settings first."
                isListening = false
                return@launch
            }
            stt.connect(config.sarvamApiKey, scope)
            audioEngine.startRecording(scope)
        }
    }

    private fun startGoal(goal: String, langCode: String) =
        startGoalWithDynamicPill(goal, langCode)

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
                captionView?.text = "Cancelled by voice."
            }
        }
    }

    private fun showSafetyHold(hold: PendingSafetyHold) {
        duplex.setState(DuplexState.SAFETY_HOLD)
        safetyTitleView?.text = String.format(
            Locale.US,
            "SAFETY GATE: HOLD (noul=%.2f, %s)\n%s",
            hold.verdict.noulScore,
            hold.verdict.actionCategory,
            hold.action.targetText.ifEmpty { hold.action.toolName }
        )
        safetyBox?.visibility = View.VISIBLE
        expandDrawer()
    }

    private fun refreshLangBadge() {
        langBadge?.text = "Auto · ${LocalizedCopy.langDisplayName(activeLang)}"
    }

    private fun translateScreenAloud() {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            captionView?.text = "Enable Accessibility Service first."
            return
        }
        val screen = a11y.readPrunedScreen()
        val items = screen.nodes.mapNotNull { it.text.takeIf(String::isNotBlank) }.take(6)
        if (items.isEmpty()) {
            captionView?.text = "Nothing readable on screen."
            return
        }
        val sourceText = items.joinToString(", ")
        captionView?.text = "Translating..."
        duplex.nextTurnId()
        scope.launch {
            val translated = translateClient.translate(config.sarvamApiKey, sourceText, activeLang)
            captionView?.text = translated
            speakText(translated, expressive = true)
        }
    }

    private fun startGoalWithDynamicPill(goal: String, langCode: String) {
        isListening = false
        audioEngine.stopRecording()
        stt.close()
        val tid = duplex.nextTurnId()
        duplex.setState(DuplexState.THINKING)
        collapsedTab?.visibility = View.GONE
        expandedDrawer?.visibility = View.GONE
        dynamicPillText?.text = goal.take(24)
        dynamicPill?.visibility = View.VISIBLE
        scope.launch {
            agentLoop.runGoal(scope, goal, langCode, tid, duplex::isCurrentTurn)
        }
    }

    private suspend fun speakText(text: String, expressive: Boolean) {
        val tid = duplex.currentTurnId()
        val lang = activeLang
        duplex.setState(DuplexState.SPEAKING)
        if (expressive) {
            expressiveTts.synthesizeAsync(
                config = config,
                text = text,
                langCode = lang,
                turnId = tid,
                isCurrentTurn = duplex::isCurrentTurn,
                onAudioChunk = { audioEngine.writePcm16(it) },
                onCaption = { c -> scope.launch { captionView?.text = c } }
            )
        } else {
            val ttfa = tts.synthesizeStream(
                apiKey = config.sarvamApiKey,
                text = text,
                langCode = lang,
                speaker = config.resolveSpeaker(lang),
                turnId = tid,
                isCurrentTurn = duplex::isCurrentTurn,
                onAudioChunk = { audioEngine.writePcm16(it) },
                onCaption = { c -> scope.launch { captionView?.text = c } }
            )
            costTracker.recordTts(text.length.toLong(), ttfa)
            refreshTelemetry()
        }
    }

    private fun refreshTelemetry() {
        val s = costTracker.snapshot()
        scope.launch {
            telemetryView?.text = String.format(
                Locale.US,
                "UI %.1fms | 105b %.0fms | prism %.0fms | %s",
                s.uiTreeMs, s.plannerMs, s.prismMs, s.formatInr()
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        stt.close()
        tts.closeActive()
        audioEngine.release()
        rootView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
