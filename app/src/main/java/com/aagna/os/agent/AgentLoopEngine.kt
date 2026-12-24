package com.aagna.os.agent

import com.aagna.os.accessibility.AagnaAccessibilityService
import com.aagna.os.accessibility.PrunedScreen
import com.aagna.os.config.AagnaConfig
import com.aagna.os.config.CostTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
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

/** Max-12-step stuck-loop recovery state machine (pure JVM testable). */
class LoopRecoveryState {
    var stepCount = 0
        private set
    var consecutiveWaits = 0
        private set
    var sameHashCount = 0
        private set
    var scrollAttempts = 0
        private set
    private var lastHash = ""
    private var imeDismissed = false
    private var tapXyRetried = false
    private var modalDismissed = false
    private var backRetried = false
    val history = mutableListOf<String>()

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
        if (lastTool == "tap_text" && lastFailed && fallbackX != null && fallbackY != null && !tapXyRetried) {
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
        if (!backRetried && (lastFailed || sameHashCount >= MAX_SAME_HASH)) {
            backRetried = true
            return RecoveryAction("key_back", reason = "recovery_key_back_once")
        }
        if (lastFailed || sameHashCount >= MAX_SAME_HASH) {
            return RecoveryAction("handoff", reason = "UNRECOVERABLE_STUCK_LOOP")
        }
        return RecoveryAction("none")
    }

    companion object {
        const val MAX_STEPS = 12
        const val MAX_SAME_HASH = 2
        const val MAX_SCROLLS = 3
        const val MAX_WAITS = 2
    }
}

/** Coordinates the standalone in-process Accessibility + Sarvam agent loop. */
class AgentLoopEngine(
    private val config: AagnaConfig,
    private val costTracker: CostTracker,
    private val planner: SarvamPlannerClient,
    private val buddy: SarvamBuddyClient,
    private val safetyGate: PrismSafetyGate,
    private val onStatus: (String) -> Unit,
    private val onSpeak: suspend (text: String, expressive: Boolean) -> Unit,
    private val onSafetyHold: (PendingSafetyHold) -> Unit,
    private val onHandoff: (String) -> Unit,
    private val onTelemetry: () -> Unit
) {
    @Volatile var pendingHold: PendingSafetyHold? = null

    suspend fun runGoal(
        scope: CoroutineScope,
        userGoal: String,
        langCode: String,
        turnId: Long,
        isCurrentTurn: (Long) -> Boolean
    ) {
        val a11y = AagnaAccessibilityService.instance
        if (a11y == null) {
            onHandoff("Enable Aagna Accessibility Service in Settings first.")
            return
        }

        val state = LoopRecoveryState()
        var recoveryHint = ""

        while (isCurrentTurn(turnId)) {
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

            val cancelBuddy = AtomicBoolean(false)
            scope.launch {
                buddy.generateAndMaybeSpeak(
                    apiKey = config.sarvamApiKey,
                    userGoal = userGoal,
                    currentApp = screen.packageName,
                    langCode = langCode,
                    turnId = turnId,
                    isCurrentTurn = isCurrentTurn,
                    cancelled = cancelBuddy,
                    onSpeak = { txt -> onSpeak(txt, false) }
                )
            }

            val action = planner.planNext(config.sarvamApiKey, userGoal, screen, state.history, recoveryHint)
            costTracker.recordLlm(action.inputTokens, action.outputTokens, action.cachedTokens, action.latencyMs)
            onTelemetry()

            if (action.toolName == "done") {
                cancelBuddy.set(true)
                val summary = action.args["summary"]?.jsonPrimitive?.content ?: "Done."
                val status = action.args["status"]?.jsonPrimitive?.content ?: "success"
                if (status == "handoff") {
                    onHandoff(summary)
                } else {
                    onStatus(summary)
                    onSpeak(summary, true)
                }
                return
            }

            val verdict = safetyGate.evaluate(
                apiKey = config.sarvamApiKey,
                toolName = action.toolName,
                targetText = action.targetText.ifEmpty { action.args.toString() },
                screenSummary = screen.compactText,
                userGoal = userGoal,
                langCode = langCode
            )
            costTracker.recordPrism(verdict.inputTokens, verdict.latencyMs)
            onTelemetry()

            if (verdict.decision == SafetyDecision.HANDOFF) {
                cancelBuddy.set(true)
                onHandoff(LocalizedCopy.handoff(langCode))
                onSpeak(LocalizedCopy.handoff(langCode), false)
                return
            }

            if (verdict.decision == SafetyDecision.HARD_PAUSE) {
                cancelBuddy.set(true)
                val hold = PendingSafetyHold(action, verdict, screen.screenHash, userGoal, langCode)
                pendingHold = hold
                onSafetyHold(hold)
                onSpeak(LocalizedCopy.safetyHold(langCode, action.targetText.ifEmpty { action.toolName }), false)
                return
            }

            cancelBuddy.set(true)
            onStatus("${action.toolName}: ${action.targetText.take(22)}")
            val ok = executeAction(a11y, action, screen)
            state.recordStep(action.toolName, screen.screenHash)

            val rec = state.nextRecovery(screen, lastTool = action.toolName, lastFailed = !ok)
            if (rec.kind == "handoff") {
                onHandoff(rec.reason)
                onSpeak("Handing over to you: ${rec.reason}.", false)
                return
            }
            recoveryHint = if (rec.kind != "none") rec.reason else ""
        }
    }

    suspend fun confirmAndExecutePending(): Boolean {
        val hold = pendingHold ?: return false
        pendingHold = null
        val a11y = AagnaAccessibilityService.instance ?: return false
        val current = a11y.readPrunedScreen()
        if (!PrismSafetyGate.verifyScreenHashUnchanged(hold.screenHash, current.screenHash)) {
            onStatus("Screen changed — please retry command.")
            return false
        }
        onStatus("Confirmed: ${hold.action.toolName}")
        return executeAction(a11y, hold.action, current)
    }

    private suspend fun executeAction(
        a11y: AagnaAccessibilityService,
        action: PlannedAction,
        screen: PrunedScreen
    ): Boolean {
        val ok = when (action.toolName) {
            "start_app" -> {
                val rawPkg = action.args["package"]?.jsonPrimitive?.content ?: ""
                val resolved = com.aagna.os.accessibility.AppResolver.resolvePackage(rawPkg, a11y) ?: rawPkg
                a11y.startApp(resolved)
            }
            "tap_text" -> a11y.tapText(
                action.args["text"]?.jsonPrimitive?.content ?: "",
                action.args["node_id"]?.jsonPrimitive?.intOrNull,
                screen
            )
            "tap_xy" -> a11y.tapXY(
                action.args["x"]?.jsonPrimitive?.intOrNull ?: 0,
                action.args["y"]?.jsonPrimitive?.intOrNull ?: 0
            )
            "type_text" -> a11y.typeText(
                action.args["text"]?.jsonPrimitive?.content ?: "",
                action.args["node_id"]?.jsonPrimitive?.intOrNull,
                screen,
                action.args["press_enter"]?.jsonPrimitive?.content == "true"
            )
            "scroll" -> a11y.scroll(action.args["direction"]?.jsonPrimitive?.content ?: "down")
            "key_back" -> a11y.keyBack()
            "key_home" -> a11y.keyHome()
            "wait" -> {
                delay((action.args["ms"]?.jsonPrimitive?.intOrNull ?: 400).coerceIn(100, 2000).toLong())
                true
            }
            else -> false
        }
        if (action.toolName != "wait") {
            a11y.waitForStableScreen()
        }
        return ok
    }
}
