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
import com.aagna.os.config.VerifiedSpeakers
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
 * Pure voice-first futuristic Liquid Glass companion overlay:
 * - Collapsed right-edge tab: cute plump animated mascot peeking out.
 * - Tap mascot -> INSTANTLY expands clean glass voice capsule and starts listening.
 * - ZERO typing boxes, ZERO clutter, ZERO manual language buttons.
 * - Auto-tucks into a slim Dynamic Top Pill while executing taps.
 * - Auto-expands on SAFETY GATE: HOLD with Cancel / Confirm controls.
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
    private lateinit var translateClient: SarvamTranslateClient
    private lateinit var agentLoop: AgentLoopEngine

    private var rootView: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private lateinit var tabMascot: MascotCanvasView
    private lateinit var heroMascot: MascotCanvasView
    private lateinit var pillMascot: MascotCanvasView
    private var collapsedTab: LinearLayout? = null
    private var expandedDrawer: LinearLayout? = null
    private var dynamicPill: LinearLayout? = null
    private var dynamicPillText: TextView? = null
    private var statusBadge: TextView? = null
    private var captionView: TextView? = null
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
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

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
            }
        )
        stt = SaarasSttClient(
            httpClient = httpClient,
            wsStagger = duplex.wsStagger,
            onSpeechStart = {
                if (duplex.state == DuplexState.SPEAKING) duplex.triggerBargeIn()
            },
            onTranscript = { text, isFinal, lang ->
                scope.launch {
                    val detected = VerifiedSpeakers.resolveDetectedLang(text, lang, activeLang)
                    activeLang = detected
                    refreshStatusBadge(duplex.state)
                    captionView?.text = text
                    dynamicPillText?.text = text.take(26)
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
            config = config,
            costTracker = costTracker,
            planner = SarvamPlannerClient(httpClient),
            buddy = SarvamBuddyClient(httpClient),
            safetyGate = PrismSafetyGate(httpClient),
            onStatus = { msg ->
                scope.launch {
                    captionView?.text = msg
                    dynamicPillText?.text = msg.take(26)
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
            .setContentText("Tap mascot anytime to speak")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        startForeground(101, notif)
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun glassDrawable(radiusDp: Int, fillHex: String = "#D60B0E14", strokeHex: String = "#5564D2FF"): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun pillBtnDrawable(fillHex: String, strokeHex: String = "#33FFFFFF"): GradientDrawable =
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            y = 0
        }
        params = lp

        val container = FrameLayout(this)
        tabMascot = MascotCanvasView(this)
        heroMascot = MascotCanvasView(this)
        pillMascot = MascotCanvasView(this)

        // Collapsed cute right-edge tab (58dp x 82dp frosted glass)
        val tab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = glassDrawable(29, "#CC0D1117", "#6638E5A2")
            elevation = dp(14).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(58), dp(82))
            addView(tabMascot, LinearLayout.LayoutParams(dp(50), dp(50)))
        }
        attachDragAndTap(tab)
        collapsedTab = tab

        // Slim Dynamic Top Pill while executing actions
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = glassDrawable(22, "#DC0B0E14", "#6664D2FF")
            elevation = dp(16).toFloat()
            setPadding(dp(8), dp(5), dp(14), dp(5))
            layoutParams = FrameLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(42))
            setOnClickListener { expandDrawer(autoListen = false) }
        }
        pill.addView(pillMascot, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) })
        dynamicPillText = TextView(this).apply {
            text = "Aagna"
            setTextColor(Color.WHITE)
            textSize = 13f
            fontFeatureSettings = "tnum"
        }
        pill.addView(dynamicPillText)
        dynamicPill = pill

        // Pure Voice-First Futuristic Glass Capsule (zero typing, zero clutter)
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            background = glassDrawable(32, "#E0090C12", "#6638E5A2")
            elevation = dp(24).toFloat()
            setPadding(dp(18), dp(14), dp(18), dp(16))
            layoutParams = FrameLayout.LayoutParams(dp(268), WindowManager.LayoutParams.WRAP_CONTENT)
        }

        // Top bar: subtle auto-detected language dot + close
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        statusBadge = TextView(this).apply {
            text = "●  Listening"
            setTextColor(Color.parseColor("#32D74B"))
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillBtnDrawable("#2232D74B", "#4432D74B")
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val closeBtn = Button(this).apply {
            text = "×"
            textSize = 20f
            stateListAnimator = null
            setTextColor(Color.parseColor("#99EBEBF5"))
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { collapseDrawer() }
        }
        topBar.addView(statusBadge)
        topBar.addView(spacer)
        topBar.addView(closeBtn)
        drawer.addView(topBar)

        // Centered Hero Mascot (tap directly to toggle listen!)
        heroMascot.layoutParams = LinearLayout.LayoutParams(dp(98), dp(98)).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        }
        heroMascot.setOnClickListener { toggleListening() }
        drawer.addView(heroMascot)

        // Clean airy caption
        captionView = TextView(this).apply {
            text = "Go ahead, I'm listening"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            lineHeight = dp(21)
            setPadding(dp(4), dp(4), dp(4), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        drawer.addView(captionView)

        // Safety Gate: Hold card (shown ONLY on irreversible actions)
        safetyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = glassDrawable(20, "#33FF453A", "#FFFF453A")
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        safetyTitleView = TextView(this).apply {
            setTextColor(Color.parseColor("#FF6961"))
            textSize = 12f
            gravity = Gravity.CENTER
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
            background = pillBtnDrawable("#D83B31", "#00000000")
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                agentLoop.pendingHold = null
                safetyBox?.visibility = View.GONE
                duplex.setState(DuplexState.IDLE)
                captionView?.text = LocalizedCopy.cancelled(activeLang)
            }
        }
        val confirmBtn = Button(this).apply {
            text = "Confirm"
            isAllCaps = false
            stateListAnimator = null
            setTextColor(Color.WHITE)
            background = pillBtnDrawable("#30D158", "#00000000")
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(6) }
            setOnClickListener {
                safetyBox?.visibility = View.GONE
                scope.launch { agentLoop.confirmAndExecutePending() }
            }
        }
        confirmRow.addView(cancelBtn)
        confirmRow.addView(confirmBtn)
        safetyBox?.addView(confirmRow)
        drawer.addView(safetyBox)

        // Minimal futuristic bottom action pills: Read | Translate | Stop
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val readBtn = makeGlassPill("Read", "#64D2FF") { readScreenAloud() }
        val trBtn = makeGlassPill("Translate", "#38E5A2") { translateScreenAloud() }
        val stopBtn = makeGlassPill("Stop", "#FF6961") { stopAll() }
        actionsRow.addView(readBtn)
        actionsRow.addView(trBtn)
        actionsRow.addView(stopBtn)
        drawer.addView(actionsRow)

        // Subtle tabular telemetry line
        telemetryView = TextView(this).apply {
            text = "0ms · ₹0.0000"
            setTextColor(Color.parseColor("#66EBEBF5"))
            textSize = 11f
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

    private fun makeGlassPill(label: String, textColorHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            stateListAnimator = null
            setTextColor(Color.parseColor(textColorHex))
            setPadding(dp(4), 0, dp(4), 0)
            background = pillBtnDrawable("#22FFFFFF", "#33FFFFFF")
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
            setOnClickListener {
                rootView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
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
                    if (!moved) expandDrawer(autoListen = true)
                    true
                }
                else -> false
            }
        }
    }

    private fun syncMascotState(st: DuplexState) {
        tabMascot.state = st
        heroMascot.state = st
        pillMascot.state = st
        refreshStatusBadge(st)
    }

    private fun refreshStatusBadge(st: DuplexState) {
        val langName = LocalizedCopy.langDisplayName(activeLang)
        val (label, colorHex) = when (st) {
            DuplexState.LISTENING -> "●  Listening · $langName" to "#32D74B"
            DuplexState.THINKING -> "●  Thinking · $langName" to "#64D2FF"
            DuplexState.SPEAKING -> "●  Speaking · $langName" to "#38E5A2"
            DuplexState.BARGE_IN -> "●  Listening" to "#FFD60A"
            DuplexState.SAFETY_HOLD -> "●  Confirm Action" to "#FF6961"
            DuplexState.HANDOFF -> "●  Your Turn" to "#FF9F0A"
            DuplexState.IDLE -> "●  Tap Mascot" to "#99EBEBF5"
        }
        statusBadge?.text = label
        statusBadge?.setTextColor(Color.parseColor(colorHex))
    }

    private fun expandDrawer(autoListen: Boolean) {
        collapsedTab?.visibility = View.GONE
        dynamicPill?.visibility = View.GONE
        expandedDrawer?.visibility = View.VISIBLE
        rootView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (autoListen && !isListening) startListening()
    }

    private fun collapseDrawer() {
        stopListeningOnly()
        expandedDrawer?.visibility = View.GONE
        dynamicPill?.visibility = View.GONE
        collapsedTab?.visibility = View.VISIBLE
    }

    private fun toggleListening() {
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
        scope.launch {
            if (config.sarvamApiKey.isBlank()) {
                captionView?.text = "Add API key in Aagna app"
                isListening = false
                return@launch
            }
            stt.connect(config.sarvamApiKey, scope)
            audioEngine.startRecording(scope)
        }
    }

    private fun stopListeningOnly() {
        isListening = false
        audioEngine.stopRecording()
    }

    private fun stopAll() {
        rootView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        stopListeningOnly()
        stt.close()
        agentLoop.pendingHold = null
        safetyBox?.visibility = View.GONE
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
        collapsedTab?.visibility = View.GONE
        expandedDrawer?.visibility = View.GONE
        dynamicPillText?.text = goal.take(24)
        dynamicPill?.visibility = View.VISIBLE
        scope.launch {
            agentLoop.runGoal(scope, goal, langCode, tid, duplex::isCurrentTurn)
        }
    }

    private fun readScreenAloud() {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            captionView?.text = "Enable Accessibility first"
            return
        }
        val screen = a11y.readPrunedScreen()
        val items = screen.nodes
            .map { it.text.trim() }
            .filter { it.length >= 2 && !it.startsWith("[") && !it.startsWith("#") }
            .distinct()
            .take(5)
        val summary = if (items.isNotEmpty()) {
            items.joinToString(", ")
        } else {
            when (activeLang) {
                "te-IN" -> "ఈ స్క్రీన్‌పై చదవడానికి ఏమీ లేదు."
                "hi-IN" -> "इस स्क्रीन पर पढ़ने के लिए कुछ नहीं है।"
                "ta-IN" -> "இந்தத் திரையில் படிக்க எதுவும் இல்லை."
                else -> "Nothing readable on this screen."
            }
        }
        duplex.nextTurnId()
        scope.launch { speakText(summary, expressive = true) }
    }

    private fun translateScreenAloud() {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            captionView?.text = "Enable Accessibility first"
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
            "SAFETY HOLD · %.0f%% risk\n%s",
            hold.verdict.noulScore * 100,
            hold.action.targetText.ifEmpty { hold.action.toolName }
        )
        safetyBox?.visibility = View.VISIBLE
        expandDrawer(autoListen = false)
    }

    private suspend fun speakText(text: String, expressive: Boolean) {
        val clean = DuplexVoiceManager.stripTtsTags(text, stripBrackets = true)
        if (clean.isEmpty()) return
        val tid = duplex.currentTurnId()
        val lang = activeLang
        duplex.setState(DuplexState.SPEAKING)
        if (expressive) {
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
                onCaption = { c -> scope.launch { captionView?.text = c } }
            )
            costTracker.recordTts(clean.length.toLong(), ttfa)
            refreshTelemetry()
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
        scope.cancel()
        stt.close()
        tts.closeActive()
        audioEngine.release()
        rootView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
