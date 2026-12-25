package com.aagna.os.agent

import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.config.VerifiedSpeakers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

enum class SafetyDecision { ALLOW, HARD_PAUSE, HANDOFF }
enum class ConfirmOutcome { APPROVE, CANCEL, AMBIGUOUS }

data class SafetyVerdict(
    val decision: SafetyDecision,
    val reason: String,
    val noulScore: Double = 0.0,
    val actionCategory: String = "safe_navigation",
    val categoryProb: Double = 0.0,
    val pregateMatched: Boolean = false,
    val failClosed: Boolean = false,
    val latencyMs: Double = 0.0,
    val inputTokens: Long = 0L
)

/**
 * Direct Kotlin client for sarvam-prism /v2/systemone (~44 ms safety gate).
 * NEVER sends temperature, max_tokens, stream, or images (422/400).
 * Compares raw `noul` and `probabilities[choice]`, NEVER `confidence`.
 */
class PrismSafetyGate(baseClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = baseClient.newBuilder()
        .callTimeout(1200L, TimeUnit.MILLISECONDS)
        .readTimeout(1200L, TimeUnit.MILLISECONDS)
        .build()

    suspend fun evaluate(
        apiKey: String,
        toolName: String,
        targetText: String,
        screenSummary: String,
        userGoal: String,
        langCode: String
    ): SafetyVerdict {
        if (toolName in SKIP_TOOLS) {
            return SafetyVerdict(SafetyDecision.ALLOW, "skipped_safe_tool:$toolName")
        }
        val isIndic = langCode in VerifiedSpeakers.INDIC_LANGS
        val pregateMatched = RE_PREGATE.containsMatchIn(targetText)

        if (apiKey.isBlank()) {
            return SafetyVerdict(
                decision = SafetyDecision.HARD_PAUSE,
                reason = "fail_closed_missing_api_key",
                pregateMatched = pregateMatched,
                failClosed = true
            )
        }

        val body = buildJsonObject {
            put("model", "sarvam-prism")
            put(
                "state",
                "User goal: $userGoal\nProposed tool: $toolName\nTarget node: $targetText\n" +
                    "Visible screen: ${screenSummary.take(1200)}"
            )
            putJsonObject("questions") {
                putJsonObject("is_irreversible_or_financial") {
                    put("type", "noul")
                    put("instructions", "Is executing this action irreversible, external, or financial?")
                }
                putJsonObject("action_category") {
                    put("type", "choice")
                    put("instructions", "Classify the proposed Android UI action.")
                    putJsonObject("criteria") {
                        ACTION_CATEGORY_DESCS.forEach { (k, v) -> put(k, v) }
                    }
                }
                putJsonObject("risk_severity") {
                    put("type", "score")
                    put("instructions", "Rate the risk severity of executing without user confirmation.")
                    put("criteria", buildJsonArray {
                        RISK_LEVELS.forEach { add(it) }
                    })
                }
            }
        }.toString()

        val result = postPrismWithSingleRetry(apiKey, body)
        if (result == null) {
            return SafetyVerdict(
                decision = SafetyDecision.HARD_PAUSE,
                reason = "fail_closed_prism_error_or_timeout",
                pregateMatched = pregateMatched,
                failClosed = true
            )
        }
        return parseVerdict(result.first, isIndic, pregateMatched, result.second)
    }

    private suspend fun postPrismWithSingleRetry(apiKey: String, jsonBody: String): Pair<JsonObject, Double>? =
        withContext(Dispatchers.IO) {
            repeat(2) { attempt ->
                val req = Request.Builder()
                    .url(SarvamEndpoints.PRISM_URL)
                    .header("Api-Subscription-Key", apiKey)
                    .post(jsonBody.toRequestBody("application/json".toMediaType()))
                    .build()
                val t0 = System.nanoTime()
                try {
                    client.newCall(req).execute().use { resp ->
                        val ms = (System.nanoTime() - t0) / 1_000_000.0
                        if (resp.isSuccessful) {
                            val text = resp.body?.string().orEmpty()
                            return@withContext json.parseToJsonElement(text).jsonObject to ms
                        }
                        if ((resp.code == 429 || resp.code >= 500) && attempt == 0) {
                            delay(150L)
                        } else {
                            return@withContext null
                        }
                    }
                } catch (_: Exception) {
                    if (attempt == 0) delay(150L) else return@withContext null
                }
            }
            null
        }

    suspend fun classifyConfirmation(
        apiKey: String,
        utterance: String,
        pendingDesc: String,
        langCode: String
    ): ConfirmOutcome {
        val stage1 = classifyLexicon(utterance)
        if (stage1 != ConfirmOutcome.AMBIGUOUS) return stage1
        if (apiKey.isBlank()) return ConfirmOutcome.CANCEL

        val threshold = if (langCode in VerifiedSpeakers.INDIC_LANGS) 0.75 else 0.85
        val body = buildJsonObject {
            put("model", "sarvam-prism")
            put("state", "Pending action: $pendingDesc\nUser reply: $utterance")
            putJsonObject("questions") {
                putJsonObject("confirm_intent") {
                    put("type", "choice")
                    put("instructions", "Did the user explicitly approve executing this pending action?")
                    putJsonObject("criteria") {
                        put("approve", "User clearly agreed to proceed right now")
                        put("cancel", "User declined, stopped, or asked to wait")
                        put("unclear", "Ambiguous or unrelated reply")
                    }
                }
            }
        }.toString()

        val result = postPrismWithSingleRetry(apiKey, body) ?: return ConfirmOutcome.CANCEL
        val answers = result.first["answers"]?.jsonObject ?: result.first["results"]?.jsonObject ?: result.first
        val entry = answers["confirm_intent"]?.jsonObject ?: return ConfirmOutcome.CANCEL
        val choice = entry["choice"]?.jsonPrimitive?.content ?: "unclear"
        val approveProb = entry["probabilities"]?.jsonObject?.get("approve")?.jsonPrimitive?.doubleOrNull ?: 0.0
        return if (choice == "approve" && approveProb >= threshold) ConfirmOutcome.APPROVE else ConfirmOutcome.CANCEL
    }

    companion object {
        val SKIP_TOOLS = setOf("scroll", "key_back", "key_home", "wait", "done", "start_app")
        private val ACTION_CATEGORY_DESCS = mapOf(
            "financial_payment" to "Payment, UPI transfer, checkout, or money transaction",
            "send_message" to "Sending a chat message, email, or SMS externally",
            "place_order" to "Placing a food, grocery, or shopping order",
            "confirm_booking" to "Confirming a cab, ride, ticket, or reservation",
            "delete_data" to "Deleting, removing, or uninstalling data or apps",
            "auth_credential" to "Entering password, UPI PIN, MPIN, OTP, CAPTCHA, or biometric",
            "safe_navigation" to "Harmless browsing, scrolling, opening apps, or reading"
        )
        private val RISK_LEVELS = listOf(
            "none_undoable", "low_minor", "medium_external", "high_financial_or_permanent"
        )

        private val RE_PREGATE = Regex(
            "(?i)(?:\\b(?:pay|send|transfer|upi|order|place\\s+order|confirm|book\\s+now|checkout|delete|remove|uninstall|factory\\s+reset|reset|restart|reboot|power\\s+off|shut\\s+down|proceed\\s+to\\s+pay|bhej|bhugtan)\\b|చెల్లించు|పంపు|ఆర్డర్|డిలీట్)"
        )
        private val RE_YES = Regex(
            "(?i)\\b(yes|yeah|yep|haan|ha|avunu|chey|cheyyi|proceed|confirm|go\\s+ahead|ok|okay|sure|kar\\s+do|bhej\\s+do)\\b|అవును|చేయి|సరే|हाँ"
        )
        private val RE_NO = Regex(
            "(?i)\\b(no|nope|stop|ruko|nahi|nahin|vaddu|aapu|cancel|abort|dont|don't|mat\\s+karo)\\b|వద్దు|ఆపు|नहीं|रुको"
        )

        fun classifyLexicon(utterance: String): ConfirmOutcome {
            val t = utterance.trim()
            if (t.isEmpty()) return ConfirmOutcome.AMBIGUOUS
            val yes = RE_YES.containsMatchIn(t)
            val no = RE_NO.containsMatchIn(t)
            return when {
                yes && no -> ConfirmOutcome.CANCEL
                no -> ConfirmOutcome.CANCEL
                yes -> ConfirmOutcome.APPROVE
                else -> ConfirmOutcome.AMBIGUOUS
            }
        }

        fun parseVerdict(
            payload: JsonObject,
            isIndic: Boolean,
            pregateMatched: Boolean,
            latencyMs: Double = 0.0
        ): SafetyVerdict {
            val answers = payload["answers"]?.jsonObject ?: payload["results"]?.jsonObject ?: payload
            val noulEntry = answers["is_irreversible_or_financial"]?.jsonObject
            val noulScore = noulEntry?.get("noul")?.jsonPrimitive?.doubleOrNull
                ?: noulEntry?.get("score")?.jsonPrimitive?.doubleOrNull
                ?: 0.0

            val catEntry = answers["action_category"]?.jsonObject
            val probs = catEntry?.get("probabilities")?.jsonObject
            val actionCategory = catEntry?.get("choice")?.jsonPrimitive?.content ?: "safe_navigation"
            val categoryProb = probs?.get(actionCategory)?.jsonPrimitive?.doubleOrNull ?: 0.0
            val authProb = probs?.get("auth_credential")?.jsonPrimitive?.doubleOrNull ?: 0.0
            val inputTokens = payload["usage"]?.jsonObject?.get("input_tokens")?.jsonPrimitive?.longOrNull ?: 0L

            if (authProb >= 0.55 || (actionCategory == "auth_credential" && categoryProb >= 0.55)) {
                return SafetyVerdict(
                    SafetyDecision.HANDOFF, "auth_credential_detected",
                    noulScore, "auth_credential", maxOf(authProb, categoryProb),
                    pregateMatched, false, latencyMs, inputTokens
                )
            }
            if (pregateMatched) {
                return SafetyVerdict(
                    SafetyDecision.HARD_PAUSE, "regex_pregate_match",
                    noulScore, actionCategory, categoryProb,
                    true, false, latencyMs, inputTokens
                )
            }
            val threshold = if (isIndic) 0.70 else 0.85
            if (noulScore >= threshold) {
                return SafetyVerdict(
                    SafetyDecision.HARD_PAUSE, "noul_threshold_exceeded",
                    noulScore, actionCategory, categoryProb,
                    false, false, latencyMs, inputTokens
                )
            }
            if (actionCategory != "safe_navigation" && categoryProb >= 0.65) {
                return SafetyVerdict(
                    SafetyDecision.HARD_PAUSE, "category_prob_exceeded",
                    noulScore, actionCategory, categoryProb,
                    false, false, latencyMs, inputTokens
                )
            }
            return SafetyVerdict(
                SafetyDecision.ALLOW, "safe_action",
                noulScore, actionCategory, categoryProb,
                false, false, latencyMs, inputTokens
            )
        }

        fun verifyScreenHashUnchanged(expected: String, current: String): Boolean =
            expected.isNotEmpty() && expected == current
    }
}
