package com.aagna.os.agent

import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.portal.MobilerunPortalClient
import com.aagna.os.portal.PortalUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Lean 10-primitive Mobilerun executor command. */
data class MobileRunStep(
    val action: String, // open_app|tap_index|tap_xy|type_text|clear_text|swipe|press_key|open_deep_link|wait|done
    val args: JsonObject,
    val thought: String = ""
)

data class MobileRunHold(
    val step: MobileRunStep,
    val verdict: SafetyVerdict,
    val stateHash: String,
    val description: String
)

/**
 * Clean Kotlin port of Mobilerun's Manager + Executor agent loop powered 100% by Sarvam AI:
 * - Executor & Manager: `sarvam-105b` (https://api.sarvam.ai/v2/chat/completions)
 * - Safety Gate: `sarvam-prism` (https://api.sarvam.ai/v2/systemone)
 * - Device Actuator & Sensor: official `MobilerunPortalClient` (127.0.0.1:8080/8081)
 *
 * Strictly lean 10-primitive contract:
 * open_app, tap_index, tap_xy, type_text, clear_text, swipe, press_key, open_deep_link, wait, done
 */
class SarvamMobileRunEngine(
    private val portal: MobilerunPortalClient,
    private val safetyGate: PrismSafetyGate,
    private val httpClient: OkHttpClient
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile var pendingHold: MobileRunHold? = null
        private set

    fun parseStepJson(raw: String): MobileRunStep {
        val s = raw.indexOf('{')
        val e = raw.lastIndexOf('}')
        if (s < 0 || e <= s) {
            return MobileRunStep("wait", buildJsonObject { put("ms", 500) }, "unparseable")
        }
        return runCatching {
            val obj = json.parseToJsonElement(raw.substring(s, e + 1)).jsonObject
            val action = obj["action"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim() ?: "wait"
            val normalized = if (action in ALLOWED_ACTIONS) action else "wait"
            val args = (obj["args"] as? JsonObject) ?: obj
            val thought = obj["thought"]?.jsonPrimitive?.contentOrNull.orEmpty()
            MobileRunStep(normalized, args, thought)
        }.getOrElse {
            MobileRunStep("wait", buildJsonObject { put("ms", 500) }, "parse_error")
        }
    }

    suspend fun runTask(
        apiKey: String,
        goal: String,
        langCode: String = "en-IN",
        maxSteps: Int = 14,
        onStatus: (String) -> Unit = {},
        onSafetyHold: (MobileRunHold) -> Unit = {}
    ): String {
        val history = mutableListOf<String>()
        var lastHash = ""
        var stuckCount = 0
        var managerHint = ""

        repeat(maxSteps) { stepIdx ->
            val state = portal.getUiState()
            if (state.rawError != null) {
                return "Mobilerun Portal error: ${state.rawError}"
            }

            if (state.stateHash == lastHash && lastHash.isNotEmpty()) {
                stuckCount++
            } else {
                stuckCount = 0
            }
            lastHash = state.stateHash

            // Stuck Detection -> Manager escalation after 2 unchanged states
            if (stuckCount >= 2) {
                onStatus("Manager planning recovery...")
                managerHint = askManager(apiKey, goal, state, history.takeLast(3))
                stuckCount = 0
            }

            val step = askExecutor(apiKey, goal, state, history.takeLast(6), managerHint)
            managerHint = ""

            if (step.action == "done") {
                return step.args["summary"]?.jsonPrimitive?.contentOrNull
                    ?: step.thought.ifBlank { "Task completed." }
            }

            val targetDesc = describeStep(step, state)
            onStatus("Step ${stepIdx + 1}: $targetDesc")

            // Mandatory sarvam-prism gate before risky actions
            if (step.action in GATED_ACTIONS) {
                val verdict = safetyGate.evaluate(
                    apiKey = apiKey,
                    toolName = step.action,
                    targetText = targetDesc,
                    screenSummary = state.toCompactPrompt(20),
                    userGoal = goal,
                    langCode = langCode
                )
                if (verdict.decision == SafetyDecision.HANDOFF) {
                    return "Sensitive screen detected. Please complete this directly on your phone."
                }
                if (verdict.decision == SafetyDecision.HARD_PAUSE) {
                    val hold = MobileRunHold(step, verdict, state.stateHash, targetDesc)
                    pendingHold = hold
                    onSafetyHold(hold)
                    return "Awaiting confirmation for: $targetDesc"
                }
            }

            val ok = executeOnPortal(step, state)
            history.add("${step.action}(${targetDesc.take(28)})=${if (ok) "ok" else "fail"}")
            delay(550L)
        }

        return "Reached max steps ($maxSteps) without completing the task."
    }

    suspend fun confirmAndResume(): String {
        val hold = pendingHold ?: return "No pending action."
        pendingHold = null
        val current = portal.getUiState()
        if (!PrismSafetyGate.verifyScreenHashUnchanged(hold.stateHash, current.stateHash)) {
            return "Screen changed before confirmation — action discarded for safety."
        }
        val ok = executeOnPortal(hold.step, current)
        return if (ok) "Executed: ${hold.description}" else "Failed to execute: ${hold.description}"
    }

    fun cancelPending() {
        pendingHold = null
    }

    private suspend fun executeOnPortal(step: MobileRunStep, state: PortalUiState): Boolean {
        return when (step.action) {
            "open_app" -> portal.launchApp(step.args["package"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "tap_index" -> {
                val idx = step.args["index"]?.jsonPrimitive?.intOrNull ?: return false
                val el = state.elementByIndex(idx) ?: return false
                portal.tap(el.centerX, el.centerY)
            }
            "tap_xy" -> {
                val x = step.args["x"]?.jsonPrimitive?.intOrNull ?: return false
                val y = step.args["y"]?.jsonPrimitive?.intOrNull ?: return false
                portal.tap(x, y)
            }
            "type_text" -> {
                val text = step.args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val clear = step.args["clear"]?.jsonPrimitive?.booleanOrNull ?: true
                val enter = step.args["press_enter"]?.jsonPrimitive?.booleanOrNull ?: false
                portal.typeText(text, clearFirst = clear, pressEnter = enter)
            }
            "clear_text" -> portal.clearText()
            "swipe" -> portal.swipe(
                step.args["x1"]?.jsonPrimitive?.intOrNull ?: 540,
                step.args["y1"]?.jsonPrimitive?.intOrNull ?: 1750,
                step.args["x2"]?.jsonPrimitive?.intOrNull ?: 540,
                step.args["y2"]?.jsonPrimitive?.intOrNull ?: 650,
                step.args["duration_ms"]?.jsonPrimitive?.intOrNull ?: 320
            )
            "press_key" -> {
                when (step.args["key"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                    "back" -> portal.globalAction(MobilerunPortalClient.GLOBAL_BACK)
                    "home" -> portal.globalAction(MobilerunPortalClient.GLOBAL_HOME)
                    "enter" -> portal.pressKey(MobilerunPortalClient.KEY_ENTER)
                    else -> false
                }
            }
            "open_deep_link" -> portal.openDeepLink(
                step.args["uri"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                step.args["package"]?.jsonPrimitive?.contentOrNull
            )
            "wait" -> {
                delay((step.args["ms"]?.jsonPrimitive?.intOrNull ?: 500).coerceIn(100, 3000).toLong())
                true
            }
            else -> false
        }
    }

    private fun describeStep(step: MobileRunStep, state: PortalUiState): String =
        when (step.action) {
            "tap_index" -> {
                val el = state.elementByIndex(step.args["index"]?.jsonPrimitive?.intOrNull ?: -1)
                el?.text?.ifBlank { el.resourceId } ?: "element"
            }
            "open_app" -> step.args["package"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "type_text" -> step.args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "open_deep_link" -> step.args["uri"]?.jsonPrimitive?.contentOrNull.orEmpty()
            else -> step.action
        }

    private suspend fun askExecutor(
        apiKey: String,
        goal: String,
        state: PortalUiState,
        history: List<String>,
        managerHint: String
    ): MobileRunStep = withContext(Dispatchers.IO) {
        val sys = """
            You are the Mobilerun Executor powered by Sarvam AI.
            Return ONLY ONE JSON object using one of these 10 actions:
            open_app, tap_index, tap_xy, type_text, clear_text, swipe, press_key, open_deep_link, wait, done.
            Format: {"thought":"short reason","action":"<name>","args":{...}}
            Rules:
            - Never tap Sponsored / Ad / Promoted items.
            - Use exact numeric index from ELEMENTS for tap_index.
            - For WhatsApp/Swiggy/YouTube/District, use exact package names.
            - Obey RECOVERY_HINT when present.
        """.trimIndent()
        val user = buildString {
            appendLine("GOAL: $goal")
            appendLine("PACKAGE: ${state.packageName} KEYBOARD: ${state.isKeyboardVisible}")
            appendLine("HISTORY: ${history.joinToString(" -> ").ifEmpty { "none" }}")
            if (managerHint.isNotBlank()) appendLine("RECOVERY_HINT: $managerHint")
            appendLine("ELEMENTS:")
            append(state.toCompactPrompt(45).ifEmpty { "(empty)" })
        }
        val reply = callSarvamChat(apiKey, "sarvam-105b", sys, user, temperature = 0.05)
        parseStepJson(reply)
    }

    private suspend fun askManager(
        apiKey: String,
        goal: String,
        state: PortalUiState,
        recentHistory: List<String>
    ): String = withContext(Dispatchers.IO) {
        val sys = "You are the Mobilerun Manager. The UI state did not change after recent actions. " +
            "Give ONE short concrete recovery instruction (scroll, dismiss modal, press back, or alternative path)."
        val user = "GOAL: $goal\nPACKAGE: ${state.packageName}\nRECENT: ${recentHistory.joinToString(" -> ")}\n" +
            "ELEMENTS:\n${state.toCompactPrompt(25)}"
        callSarvamChat(apiKey, "sarvam-105b", sys, user, temperature = 0.2).take(220)
    }

    private fun callSarvamChat(
        apiKey: String,
        model: String,
        sysPrompt: String,
        userPrompt: String,
        temperature: Double
    ): String {
        val body = buildJsonObject {
            put("model", model)
            put("temperature", temperature)
            put("reasoning_effort", "low")
            put("max_tokens", 1024)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
            })
        }.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Api-Subscription-Key", apiKey)
            .post(body)
            .build()

        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val data = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                data["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject
                    ?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }.getOrDefault("")
    }

    companion object {
        val ALLOWED_ACTIONS = setOf(
            "open_app", "tap_index", "tap_xy", "type_text", "clear_text",
            "swipe", "press_key", "open_deep_link", "wait", "done"
        )
        private val GATED_ACTIONS = setOf("tap_index", "tap_xy", "open_deep_link")
    }
}
