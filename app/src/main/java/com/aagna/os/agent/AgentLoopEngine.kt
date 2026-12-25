package com.aagna.os.agent

import android.content.Context
import com.aagna.os.accessibility.AagnaAccessibilityService
import com.aagna.os.accessibility.AppRegistry
import com.aagna.os.accessibility.KeylessWebSearchTool
import com.aagna.os.accessibility.PrunedScreen
import com.aagna.os.accessibility.SarvamRecordingSummarizer
import com.aagna.os.accessibility.SkillIntents
import com.aagna.os.accessibility.SummaryEntry
import com.aagna.os.accessibility.SummaryHistoryStore
import com.aagna.os.accessibility.UniversalIntents
import com.aagna.os.accessibility.VisionGroundingEngine
import com.aagna.os.config.AagnaConfig
import com.aagna.os.config.CostTracker
import com.aagna.os.os.AagnaNotificationListener
import com.aagna.os.os.DeviceControlTools
import com.aagna.os.os.FastRouteHit
import com.aagna.os.os.LocalFastRouter
import com.aagna.os.os.RoutineEngine
import com.aagna.os.brain.CommitmentStore
import com.aagna.os.brain.EpisodicMemoryStore
import com.aagna.os.os.UserVaultStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean

data class PendingSafetyHold(
    val action: PlannedAction,
    val verdict: SafetyVerdict,
    val screenHash: String,
    val userGoal: String,
    val langCode: String
)

data class RecoveryAction(
    val kind: String, // "key_back" | "tap_xy" | "scroll" | "handoff" | "none"
    val x: Int = 0,
    val y: Int = 0,
    val direction: String = "down",
    val reason: String = ""
)

/** Max-20-step stuck-loop recovery state machine with Root-Screen Back Guard. */
class LoopRecoveryState {
    var stepCount = 0
        private set
    var consecutiveWaits = 0
        private set
    var sameHashCount = 0
        private set
    var scrollAttempts = 0
        private set
    var visionAttemptsOnScreen = 0
        private set
    private var lastHash = ""
    private var initialAppRootHash = ""
    private var imeDismissed = false
    private var tapXyRetried = false
    private var modalDismissed = false
    private var backRetried = false
    val history = mutableListOf<String>()

    fun markAppRootHash(hash: String) {
        if (hash.isNotEmpty() && initialAppRootHash.isEmpty()) {
            initialAppRootHash = hash
        }
    }

    fun markVisionAttempted() {
        visionAttemptsOnScreen++
    }

    fun checkPrePlanHandoff(screen: PrunedScreen): String? {
        if (screen.handoffReason != null) return screen.handoffReason
        if (stepCount >= MAX_STEPS) return "MAX_STEPS_EXCEEDED"
        return null
    }

    fun observe(screen: PrunedScreen) {
        if (screen.screenHash == lastHash && lastHash.isNotEmpty()) {
            sameHashCount++
        } else {
            sameHashCount = 0
            scrollAttempts = 0
            visionAttemptsOnScreen = 0
            imeDismissed = false
            tapXyRetried = false
            modalDismissed = false
            backRetried = false
        }
        lastHash = screen.screenHash
    }

    fun recordStep(toolName: String, hash: String) {
        stepCount++
        history.add("$stepCount:$toolName@$hash")
        consecutiveWaits = if (toolName == "wait") consecutiveWaits + 1 else 0
    }

    fun nextRecovery(
        screen: PrunedScreen,
        lastTool: String = "",
        lastFailed: Boolean = false,
        fallbackX: Int? = null,
        fallbackY: Int? = null
    ): RecoveryAction {
        if (stepCount >= MAX_STEPS) return RecoveryAction("handoff", reason = "MAX_STEPS_EXCEEDED")
        if (consecutiveWaits >= MAX_WAITS) return RecoveryAction("handoff", reason = "MAX_WAITS_EXCEEDED")

        if (screen.imeOpen && !imeDismissed) {
            imeDismissed = true
            return RecoveryAction("key_back", reason = "dismiss_open_ime")
        }
        if ((lastTool == "tap_text" || lastTool == "tap_node") && lastFailed && fallbackX != null && fallbackY != null && !tapXyRetried) {
            tapXyRetried = true
            return RecoveryAction("tap_xy", x = fallbackX, y = fallbackY, reason = "tap_text_fallback_xy")
        }
        if (sameHashCount >= MAX_SAME_HASH && scrollAttempts < MAX_SCROLLS) {
            val dir = if (scrollAttempts < 2) "down" else "up"
            scrollAttempts++
            return RecoveryAction("scroll", direction = dir, reason = "stuck_scroll_${dir}_$scrollAttempts")
        }
        val dismiss = screen.dismissCandidate
        if (dismiss != null && !modalDismissed) {
            modalDismissed = true
            return RecoveryAction("tap_xy", x = dismiss.centerX, y = dismiss.centerY, reason = "dismiss_modal:${dismiss.text}")
        }
        val isOnAppRoot = initialAppRootHash.isNotEmpty() && screen.screenHash == initialAppRootHash
        if (!backRetried && !isOnAppRoot && (lastFailed || sameHashCount >= MAX_SAME_HASH)) {
            backRetried = true
            return RecoveryAction("key_back", reason = "recovery_key_back_once")
        }
        if (lastFailed || sameHashCount >= MAX_SAME_HASH) {
            return RecoveryAction("handoff", reason = "UNRECOVERABLE_STUCK_LOOP")
        }
        return RecoveryAction("none")
    }

