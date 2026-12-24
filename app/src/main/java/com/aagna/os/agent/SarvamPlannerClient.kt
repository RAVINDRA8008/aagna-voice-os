package com.aagna.os.agent

import com.aagna.os.accessibility.PrunedScreen
import com.aagna.os.config.SarvamEndpoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class PlannedAction(
    val toolName: String,
    val args: JsonObject,
    val screenHash: String,
    val targetText: String = "",
    val latencyMs: Double = 0.0,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val validationError: String? = null
)

/** Direct Kotlin client for sarvam-105b strict 9-tool JSON planner. */
class SarvamPlannerClient(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    private val systemPrompt = """
        You are Aagna, a fast, deterministic Android UI agent.
        Rules:
        1. Call EXACTLY ONE tool per turn.
        2. TO OPEN AN APP: ALWAYS call start_app with the exact package name (never tap a home screen icon that matches a search word!).
           Known packages:
           - YouTube: com.google.android.youtube
           - WhatsApp: com.whatsapp
           - Instagram: com.instagram.android
           - Swiggy: in.swiggy.android
           - Blinkit: com.grofers.customerapp
           - Zomato: com.application.zomato
           - Uber: com.ubercab
           - Ola: com.olacabs.customer
           - Spotify: com.spotify.music
           - Chrome: com.android.chrome
           - Maps: com.google.android.apps.maps
           - PhonePe: com.phonepe.app
           - GPay: com.google.android.apps.nbu.paisa.user
           - Paytm: net.one97.paytm
           - Settings: com.android.settings
           - Camera: com.android.camera
        3. Check PACKAGE: before searching. If the user asked to open YouTube and search for "OM songs", FIRST call start_app("com.google.android.youtube") — NEVER tap an unrelated app named "OM".
        4. ZERO HALLUCINATION: for tap_text/tap_xy/type_text, target only nodes explicitly listed in NODES.
        5. Prefer tap_text over tap_xy whenever text matches a visible node.
        6. For searching, tap the Search icon/field first; once editable/focused, call type_text with press_enter=true.
        7. Never claim success without next-turn visual proof on screen.
        8. Strictly obey RECOVERY_HINT if provided.
    """.trimIndent()

    private fun toolSchema(name: String, desc: String, props: JsonObject, required: List<String>) =
        buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", desc)
                put("strict", true)
                putJsonObject("parameters") {
                    put("type", "object")
                    put("properties", props)
                    put("required", buildJsonArray { required.forEach { add(it) } })
                    put("additionalProperties", false)
                }
            }
        }

    private val strictTools = buildJsonArray {
        add(toolSchema("start_app", "Launch an Android app by package name.",
            buildJsonObject { putJsonObject("package") { put("type", "string") } }, listOf("package")))
        add(toolSchema("tap_text", "Tap a visible node matching exact text.",
            buildJsonObject {
                putJsonObject("text") { put("type", "string") }
                putJsonObject("node_id") { put("type", "integer") }
            }, listOf("text", "node_id")))
        add(toolSchema("tap_xy", "Tap screen coordinates inside a known node.",
            buildJsonObject {
                putJsonObject("x") { put("type", "integer") }
                putJsonObject("y") { put("type", "integer") }
                putJsonObject("node_id") { put("type", "integer") }
            }, listOf("x", "y", "node_id")))
        add(toolSchema("type_text", "Type text into a focused editable field.",
            buildJsonObject {
                putJsonObject("text") { put("type", "string") }
                putJsonObject("node_id") { put("type", "integer") }
                putJsonObject("press_enter") { put("type", "boolean") }
            }, listOf("text", "node_id", "press_enter")))
        add(toolSchema("scroll", "Scroll up or down.",
            buildJsonObject {
                putJsonObject("direction") {
                    put("type", "string")
                    put("enum", buildJsonArray { add("up"); add("down") })
                }
            }, listOf("direction")))
        add(toolSchema("key_back", "Press Android Back.", buildJsonObject {}, emptyList()))
        add(toolSchema("key_home", "Press Android Home.", buildJsonObject {}, emptyList()))
        add(toolSchema("wait", "Wait briefly for animations.",
            buildJsonObject { putJsonObject("ms") { put("type", "integer") } }, listOf("ms")))
        add(toolSchema("done", "Finish or hand off to user.",
            buildJsonObject {
                putJsonObject("status") {
                    put("type", "string")
                    put("enum", buildJsonArray { add("success"); add("handoff"); add("failed") })
                }
                putJsonObject("handoff_reason") { put("type", "string") }
                putJsonObject("summary") { put("type", "string") }
            }, listOf("status", "handoff_reason", "summary")))
    }

    suspend fun planNext(
        apiKey: String,
        userGoal: String,
        screen: PrunedScreen,
        history: List<String>,
        recoveryHint: String = ""
    ): PlannedAction = withContext(Dispatchers.IO) {
        val userPrompt = buildString {
            appendLine("GOAL: $userGoal")
            appendLine("PACKAGE: ${screen.packageName} SCREEN_HASH: ${screen.screenHash} IME_OPEN: ${screen.imeOpen}")
            appendLine("HISTORY: ${history.takeLast(6).joinToString(", ").ifEmpty { "none" }}")
            appendLine("RECOVERY_HINT: ${recoveryHint.ifEmpty { "none" }}")
            appendLine("NODES (idx|FLAGS|TEXT|RES_ID|x1,y1,x2,y2):")
            append(screen.compactText.ifEmpty { "(empty)" })
        }

        val body = buildJsonObject {
            put("model", "sarvam-105b")
            put("reasoning_effort", "low")
            put("temperature", 0.1)
            put("max_tokens", 1536) // never <768 because reasoning_content counts toward max_tokens
            put("tool_choice", "required")
            put("parallel_tool_calls", false)
            put("tools", strictTools)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", systemPrompt) })
                add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
            })
        }.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Api-Subscription-Key", apiKey)
            .post(body)
            .build()

        val t0 = System.nanoTime()
        httpClient.newCall(req).execute().use { resp ->
            val latencyMs = (System.nanoTime() - t0) / 1_000_000.0
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return@withContext PlannedAction(
                    toolName = "done",
                    args = buildJsonObject {
                        put("status", "failed")
                        put("handoff_reason", "planner_http_${resp.code}")
                        put("summary", "Planner request failed (HTTP ${resp.code}).")
                    },
                    screenHash = screen.screenHash,
                    latencyMs = latencyMs,
                    validationError = "HTTP ${resp.code}"
                )
            }
            val data = json.parseToJsonElement(raw).jsonObject
            val usage = data["usage"]?.jsonObject
            val inTok = usage?.get("prompt_tokens")?.jsonPrimitive?.longOrNull ?: 0L
            val outTok = usage?.get("completion_tokens")?.jsonPrimitive?.longOrNull ?: 0L
            val cachedTok = usage?.get("prompt_tokens_details")?.jsonObject
                ?.get("cached_tokens")?.jsonPrimitive?.longOrNull ?: 0L

            val msg = data["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            val tc = msg?.get("tool_calls")?.jsonArray?.firstOrNull()?.jsonObject
                ?: return@withContext PlannedAction(
                    toolName = "done",
                    args = buildJsonObject {
                        put("status", "failed")
                        put("handoff_reason", "no_tool_call")
                        put("summary", "Planner returned no tool call.")
                    },
                    screenHash = screen.screenHash,
                    latencyMs = latencyMs,
                    inputTokens = inTok,
                    outputTokens = outTok
                )

            val fn = tc["function"]?.jsonObject
            val toolName = fn?.get("name")?.jsonPrimitive?.content ?: ""
            val argsStr = fn?.get("arguments")?.jsonPrimitive?.content ?: "{}"
            val args = json.parseToJsonElement(argsStr).jsonObject

            validateAction(
                PlannedAction(
                    toolName = toolName,
                    args = args,
                    screenHash = screen.screenHash,
                    targetText = args["text"]?.jsonPrimitive?.content ?: "",
                    latencyMs = latencyMs,
                    inputTokens = inTok,
                    outputTokens = outTok,
                    cachedTokens = cachedTok
                ),
                screen
            )
        }
    }

    private fun validateAction(action: PlannedAction, screen: PrunedScreen): PlannedAction {
        if (action.toolName in setOf("scroll", "key_back", "key_home", "wait", "done", "start_app")) {
            return action
        }
        val nodeId = action.args["node_id"]?.jsonPrimitive?.intOrNull ?: return action
        val node = screen.nodeById(nodeId)
            ?: return action.copy(validationError = "node_id $nodeId missing on screen ${screen.screenHash}")
        if (action.toolName == "tap_xy") {
            val x = action.args["x"]?.jsonPrimitive?.intOrNull ?: -1
            val y = action.args["y"]?.jsonPrimitive?.intOrNull ?: -1
            if (x !in (node.left - 8)..(node.right + 8) || y !in (node.top - 8)..(node.bottom + 8)) {
                return action.copy(validationError = "tap_xy ($x,$y) outside node $nodeId bounds ±8px")
            }
        }
        if (action.toolName == "type_text" && !node.editable) {
            return action.copy(validationError = "type_text targeted non-editable node $nodeId")
        }
        return action.copy(targetText = node.text.ifEmpty { action.targetText })
    }
}
