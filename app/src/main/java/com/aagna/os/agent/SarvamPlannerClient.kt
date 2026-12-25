package com.aagna.os.agent

import com.aagna.os.config.SarvamEndpoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class PlannedAction(
    val toolName: String,
    val args: JsonObject,
    val targetText: String = "",
    val reasoning: String = "",
    val latencyMs: Double = 0.0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0
)

/**
 * Direct Kotlin Sarvam 105B planner client (POST https://api.sarvam.ai/v2/chat/completions)
 * for Aagna Voice OS v4.0 ("Beast Mode") — 25 Orthogonal Universal OS Tools:
 * - Operates ANY installed Android app using dynamic AppRegistry + Indexed Set-of-Mark UI tree
 * - Reads & directly replies to unread notifications in background (RemoteInput)
 * - Controls hardware (torch, volume, ringer, media, lock screen, screenshot, shades)
 * - Runs multi-step Voice Routines & persists Personal Vault shortcuts
 * - Maintains cross-app Working Memory scratchpad
 */
class SarvamPlannerClient(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun toolDef(
        name: String,
        desc: String,
        props: JsonObject,
        required: List<String> = emptyList()
    ): JsonObject = buildJsonObject {
        put("type", "function")
        putJsonObject("function") {
            put("name", name)
            put("description", desc)
            putJsonObject("parameters") {
                put("type", "object")
                put("properties", props)
                if (required.isNotEmpty()) {
                    put("required", buildJsonArray { required.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                }
            }
        }
    }

    private val toolsSchema: JsonArray = buildJsonArray {
        // ---- FAST OS, HARDWARE, NOTIFICATIONS & ROUTINES ----
        add(toolDef(
            "open_app",
            "Open ANY installed Android app by name or package (Swiggy, Zomato, Blinkit, Zepto, Amazon, Flipkart, Uber, Ola, Rapido, MakeMyTrip, BookMyShow, Gmail, Chrome, Instagram, Settings, Notes, etc.).",
            buildJsonObject {
                putJsonObject("app") { put("type", "string"); put("description", "App name or package") }
            },
            listOf("app")
        ))
        add(toolDef(
            "open_url",
            "Open any web URL or deep link in browser/app (never use for UPI payment links).",
            buildJsonObject {
                putJsonObject("url") { put("type", "string") }
            },
            listOf("url")
        ))
        add(toolDef(
            "dial_or_call",
            "Dial or call a contact name or phone number. mode='dial' opens dialer safely; mode='call' places a direct call (requires user Safety Confirmation).",
            buildJsonObject {
                putJsonObject("target") { put("type", "string"); put("description", "Contact name or phone number") }
                putJsonObject("mode") { put("type", "string"); put("description", "dial or call") }
            },
            listOf("target")
        ))
        add(toolDef(
            "compose_message",
            "Open a pre-filled WhatsApp, SMS, or Email draft to a contact or address. For WhatsApp, stops before Send for user confirmation.",
            buildJsonObject {
                putJsonObject("channel") { put("type", "string"); put("description", "whatsapp, sms, or email") }
                putJsonObject("recipient") { put("type", "string"); put("description", "Contact name, phone, or email") }
                putJsonObject("body") { put("type", "string") }
                putJsonObject("subject") { put("type", "string") }
            },
            listOf("channel", "recipient", "body")
        ))
        add(toolDef(
            "read_notifications",
            "Read the user's unread notifications digest (WhatsApp, SMS, Gmail, Swiggy, Zomato). OTPs and bank alerts are automatically filtered locally.",
            buildJsonObject {
                putJsonObject("app_filter") { put("type", "string"); put("description", "Optional app or sender name filter") }
            }
        ))
        add(toolDef(
            "reply_notification",
            "Reply directly to an unread WhatsApp/SMS notification in the background WITHOUT opening the app (triggers Safety Gate confirmation first).",
            buildJsonObject {
                putJsonObject("sender_or_app") { put("type", "string"); put("description", "Sender name or app name from unread notifications") }
                putJsonObject("message") { put("type", "string"); put("description", "Reply message text") }
            },
            listOf("sender_or_app", "message")
        ))
        add(toolDef(
            "device_control",
            "Control phone hardware & system actions directly: torch_on, torch_off, volume_up, volume_down, volume_set, volume_mute, volume_unmute, ringer_vibrate, ringer_silent, ringer_normal, media_play_pause, media_next, media_previous, lock_screen, screenshot, notifications, quick_settings.",
            buildJsonObject {
                putJsonObject("command") { put("type", "string") }
                putJsonObject("value") { put("type", "integer"); put("description", "Optional 0-100 value for volume_set") }
            },
            listOf("command")
        ))
        add(toolDef(
            "run_routine",
            "Execute a multi-step Voice Routine: morning_brief, driving_mode, focus_mode, or heading_home.",
            buildJsonObject {
                putJsonObject("routine_id") { put("type", "string") }
            },
            listOf("routine_id")
        ))
        add(toolDef(
            "remember_fact",
            "Save an enduring personal fact about the user, their people, habits, or projects into Long-Term Episodic Memory.",
            buildJsonObject {
                putJsonObject("category") { put("type", "string"); put("description", "people, habit, project, preference, event, or general") }
                putJsonObject("fact") { put("type", "string") }
            },
            listOf("fact")
        ))
        add(toolDef(
            "add_commitment",
            "Add an actionable reminder, promise, or follow-up to the user's Today's Commitments checklist.",
            buildJsonObject {
                putJsonObject("title") { put("type", "string") }
                putJsonObject("due_hint") { put("type", "string"); put("description", "Optional time/day hint like '5 PM' or 'tomorrow'") }
            },
            listOf("title")
        ))
        add(toolDef(
            "save_preference",
            "Save a personal shortcut into the encrypted on-device Personal Vault (home, office, gym, usual_food, diet, cab, city) so future commands work with zero repetition.",
            buildJsonObject {
                putJsonObject("key") { put("type", "string") }
                putJsonObject("value") { put("type", "string") }
            },
            listOf("key", "value")
        ))
        add(toolDef(
            "open_maps",
            "Start Google Maps navigation or search nearby places/restaurants/ATMs.",
            buildJsonObject {
                putJsonObject("destination") { put("type", "string") }
                putJsonObject("mode") { put("type", "string"); put("description", "navigate or search") }
            },
            listOf("destination")
        ))
        add(toolDef(
            "create_calendar_event",
            "Open Calendar to create a new event or reminder.",
            buildJsonObject {
                putJsonObject("title") { put("type", "string") }
                putJsonObject("start_offset_minutes") { put("type", "integer"); put("description", "Minutes from now to start") }
                putJsonObject("location") { put("type", "string") }
                putJsonObject("description") { put("type", "string") }
            },
            listOf("title")
        ))
        add(toolDef(
            "set_alarm_or_timer",
            "Set an Android alarm (hour 0-23, minute 0-59) or countdown timer (seconds).",
            buildJsonObject {
                putJsonObject("kind") { put("type", "string"); put("description", "alarm or timer") }
                putJsonObject("hour") { put("type", "integer") }
                putJsonObject("minute") { put("type", "integer") }
                putJsonObject("seconds") { put("type", "integer") }
                putJsonObject("label") { put("type", "string") }
            },
            listOf("kind")
        ))
        add(toolDef(
            "youtube_play",
            "Search YouTube and automatically play the first organic video (skips ads & Shorts).",
            buildJsonObject {
                putJsonObject("query") { put("type", "string") }
            },
            listOf("query")
        ))
        add(toolDef(
            "music_play",
            "Play a song, artist, or playlist on Spotify / YouTube Music.",
            buildJsonObject {
                putJsonObject("query") { put("type", "string") }
            },
            listOf("query")
        ))

        // ---- UNIVERSAL ANY-APP UI PRIMITIVES (Indexed Set-of-Mark) ----
        add(toolDef(
            "tap_node",
            "Tap a UI element by its numeric index #id from the current screen tree.",
            buildJsonObject {
                putJsonObject("id") { put("type", "integer"); put("description", "Node index from [id] in screen tree") }
                putJsonObject("label") { put("type", "string"); put("description", "Short label of element being tapped") }
            },
            listOf("id")
        ))
        add(toolDef(
            "long_press_node",
            "Long-press a UI element by its numeric index #id.",
            buildJsonObject {
                putJsonObject("id") { put("type", "integer") }
            },
            listOf("id")
        ))
        add(toolDef(
            "type_into_node",
            "Type text into an editable field by its numeric index #id. Set submit=true to trigger search/enter.",
            buildJsonObject {
                putJsonObject("id") { put("type", "integer") }
                putJsonObject("text") { put("type", "string") }
                putJsonObject("submit") { put("type", "boolean") }
            },
            listOf("id", "text")
        ))
        add(toolDef(
            "scroll",
            "Scroll the screen or a scrollable container (up, down, left, right).",
            buildJsonObject {
                putJsonObject("direction") { put("type", "string") }
                putJsonObject("node_id") { put("type", "integer") }
            },
            listOf("direction")
        ))
        add(toolDef(
            "swipe",
            "Normalized swipe gesture (0.0 to 1.0 coordinates) for carousels, dismissing sheets, or sliders.",
            buildJsonObject {
                putJsonObject("start_x") { put("type", "number") }
                putJsonObject("start_y") { put("type", "number") }
                putJsonObject("end_x") { put("type", "number") }
                putJsonObject("end_y") { put("type", "number") }
            },
            listOf("start_x", "start_y", "end_x", "end_y")
        ))
        add(toolDef(
            "press_key",
            "Press system navigation key: back, home, or recents. Never press back on an app's home screen.",
            buildJsonObject {
                putJsonObject("key") { put("type", "string") }
            },
            listOf("key")
        ))

        // ---- UNIVERSAL INTELLIGENCE, RECORDING & WORKING MEMORY ----
        add(toolDef(
            "save_fact",
            "Save an extracted fact (price, phone number, address, summary, order total) into cross-app Working Memory so you remember it after switching apps.",
            buildJsonObject {
                putJsonObject("key") { put("type", "string") }
                putJsonObject("value") { put("type", "string") }
            },
            listOf("key", "value")
        ))
        add(toolDef(
            "web_search",
            "Run an instant live web search (DuckDuckGo + Wikipedia) and summarize/explain the answer directly without needing Chrome.",
            buildJsonObject {
                putJsonObject("query") { put("type", "string") }
            },
            listOf("query")
        ))
        add(toolDef(
            "summarize_screen",
            "Auto-scroll up to max_screens (1-8) on the current app (article, WhatsApp chat, email, PDF, reviews) and generate a clear spoken + saved explanation/summary.",
            buildJsonObject {
                putJsonObject("question") { put("type", "string"); put("description", "What to explain or summarize") }
                putJsonObject("max_screens") { put("type", "integer") }
            },
            listOf("question")
        ))
        add(toolDef(
            "record_audio",
            "Start or stop local audio recording (voice note, meeting, or speakerphone call) and auto-transcribe + summarize with Sarvam AI on stop.",
            buildJsonObject {
                putJsonObject("action") { put("type", "string"); put("description", "start or stop") }
                putJsonObject("label") { put("type", "string"); put("description", "Short title for recording") }
            },
            listOf("action")
        ))
        add(toolDef(
            "done",
            "Finish the task and speak a warm, concise final summary to the user.",
            buildJsonObject {
                putJsonObject("summary") { put("type", "string") }
            },
            listOf("summary")
        ))
    }

    suspend fun planNextAction(
        apiKey: String,
        userGoal: String,
        compactScreenTree: String,
        installedAppsDirectory: String,
        workingMemory: Map<String, String>,
        personalVaultContext: String,
        episodicMemoryContext: String = "",
        commitmentsContext: String = "",
        history: List<String>,
        recoveryHint: String = ""
    ): PlannedAction = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext PlannedAction("done", buildJsonObject { put("summary", "Add your Sarvam API key in Aagna first.") })
        }

        val sysPrompt = """
            You are Aagna v5.0 (Personal AI OS Beast Mode), a universal voice-first Android Mobile OS Agent operating ANY app on the user's phone.
            Pick EXACTLY ONE tool call per turn.

            UNIVERSAL STRATEGY:
            1. For fast OS intents (YouTube play, Maps, Alarm/Timer, Call/Dial, WhatsApp/SMS/Email draft, Read/Reply Notifications, Device Controls, Routines, Personal Vault preferences, Calendar, Web Search, Screen Summarize, Audio Recording), call the direct tool first.
            2. Use PERSONAL VAULT values automatically when the user says "home", "office", "my usual food", "Amma", etc.
            3. For ANY installed app (Swiggy, Zomato, Blinkit, Zepto, Amazon, Flipkart, Uber, Ola, Rapido, MakeMyTrip, BookMyShow, Instagram, Gmail, Settings, etc.), call `open_app` first, then navigate step-by-step using `tap_node(id)`, `type_into_node(id, text, submit=true)`, `scroll`, and `swipe`.
            4. MULTI-APP CHAINING: Use `save_fact(key, value)` to store prices, ratings, phone numbers, or summaries before switching to another app.
            5. INDIAN COMMERCE & BOOKING RULES:
               - In Swiggy/Zomato/Blinkit/Zepto, tap `ADD` ONCE, wait for screen refresh, then verify quantity before tapping `+`.
               - Dismiss upsell/coupon/tip/donation popups (`Skip`, `No thanks`, `Close`) unless user asked for them.
               - You MAY browse, search, filter, select variants/seats, and ADD TO CART or reach Checkout autonomously.
               - STOP and let Safety Gate confirm before final `Place Order`, `Pay`, `Book Ride`, `Confirm Booking`, `Call Now`, `Send`, or `Delete`.
            6. NEVER press `back` on an app's main home screen (it exits to Android Home).
            7. NEVER TAP ADS OR SPONSORED RESULTS:
               - In YouTube, Google, Swiggy, Zomato, Amazon, or Flipkart, ALWAYS ignore any card containing `Sponsored`, `Ad`, `Promoted`, `Visit advertiser`, `Visit site`, `Shop now`, or `Install`.
               - For YouTube ("open YT, search X, play a song"), submit the search first, then ALWAYS tap the FIRST real NON-AD organic video/song result matching the user's query (e.g. "OM"). Verify the video player is open before calling `done`.
            8. NEVER STOP EARLY AFTER ONLY OPENING AN APP:
               - If the user says "open WhatsApp and type hi to Mummy" (or any multi-step goal), opening WhatsApp is ONLY Step 1. Keep going: tap Search, type the contact name ("Mummy"), tap the contact chat, tap the message input field, call `type_into_node(id, "hi", submit=false)`, and ONLY THEN stop/ask Safety Gate before tapping Send (or call `done` if the user only asked to type it).
        """.trimIndent()

        val memoryBlock = if (workingMemory.isEmpty()) "none"
        else workingMemory.entries.joinToString(" | ") { "${it.key}=${it.value}" }

        val userPrompt = buildString {
            append("GOAL: ").append(userGoal).append('\n')
            if (personalVaultContext.isNotBlank()) {
                append("PERSONAL VAULT: ").append(personalVaultContext).append('\n')
            }
            if (episodicMemoryContext.isNotBlank()) {
                append("LONG-TERM MEMORY: ").append(episodicMemoryContext).append('\n')
            }
            if (commitmentsContext.isNotBlank()) {
                append("OPEN COMMITMENTS: ").append(commitmentsContext).append('\n')
            }
            append("INSTALLED APPS: ").append(installedAppsDirectory.take(700)).append('\n')
            append("WORKING MEMORY: ").append(memoryBlock).append('\n')
            append("RECENT STEPS: ").append(history.takeLast(6).joinToString(" -> ").ifEmpty { "none" }).append('\n')
            if (recoveryHint.isNotEmpty()) append("RECOVERY HINT: ").append(recoveryHint).append('\n')
            append("CURRENT SCREEN TREE (use numeric #id for tap_node/type_into_node):\n")
            append(compactScreenTree.ifBlank { "(screen still loading)" })
        }

        val first = executePlannerRequest(apiKey, sysPrompt, userPrompt, disableReasoning = false)
        if (first.toolName == "wait" && first.reasoning == "reasoning_exhausted") {
            return@withContext executePlannerRequest(apiKey, sysPrompt, userPrompt, disableReasoning = true)
        }
        first
    }

    private fun executePlannerRequest(
        apiKey: String,
        sysPrompt: String,
        userPrompt: String,
        disableReasoning: Boolean
    ): PlannedAction {
        val payload = buildJsonObject {
            put("model", "sarvam-105b")
            put("temperature", 0.1)
            put("max_tokens", if (disableReasoning) 512 else 1024)
            put("parallel_tool_calls", false)
            put("reasoning_effort", if (disableReasoning) JsonNull else kotlinx.serialization.json.JsonPrimitive("low"))
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
            })
            put("tools", toolsSchema)
            put("tool_choice", "auto")
        }

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val t0 = System.nanoTime()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                val latMs = (System.nanoTime() - t0) / 1_000_000.0
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 403 || resp.code == 401) {
                    return PlannedAction(
                        "done",
                        buildJsonObject { put("summary", "Sarvam API key rejected (HTTP ${resp.code}). Update your key in Aagna.") },
                        latencyMs = latMs
                    )
                }
                if (!resp.isSuccessful) {
                    return PlannedAction("wait", buildJsonObject { put("ms", 700) }, reasoning = "http_${resp.code}", latencyMs = latMs)
                }
                val root = json.parseToJsonElement(raw).jsonObject
                val usage = root["usage"]?.jsonObject
                val pTok = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0
                val cTok = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: 0
                val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                val finishReason = choice?.get("finish_reason")?.jsonPrimitive?.contentOrNull.orEmpty()
                val msg = choice?.get("message")?.jsonObject

                val tc = msg?.get("tool_calls")?.jsonArray?.firstOrNull()?.jsonObject
                if (tc != null) {
                    val fn = tc["function"]?.jsonObject
                    val name = fn?.get("name")?.jsonPrimitive?.contentOrNull ?: "wait"
                    val argStr = fn?.get("arguments")?.jsonPrimitive?.contentOrNull ?: "{}"
                    val parsedArgs = runCatching { json.parseToJsonElement(argStr).jsonObject }
                        .getOrElse { buildJsonObject {} }
                    val target = parsedArgs["label"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["text"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["message"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["app"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["command"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["routine_id"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["target"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["query"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["destination"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["recipient"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["sender_or_app"]?.jsonPrimitive?.contentOrNull
                        ?: parsedArgs["summary"]?.jsonPrimitive?.contentOrNull
                        ?: ""
                    return PlannedAction(name, parsedArgs, target, "", latMs, pTok, cTok)
                }

                val content = msg?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (finishReason == "length" && content.isEmpty()) {
                    return PlannedAction("wait", buildJsonObject { put("ms", 300) }, reasoning = "reasoning_exhausted", latencyMs = latMs, promptTokens = pTok, completionTokens = cTok)
                }
                if (content.isNotEmpty()) {
                    return PlannedAction("done", buildJsonObject { put("summary", content.take(220)) }, content.take(220), "", latMs, pTok, cTok)
                }
                PlannedAction("wait", buildJsonObject { put("ms", 500) }, reasoning = "empty_response", latencyMs = latMs, promptTokens = pTok, completionTokens = cTok)
            }
        } catch (e: Exception) {
            PlannedAction("wait", buildJsonObject { put("ms", 700) }, reasoning = e.message.orEmpty())
        }
    }
}