    companion object {
        const val MAX_STEPS = 20
        const val MAX_SAME_HASH = 2
        const val MAX_SCROLLS = 3
        const val MAX_WAITS = 2
    }
}

/**
 * Aagna Voice OS v4.0 ("Beast Mode") — Universal Mobile OS Execution Engine:
 * - Sub-15ms Local Fast-Router (zero LLM latency & ₹0.00 cost for hardware, routines, quick intents)
 * - On-Demand Vision Fallback (API 30+ takeScreenshot + deepseekv4.1-flash-1214 / glm5.3-flash + dHash)
 *   when Accessibility tree has <5 useful nodes or loop gets stuck (WebViews/Flutter/Canvas)
 * - Notification Intelligence & Direct Background Reply (RemoteInput + Safety Gate)
 * - Encrypted Personal Context Vault + Multi-Step Voice Routines
 * - 25-tool Universal Multi-App Planner + Cross-App Working Memory
 */
class AgentLoopEngine(
    private val context: Context,
    private val config: AagnaConfig,
    private val costTracker: CostTracker,
    private val planner: SarvamPlannerClient,
    private val buddy: SarvamBuddyClient,
    private val safetyGate: PrismSafetyGate,
    private val webSearchTool: KeylessWebSearchTool,
    private val summarizer: SarvamRecordingSummarizer,
    private val historyStore: SummaryHistoryStore,
    private val visionEngine: VisionGroundingEngine,
    private val vaultStore: UserVaultStore,
    private val memoryStore: EpisodicMemoryStore,
    private val commitmentStore: CommitmentStore,
    private val routineEngine: RoutineEngine,
    private val deviceControls: DeviceControlTools,
    private val onStatus: (String) -> Unit,
    private val onStepUpdate: (stepNum: Int, maxSteps: Int, completedSteps: List<String>, activeStep: String) -> Unit = { _, _, _, _ -> },
    private val onMemoryUpdate: (Map<String, String>) -> Unit = {},
    private val onRecordCommand: (action: String, label: String) -> Unit = { _, _ -> },
    private val onSpeak: suspend (text: String, expressive: Boolean) -> Unit,
    private val onSafetyHold: (PendingSafetyHold) -> Unit,
    private val onHandoff: (String) -> Unit,
    private val onTelemetry: () -> Unit
) {
    private val appRegistry = AppRegistry(context.applicationContext)
    private val intentRouter = MultilingualIntentRouter(okhttp3.OkHttpClient())
    private val portalClient = com.aagna.os.portal.MobilerunPortalClient(
        httpPort = config.portalHttpPort,
        wsPort = config.portalWsPort,
        tokenProvider = { config.portalAuthToken }
    )
    private val mobileRunEngine = SarvamMobileRunEngine(
        portal = portalClient,
        safetyGate = safetyGate,
        httpClient = okhttp3.OkHttpClient()
    )

    @Volatile var pendingHold: PendingSafetyHold? = null
    @Volatile var isPaused: Boolean = false

    suspend fun runGoal(
        scope: CoroutineScope,
        userGoal: String,
        langCode: String,
        turnId: Long,
        isCurrentTurn: (Long) -> Boolean
    ) {
        isPaused = false
        val completedSteps = mutableListOf<String>()

        fun emitFast(active: String) {
            onStatus(active)
            onStepUpdate(completedSteps.size, LoopRecoveryState.MAX_STEPS, completedSteps.toList(), active)
        }

        // ---- LAYER 0: SUB-15ms LOCAL FAST-ROUTER (ZERO LLM LATENCY, ₹0.00 COST) ----
        val vaultSnapshot = vaultStore.getSnapshot()
        val fastHit = LocalFastRouter.route(userGoal, vaultSnapshot)
        if (fastHit != null) {
            val handledMsg = tryExecuteFastRoute(fastHit, ::emitFast)
            if (handledMsg != null) {
                completedSteps.add(handledMsg)
                emitFast(handledMsg)
                historyStore.add(SummaryEntry(kind = "Fast OS", title = userGoal.take(64), body = handledMsg, spokenSummary = handledMsg))
                onSpeak(handledMsg, false)
                return
            }
        }

        // ---- LAYER 0.5: FAST MULTILINGUAL INTENT ROUTER (Telugu/Hindi/Hinglish/Tamil/EN -> Native 1-shot Intent) ----
        if (config.sarvamApiKey.isNotBlank()) {
            val intentPlan = intentRouter.classify(config.sarvamApiKey, userGoal)
            if (intentPlan.action != "ui_agent") {
                val msg = intentRouter.executeNative(context, intentPlan)
                if (msg != null) {
                    completedSteps.add(msg)
                    emitFast(msg)
                    historyStore.add(SummaryEntry(kind = "Intent OS", title = userGoal.take(64), body = msg, spokenSummary = msg))

                    // For YouTube search/play, wait for search results and tap the FIRST real non-ad video!
                    if (intentPlan.action == "youtube_search") {
                        val a11ySvc = AagnaAccessibilityService.instance
                        if (a11ySvc != null) {
                            delay(2000L)
                            val ytScreen = a11ySvc.readPrunedScreen()
                            val queryWord = intentPlan.text.split(' ').firstOrNull { it.length >= 2 }?.lowercase().orEmpty()
                            val videoNode = ytScreen.nodes.firstOrNull { n ->
                                n.clickable &&
                                    n.top > 320 &&
                                    n.text.length >= 8 &&
                                    !n.text.contains("Subscribe", true) &&
                                    !n.text.contains("Filter", true) &&
                                    !n.text.contains("Shorts", true) &&
                                    (queryWord.isEmpty() || n.text.lowercase().contains(queryWord))
                            } ?: ytScreen.nodes.firstOrNull { n ->
                                n.clickable && n.top > 380 && n.text.length >= 12
                            }
                            if (videoNode != null) {
                                a11ySvc.tapNodeById(videoNode.idx)
                                val playingMsg = "Playing ${videoNode.text.take(40)}"
                                completedSteps.add(playingMsg)
                                emitFast(playingMsg)
                                onSpeak(playingMsg, false)
                                return
                            }
                        }
                    }

                    // For WhatsApp messages, wait for the chat to load and arm a real Safety Gate
                    // on the Send button so saying "Yes" / "Avunu" / "Haan" or tapping Confirm actually sends it!
                    if (intentPlan.action == "whatsapp_message") {
                        val a11ySvc = AagnaAccessibilityService.instance
                        if (a11ySvc != null) {
                            delay(1600L)
                            val waScreen = a11ySvc.readPrunedScreen()
                            val sendNode = waScreen.nodes.firstOrNull { n ->
                                n.clickable && (
                                    n.text.equals("Send", ignoreCase = true) ||
                                        n.resIdShort.equals("#send", ignoreCase = true)
                                    )
                            }
                            if (sendNode != null) {
                                val sendAction = PlannedAction(
                                    toolName = "tap_node",
                                    args = buildJsonObject {
                                        put("id", sendNode.idx)
                                        put("label", "Send")
                                    },
                                    targetText = "Send \"${intentPlan.text}\" to ${intentPlan.target}"
                                )
                                val verdict = SafetyVerdict(
                                    decision = SafetyDecision.HARD_PAUSE,
                                    reason = "whatsapp_send_confirm",
                                    noulScore = 0.90,
                                    actionCategory = "send_message",
                                    categoryProb = 0.95,
                                    pregateMatched = true
                                )
                                val hold = PendingSafetyHold(sendAction, verdict, waScreen.screenHash, userGoal, langCode)
                                pendingHold = hold
                                onSafetyHold(hold)
                                onSpeak(LocalizedCopy.safetyHold(langCode, sendAction.targetText), false)
                                return
                            }
                        }
                    }

                    onSpeak(msg, false)
                    return
                }
            }
        }

        // ---- LAYER 0.75: OFFICIAL MOBILERUN PORTAL ENGINE (when paired & running on 127.0.0.1) ----
        if (config.isPortalConfigured && com.aagna.os.portal.MobilerunPortalClient.isPortalInstalled(context)) {
            if (portalClient.ping().getOrDefault(false)) {
                val portalResult = mobileRunEngine.runTask(
                    apiKey = config.sarvamApiKey,
                    goal = userGoal,
                    langCode = langCode,
                    onStatus = ::emitFast
                )
                completedSteps.add(portalResult)
                emitFast(portalResult)
                historyStore.add(SummaryEntry(kind = "Mobilerun Portal", title = userGoal.take(64), body = portalResult, spokenSummary = portalResult))
                onSpeak(portalResult, false)
                return
            }
        }

        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            onHandoff("Enable Aagna Accessibility Service in Settings first.")
            return
        }

        val state = LoopRecoveryState()
        val workingMemory = LinkedHashMap<String, String>()
        var recoveryHint = ""
        val installedAppsDir = appRegistry.toPromptDirectory(80)
        val personalVaultCtx = vaultSnapshot.toPlannerContextString()
        val episodicMemCtx = memoryStore.toPromptContext(userGoal, limit = 6)
        val commitmentsCtx = commitmentStore.toPromptContext(limit = 5)

        fun emitStep(active: String) {
            onStatus(active)
            onStepUpdate(state.stepCount, LoopRecoveryState.MAX_STEPS, completedSteps.toList(), active)
        }

        onMemoryUpdate(emptyMap())
        emitStep("Understanding request...")

        while (isCurrentTurn(turnId)) {
            while (isPaused && isCurrentTurn(turnId)) {
                delay(250L)
            }
            if (!isCurrentTurn(turnId)) return

            val screen = a11y.readPrunedScreen()
            costTracker.recordUiTree(screen.elapsedMs)
            state.observe(screen)
            onTelemetry()

            val preHandoff = state.checkPrePlanHandoff(screen)
            if (preHandoff != null) {
                onHandoff(preHandoff)
                onSpeak(LocalizedCopy.handoff(langCode), false)
                return
            }

            // ---- PILLAR 1: ON-DEMAND VISION FALLBACK (WebViews / Flutter / Canvas / Stuck) ----
            val needsVision = (screen.nodes.size < 5 || state.sameHashCount >= 2) &&
                state.visionAttemptsOnScreen < 1 &&
                state.stepCount > 0 &&
                config.sarvamApiKey.isNotBlank()

            if (needsVision) {
                state.markVisionAttempted()
                emitStep("Vision fallback scanning screen...")
                val frame = visionEngine.captureScreen(a11y)
                if (frame != null && !frame.isSecureOrBlack) {
                    val target = visionEngine.locateTarget(config.sarvamApiKey, frame, userGoal, state.history)
                    if (target != null) {
                        val (tapped, changed) = visionEngine.tapXyNormWithVerification(a11y, frame, target)
                        val label = "Vision tapped ${target.label}"
                        if (tapped) {
                            completedSteps.add(label)
                            emitStep(label)
                            state.recordStep("vision_tap", screen.screenHash)
                            if (changed) {
                                recoveryHint = "Vision grounded and tapped '${target.label}'."
                                continue
                            } else {
                                recoveryHint = "Vision tapped '${target.label}' but screen did not change; try scrolling or another path."
                            }
                        }
                    }
                }
            }

            val cancelBuddy = AtomicBoolean(false)
            scope.launch {
                buddy.generateAndMaybeSpeak(
                    apiKey = config.sarvamApiKey,
                    userGoal = userGoal,
                    currentApp = screen.packageName,
                    langCode = langCode,
                    turnId = turnId,
                    isCurrentTurn = { isCurrentTurn(it) },
                    cancelled = cancelBuddy,
                    onSpeak = { txt -> onSpeak(txt, false) }
                )
            }

            val action = planner.planNextAction(
                apiKey = config.sarvamApiKey,
                userGoal = userGoal,
                compactScreenTree = screen.compactText,
                installedAppsDirectory = installedAppsDir,
                workingMemory = workingMemory,
                personalVaultContext = personalVaultCtx,
                episodicMemoryContext = episodicMemCtx,
                commitmentsContext = commitmentsCtx,
                history = state.history,
                recoveryHint = recoveryHint
            )
            cancelBuddy.set(true)
            recoveryHint = ""

            costTracker.recordLlm(action.promptTokens.toLong(), action.completionTokens.toLong(), latencyMs = action.latencyMs)
            onTelemetry()

            if (!isCurrentTurn(turnId)) return

            if (action.toolName == "done") {
                val summary = action.args["summary"]?.jsonPrimitive?.contentOrNull
                    ?: LocalizedCopy.done(langCode)
                completedSteps.add("Done")
                emitStep(summary)
                historyStore.add(SummaryEntry(kind = "Task", title = userGoal.take(64), body = summary, spokenSummary = summary))
                onSpeak(summary, true)
                return
            }

            // ---- TWO-STAGE SAFETY GATE ----
            val safetyDecision = evaluateSafety(a11y, action, screen, userGoal)
            if (safetyDecision == SafetyGateDecision.DENY) {
                onHandoff("Blocked sensitive payment/credential action for your safety.")
                onSpeak("I paused here for your security. Please complete this step yourself.", false)
                return
            }
            if (safetyDecision == SafetyGateDecision.HOLD) {
                val verdict = SafetyVerdict(
                    decision = SafetyDecision.HARD_PAUSE,
                    reason = "Confirm: ${action.targetText.ifBlank { action.toolName }}",
                    noulScore = 0.92
                )
                pendingHold = PendingSafetyHold(action, verdict, screen.screenHash, userGoal, langCode)
                emitStep("Waiting for confirmation: ${action.targetText.ifBlank { action.toolName }}")
                onSafetyHold(pendingHold!!)
                onSpeak(LocalizedCopy.confirmPrompt(langCode, action.targetText.ifBlank { action.toolName }), false)
                return
            }

            // ---- EXECUTE ACTION ----
            val (ok, stepLabel, terminalDone) = executeUniversalAction(
                a11y = a11y,
                action = action,
                state = state,
                workingMemory = workingMemory,
                userGoal = userGoal,
                langCode = langCode,
                emitStep = ::emitStep
            )

            if (stepLabel.isNotBlank()) {
                completedSteps.add(stepLabel)
                emitStep(stepLabel)
            }
            state.recordStep(action.toolName, screen.screenHash)

            if (terminalDone != null) {
                historyStore.add(SummaryEntry(kind = "Task", title = userGoal.take(64), body = terminalDone, spokenSummary = terminalDone))
                onSpeak(terminalDone, true)
                return
            }

            if (!ok) {
                val rec = state.nextRecovery(screen, lastTool = action.toolName, lastFailed = true)
                when (rec.kind) {
                    "handoff" -> {
                        onHandoff(rec.reason)
                        onSpeak(LocalizedCopy.handoff(langCode), false)
                        return
                    }
                    "scroll" -> {
                        emitStep("Scrolling ${rec.direction} to find element...")
                        a11y.scroll(rec.direction)
                        recoveryHint = "Previous step failed; scrolled ${rec.direction}."
                        delay(500L)
                    }
                    "tap_xy" -> {
                        emitStep("Dismissing popup...")
                        a11y.tapXy(rec.x, rec.y)
                        recoveryHint = "Dismissed overlay/modal (${rec.reason})."
                        delay(500L)
                    }
                    "key_back" -> {
                        emitStep("Stepping back...")
                        a11y.keyBack()
                        recoveryHint = "Pressed back once (${rec.reason})."
                        delay(500L)
                    }
                    else -> {
                        recoveryHint = "Tool '${action.toolName}' did not succeed; try a different node ID or scroll."
                    }
                }
            } else {
                delay(320L)
            }
        }
    }

    private suspend fun tryExecuteFastRoute(
        hit: FastRouteHit,
        emitFast: (String) -> Unit
    ): String? {
        return when (hit) {
            is FastRouteHit.DeviceControl -> {
                val (_, msg) = deviceControls.execute(hit.command, hit.value)
                msg
            }
            is FastRouteHit.RunRoutine -> {
                emitFast("Running routine...")
                val (_, msg) = routineEngine.run(hit.routineId) { step -> emitFast(step) }
                msg
            }
            is FastRouteHit.ReadNotifications -> {
                AagnaNotificationListener.formatDigestForSpeech(hit.appFilter)
            }
            is FastRouteHit.OpenApp -> {
                val (ok, app) = appRegistry.launch(hit.appQuery)
                if (ok && app != null) "Opened ${app.label}." else null
            }
            is FastRouteHit.Navigate -> {
                val ok = SkillIntents.safeLaunch(context, SkillIntents.mapsNavigate(hit.destination))
                if (ok) "Starting navigation to ${hit.destination}." else null
            }
            is FastRouteHit.PlayYouTube -> {
                val a11y = AagnaAccessibilityService.instance ?: return null
                emitFast("Searching YouTube for '${hit.query}'...")
                val launched = SkillIntents.safeLaunch(a11y, SkillIntents.youtubeSearch(hit.query)) { SkillIntents.youtubeSearchBrowserFallback(hit.query) }
                if (!launched) return null
                a11y.waitForPackageReady("com.google.android.youtube", timeoutMs = 4500L)
                delay(700L)
                val (tapped, _) = a11y.tapFirstOrganicYouTubeVideo(hit.query)
                if (tapped) "Playing ${hit.query} on YouTube." else null
            }
            is FastRouteHit.SetTimer -> {
                val ok = SkillIntents.safeLaunch(context, SkillIntents.setTimer(hit.seconds, hit.label))
                if (ok) "Timer set for ${hit.seconds} seconds." else null
            }
            is FastRouteHit.SetAlarm -> {
                val ok = SkillIntents.safeLaunch(context, SkillIntents.setAlarm(hit.hour, hit.minute, hit.label))
                if (ok) String.format("Alarm set for %02d:%02d.", hit.hour, hit.minute) else null
            }
            is FastRouteHit.DialContact -> {
                val (ok, label) = UniversalIntents.dialOrCall(context, hit.target, directCall = false, confirmedByUser = false)
                if (ok) label else null
            }
        }
    }

    private enum class SafetyGateDecision { ALLOW, HOLD, DENY }

    private suspend fun evaluateSafety(
        a11y: AagnaAccessibilityService,
        action: PlannedAction,
        screen: PrunedScreen,
        userGoal: String
    ): SafetyGateDecision {
        if (action.toolName == "open_url") {
            val url = action.args["url"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            if (url.startsWith("upi://") || url.startsWith("phonepe://pay") || url.startsWith("tez://upi/pay")) {
                return SafetyGateDecision.DENY
            }
            return SafetyGateDecision.ALLOW
        }
        if (action.toolName == "reply_notification") {
            return SafetyGateDecision.HOLD
        }
        if (action.toolName == "dial_or_call") {
            val mode = action.args["mode"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            return if (mode == "call") SafetyGateDecision.HOLD else SafetyGateDecision.ALLOW
        }
        if (action.toolName in FAST_SAFE_TOOLS) return SafetyGateDecision.ALLOW

        if (action.toolName == "tap_node" || action.toolName == "long_press_node") {
            val nodeId = action.args["id"]?.jsonPrimitive?.intOrNull
            val node = nodeId?.let { a11y.getIndexedNode(it) }
            val label = listOfNotNull(node?.text, node?.resIdShort, action.targetText)
                .joinToString(" ").lowercase()

            if (HIGH_RISK_COMMIT_REGEX.containsMatchIn(label)) {
                return SafetyGateDecision.HOLD
            }
            if (SAFE_COMMERCE_REGEX.containsMatchIn(label)) {
                return SafetyGateDecision.ALLOW
            }
            if (AMBIGUOUS_COMMIT_REGEX.containsMatchIn(label)) {
                val verdict = safetyGate.evaluate(
                    apiKey = config.sarvamApiKey,
                    toolName = action.toolName,
                    targetText = label,
                    screenSummary = screen.compactText,
                    userGoal = userGoal,
                    langCode = "en-IN"
                )
                costTracker.recordPrism(verdict.inputTokens, verdict.latencyMs)
                onTelemetry()
                return if (verdict.decision != SafetyDecision.ALLOW) SafetyGateDecision.HOLD else SafetyGateDecision.ALLOW
            }
        }
        return SafetyGateDecision.ALLOW
    }

    private suspend fun executeUniversalAction(
        a11y: AagnaAccessibilityService,
        action: PlannedAction,
        state: LoopRecoveryState,
        workingMemory: LinkedHashMap<String, String>,
        userGoal: String,
        langCode: String,
        emitStep: (String) -> Unit
    ): Triple<Boolean, String, String?> {
        return when (action.toolName) {
            "open_app" -> {
                val q = action.args["app"]?.jsonPrimitive?.contentOrNull.orEmpty()
                emitStep("Opening $q...")
                val (ok, app) = appRegistry.launch(q)
                if (ok && app != null) {
                    val landed = a11y.waitForPackageReady(app.packageName, timeoutMs = 4000L)
                    state.markAppRootHash(landed.screenHash)
                    Triple(true, "Opened ${app.label}", null)
                } else {
                    val fallbackOk = a11y.launchApp(q)
                    if (fallbackOk) delay(1200L)
                    Triple(fallbackOk, if (fallbackOk) "Opened $q" else "Could not find $q", null)
                }
            }
            "open_url" -> {
                val url = action.args["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                emitStep("Opening link...")
                val ok = UniversalIntents.openUrl(a11y, url)
                if (ok) delay(1200L)
                Triple(ok, "Opened URL", null)
            }
            "dial_or_call" -> {
                val target = action.args["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val resolved = vaultStore.getSnapshot().resolveContact(target)?.phone ?: target
                val mode = action.args["mode"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                emitStep("Opening dialer for $target...")
                val (ok, label) = UniversalIntents.dialOrCall(a11y, resolved, directCall = (mode == "call"), confirmedByUser = false)
                Triple(ok, label, if (ok) label else null)
            }
            "read_notifications" -> {
                val filter = action.args["app_filter"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val digest = AagnaNotificationListener.formatDigestForSpeech(filter)
                Triple(true, "Read notifications", digest)
            }
            "device_control" -> {
                val cmd = action.args["command"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val v = action.args["value"]?.jsonPrimitive?.intOrNull
                val (ok, msg) = deviceControls.execute(cmd, v)
                Triple(ok, msg, msg)
            }
            "run_routine" -> {
                val rid = action.args["routine_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val (ok, msg) = routineEngine.run(rid) { emitStep(it) }
                Triple(ok, "Routine: $rid", msg)
            }
            "remember_fact" -> {
                val cat = action.args["category"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "general" }
                val fact = action.args["fact"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (fact.isNotBlank()) memoryStore.remember(cat, fact)
                Triple(true, "Remembered fact", "Got it, I'll remember that: $fact")
            }
            "add_commitment" -> {
                val title = action.args["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val due = action.args["due_hint"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (title.isNotBlank()) commitmentStore.add(title, due, source = "Voice")
                Triple(true, "Added commitment", "Added '$title' to your commitments.")
            }
            "save_preference" -> {
                val k = action.args["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val v = action.args["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val msg = vaultStore.saveKeyValue(k, v)
                Triple(true, "Saved $k", msg)
            }
            "compose_message" -> {
                val channel = action.args["channel"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val recipient = action.args["recipient"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val body = action.args["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val subject = action.args["subject"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val resolvedRecipient = vaultStore.getSnapshot().resolveContact(recipient)?.phone ?: recipient
                when (channel) {
                    "email", "gmail" -> {
                        emitStep("Drafting email to $recipient...")
                        val ok = UniversalIntents.composeEmail(a11y, recipient, subject, body)
                        Triple(ok, "Drafted email to $recipient", if (ok) "Email draft is ready for $recipient." else null)
                    }
                    "sms" -> {
                        emitStep("Drafting SMS to $recipient...")
                        val ok = UniversalIntents.composeSms(a11y, resolvedRecipient, body)
                        Triple(ok, "Drafted SMS to $recipient", if (ok) "SMS draft is ready for $recipient." else null)
                    }
                    else -> {
                        emitStep("Opening WhatsApp for $recipient...")
                        val ok = SkillIntents.safeLaunch(a11y, SkillIntents.whatsappDraft(resolvedRecipient, body))
                        if (ok) {
                            val landed = a11y.waitForPackageReady("com.whatsapp", timeoutMs = 4500L)
                            state.markAppRootHash(landed.screenHash)
                            val holdAction = PlannedAction("tap_text", buildJsonObject { put("text", "Send") }, "Send WhatsApp to $recipient: $body")
                            val verdict = SafetyVerdict(SafetyDecision.HARD_PAUSE, "Confirm WhatsApp Send", 0.96)
                            pendingHold = PendingSafetyHold(holdAction, verdict, landed.screenHash, userGoal, langCode)
                            onSafetyHold(pendingHold!!)
                            onSpeak(LocalizedCopy.confirmPrompt(langCode, "WhatsApp message to $recipient"), false)
                            return Triple(true, "Drafted WhatsApp to $recipient", null)
                        }
                        Triple(false, "WhatsApp contact not found", null)
                    }
                }
            }
            "open_maps" -> {
                val rawDest = action.args["destination"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val dest = vaultStore.getSnapshot().resolvePlace(rawDest)?.address ?: rawDest
                val mode = action.args["mode"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                emitStep("Opening Maps for $dest...")
                val ok = if (mode == "search") {
                    UniversalIntents.openUrl(a11y, "geo:0,0?q=${android.net.Uri.encode(dest)}")
                } else {
                    SkillIntents.safeLaunch(a11y, SkillIntents.mapsNavigate(dest))
                }
                Triple(ok, "Maps: $dest", if (ok) "Opened Google Maps for $dest." else null)
            }
            "create_calendar_event" -> {
                val title = action.args["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val offsetMin = action.args["start_offset_minutes"]?.jsonPrimitive?.intOrNull ?: 60
                val loc = action.args["location"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val desc = action.args["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val beginMs = System.currentTimeMillis() + offsetMin * 60_000L
                val ok = UniversalIntents.createCalendarEvent(a11y, title, beginMs, beginMs + 3_600_000L, loc, desc)
                Triple(ok, "Calendar: $title", if (ok) "Calendar event '$title' is ready to save." else null)
            }
            "set_alarm_or_timer" -> {
                val kind = action.args["kind"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val label = action.args["label"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Aagna" }
                val ok = if (kind == "timer") {
                    val secs = action.args["seconds"]?.jsonPrimitive?.intOrNull ?: 60
                    SkillIntents.safeLaunch(a11y, SkillIntents.setTimer(secs, label))
                } else {
                    val h = action.args["hour"]?.jsonPrimitive?.intOrNull ?: 7
                    val m = action.args["minute"]?.jsonPrimitive?.intOrNull ?: 0
                    SkillIntents.safeLaunch(a11y, SkillIntents.setAlarm(h, m, label))
                }
                Triple(ok, "Set $kind", if (ok) "Done! Your $kind is set." else null)
            }
            "youtube_play" -> {
                val q = action.args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                emitStep("Searching YouTube for '$q'...")
                val launched = SkillIntents.safeLaunch(a11y, SkillIntents.youtubeSearch(q)) { SkillIntents.youtubeSearchBrowserFallback(q) }
                if (!launched) return Triple(false, "YouTube not found", null)
                val landed = a11y.waitForPackageReady("com.google.android.youtube", timeoutMs = 4500L)
                state.markAppRootHash(landed.screenHash)
                delay(700L)
                emitStep("Playing top result...")
                val (tapped, title) = a11y.tapFirstOrganicYouTubeVideo(q)
                Triple(tapped, "Playing $title", if (tapped) "Playing $q on YouTube." else null)
            }
            "music_play" -> {
                val q = action.args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val ok = SkillIntents.safeLaunch(a11y, SkillIntents.musicPlayFromSearch(q))
                Triple(ok, "Music: $q", if (ok) "Playing $q." else null)
            }
            "tap_node" -> {
                val id = action.args["id"]?.jsonPrimitive?.intOrNull ?: -1
                val (ok, label) = a11y.tapNodeById(id)
                Triple(ok, label, null)
            }
            "long_press_node" -> {
                val id = action.args["id"]?.jsonPrimitive?.intOrNull ?: -1
                val (ok, label) = a11y.longPressNodeById(id)
                Triple(ok, label, null)
            }
            "type_into_node" -> {
                val id = action.args["id"]?.jsonPrimitive?.intOrNull ?: -1
                val text = action.args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val submit = action.args["submit"]?.jsonPrimitive?.booleanOrNull ?: false
                val (ok, label) = a11y.typeIntoNodeById(id, text, submit)
                Triple(ok, label, null)
            }
            "scroll" -> {
                val dir = action.args["direction"]?.jsonPrimitive?.contentOrNull ?: "down"
                val nodeId = action.args["node_id"]?.jsonPrimitive?.intOrNull
                val ok = a11y.scrollNodeById(nodeId, dir)
                Triple(ok, "Scrolled $dir", null)
            }
            "swipe" -> {
                val x1 = action.args["start_x"]?.jsonPrimitive?.floatOrNull ?: 0.5f
                val y1 = action.args["start_y"]?.jsonPrimitive?.floatOrNull ?: 0.75f
                val x2 = action.args["end_x"]?.jsonPrimitive?.floatOrNull ?: 0.5f
                val y2 = action.args["end_y"]?.jsonPrimitive?.floatOrNull ?: 0.25f
                val ok = a11y.swipeNormalized(x1, y1, x2, y2)
                Triple(ok, "Swiped screen", null)
            }
            "press_key" -> {
                val key = action.args["key"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val ok = when (key) {
                    "home" -> a11y.keyHome()
                    "recents" -> a11y.keyRecents()
                    else -> a11y.keyBack()
                }
                Triple(ok, "Pressed $key", null)
            }
            "save_fact" -> {
                val k = action.args["key"]?.jsonPrimitive?.contentOrNull.orEmpty().take(24)
                val v = action.args["value"]?.jsonPrimitive?.contentOrNull.orEmpty().take(48)
                if (k.isNotBlank() && v.isNotBlank()) {
                    workingMemory[k] = v
                    onMemoryUpdate(workingMemory.toMap())
                }
                Triple(true, "Saved $k = $v", null)
            }
            "web_search" -> {
                val q = action.args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                emitStep("Searching web for '$q'...")
                val results = webSearchTool.search(q, maxResults = 5)
                if (results.isEmpty()) {
                    return Triple(false, "No web results for $q", "I couldn't fetch web results right now.")
                }
                val corpus = results.joinToString("\n\n") { "${it.title}\n${it.snippet}\n${it.url}" }
                emitStep("Synthesizing explanation...")
                val (spoken, detailed) = summarizer.summarizeText(config.sarvamApiKey, corpus, userGoal, langCode)
                historyStore.add(SummaryEntry(kind = "Search", title = q.take(64), body = detailed, spokenSummary = spoken))
                Triple(true, "Explained '$q'", spoken)
            }
            "summarize_screen" -> {
                val question = action.args["question"]?.jsonPrimitive?.contentOrNull ?: userGoal
                val maxScreens = (action.args["max_screens"]?.jsonPrimitive?.intOrNull ?: 4).coerceIn(1, 8)
                emitStep("Reading up to $maxScreens screens...")
                val corpus = a11y.captureMultiScreenCorpus(maxScreens)
                if (corpus.isBlank()) {
                    return Triple(false, "No readable text found", "There is no readable text on this screen.")
                }
                emitStep("Summarizing with Sarvam AI...")
                val (spoken, detailed) = summarizer.summarizeText(config.sarvamApiKey, corpus, question, langCode)
                historyStore.add(SummaryEntry(kind = "Screen", title = question.take(64), body = detailed, spokenSummary = spoken))
                Triple(true, "Summarized screen", spoken)
            }
            "record_audio" -> {
                val recAct = action.args["action"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val label = action.args["label"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Voice Note" }
                onRecordCommand(recAct, label)
                val msg = if (recAct == "stop") "Stopped recording and summarizing now." else "Recording started for $label."
                Triple(true, "Recording: $recAct", msg)
            }
            else -> {
                val ms = (action.args["ms"]?.jsonPrimitive?.intOrNull ?: 600).coerceIn(200, 2000).toLong()
                delay(ms)
                Triple(true, "", null)
            }
        }
    }

    suspend fun confirmAndExecutePending(): Boolean {
        val hold = pendingHold ?: return false
        pendingHold = null
        val ok = when (hold.action.toolName) {
            "reply_notification" -> {
                val sender = hold.action.args["sender_or_app"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val msg = hold.action.args["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val (sent, summary) = AagnaNotificationListener.sendDirectReply(context, sender, msg)
                onStatus(summary)
                sent
            }
            "dial_or_call" -> {
                val target = hold.action.args["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val resolved = vaultStore.getSnapshot().resolveContact(target)?.phone ?: target
                UniversalIntents.dialOrCall(context, resolved, directCall = true, confirmedByUser = true).first
            }
            "tap_node" -> {
                val a11y = AagnaAccessibilityService.instance ?: return false
                val id = hold.action.args["id"]?.jsonPrimitive?.intOrNull ?: -1
                a11y.tapNodeById(id).first
            }
            "tap_text" -> {
                val a11y = AagnaAccessibilityService.instance ?: return false
                a11y.tapText(hold.action.args["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }
            else -> false
        }
        onSpeak(if (ok) LocalizedCopy.done(hold.langCode) else LocalizedCopy.handoff(hold.langCode), false)
        return ok
    }

    companion object {
        private val FAST_SAFE_TOOLS = setOf(
            "open_app", "open_maps", "create_calendar_event", "set_alarm_or_timer",
            "youtube_play", "music_play", "read_notifications", "device_control",
            "run_routine", "save_preference", "remember_fact", "add_commitment", "scroll", "swipe", "press_key",
            "save_fact", "web_search", "summarize_screen", "record_audio", "wait", "done"
        )

        private val HIGH_RISK_COMMIT_REGEX = Regex(
            """\b(place\s*order|pay(\s*now|\s*₹|\s*rs)?|proceed\s*to\s*pay|confirm\s*(&\s*)?order|complete\s*payment|make\s*payment|swipe\s*to\s*pay|slide\s*to\s*pay|buy\s*now|book\s*(ride|cab|auto|bike|now|tickets?|flight|train|hotel)|confirm\s*(booking|ride|pickup|seats?|ticket)|request\s*(ride|uber|ola|rapido)|call\s*now|send(\s*(message|sms|email|now|whatsapp))?|delete(\s*forever|\s*account)?|uninstall|cancel\s*order|transfer|withdraw)\b""",
            RegexOption.IGNORE_CASE
        )

        private val SAFE_COMMERCE_REGEX = Regex(
            """\b(add(\s*to\s*cart|\s*item)?|view\s*cart|cart|search|filter|sort|skip|no\s*thanks|close|dismiss|select\s*seat|continue|next|apply)\b""",
            RegexOption.IGNORE_CASE
        )

        private val AMBIGUOUS_COMMIT_REGEX = Regex(
            """\b(confirm|submit|proceed|checkout|order|book|send|pay|remove|clear)\b""",
            RegexOption.IGNORE_CASE
        )
    }
}
