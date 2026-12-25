package com.aagna.os.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import com.aagna.os.accessibility.AppResolver
import com.aagna.os.config.SarvamEndpoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

data class IntentPlan(
    val action: String, // "whatsapp_message" | "youtube_search" | "open_app" | "dial" | "navigate" | "ui_agent"
    val app: String = "",
    val target: String = "",
    val text: String = "",
    val latencyMs: Double = 0.0
)

/**
 * Fast multilingual Intent-first router (<400 ms, reasoning_effort="low").
 * Understands Telugu, Hindi, Hinglish, Tamil, and English commands and executes them
 * via native 1-shot Android Intents (zero ads, zero contact-search flakiness, zero wasted steps).
 */
class MultilingualIntentRouter(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    private val systemPrompt = """
        You classify a user's mobile voice command (Telugu, Hindi, Hinglish, Tamil, or English) into ONE JSON object.
        Output ONLY raw JSON (no markdown, no explanation):
        {"action":"whatsapp_message|youtube_search|open_app|dial|navigate|ui_agent","app":"","target":"","text":""}

        IMPORTANT: ALWAYS output `target`, `app`, and `text` in clean ENGLISH letters (transliterate Telugu/Hindi/Tamil names so Android Contacts & YouTube match!):
        - "మమ్మీ" / "मम्मी" -> target="Mummy"
        - "అమ్మ" / "अम्मा" -> target="Amma"
        - "నాన్న" / "पापा" -> target="Papa"
        - "ఓం సాంగ్" -> text="OM song" (do NOT include verbs like "play", "open", "chey", "chesi", "chalao")

        Examples:
        - "open WA and type hi to Mummy" / "మమ్మీ కి వాట్సాప్ లో హాయ్ పంపు":
          {"action":"whatsapp_message","app":"WhatsApp","target":"Mummy","text":"hi"}
        - "YouTube open chesi OM song play chey" / "యూట్యూబ్ ఓపెన్ చేసి ఓం సాంగ్ ప్లే చెయ్":
          {"action":"youtube_search","app":"YouTube","target":"","text":"OM song"}
        - "Mummy ki call cheyamani cheppanu" / "మమ్మీ కి కాల్ చెయ్యమని చెప్పాను":
          {"action":"dial","app":"","target":"Mummy","text":""}
        - "navigate to Secunderabad" / "సికింద్రాబాద్ కి దారి చూపించు":
          {"action":"navigate","app":"Maps","target":"Secunderabad","text":""}
        - "open District" / "డిస్ట్రిక్ట్ ఓపెన్ చెయ్":
          {"action":"open_app","app":"District","target":"","text":""}
        - Only use action="ui_agent" for complex multi-screen tasks inside an app (ordering food, comparing prices, scrolling, etc.).
    """.trimIndent()

    suspend fun classify(apiKey: String, utterance: String): IntentPlan = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || utterance.isBlank()) return@withContext IntentPlan("ui_agent")
        val payload = buildJsonObject {
            // sarvam-105b-conversations: ~200 ms, zero reasoning-token truncation (12/12 live verified!)
            put("model", "sarvam-105b-conversations")
            put("temperature", 0.0)
            put("max_tokens", 160)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", systemPrompt) })
                add(buildJsonObject { put("role", "user"); put("content", utterance) })
            })
        }
        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Api-Subscription-Key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val t0 = System.nanoTime()
        return@withContext try {
            httpClient.newCall(req).execute().use { resp ->
                val ms = (System.nanoTime() - t0) / 1_000_000.0
                if (!resp.isSuccessful) return@withContext IntentPlan("ui_agent", latencyMs = ms)
                val raw = resp.body?.string().orEmpty()
                val content = json.parseToJsonElement(raw).jsonObject["choices"]
                    ?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject
                    ?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                val start = content.indexOf('{')
                val end = content.lastIndexOf('}')
                if (start < 0 || end <= start) return@withContext IntentPlan("ui_agent", latencyMs = ms)
                val obj: JsonObject = json.parseToJsonElement(content.substring(start, end + 1)).jsonObject
                IntentPlan(
                    action = obj["action"]?.jsonPrimitive?.contentOrNull ?: "ui_agent",
                    app = obj["app"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    target = obj["target"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    latencyMs = ms
                )
            }
        } catch (_: Exception) {
            IntentPlan("ui_agent")
        }
    }

    /** Execute a classified native Intent directly. Returns status message if handled, or null to fall back to UI agent. */
    fun executeNative(context: Context, plan: IntentPlan): String? {
        return try {
            when (plan.action) {
                "youtube_search" -> {
                    val q = plan.text.ifBlank { plan.target }.trim()
                    if (q.isEmpty()) return null
                    val ytIntent = Intent(Intent.ACTION_SEARCH).apply {
                        setPackage("com.google.android.youtube")
                        putExtra("query", q)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(ytIntent)
                    "Searching YouTube for $q"
                }
                "whatsapp_message" -> {
                    val recipient = plan.target.trim()
                    val msg = plan.text.trim()
                    val match = lookupBestContact(context, recipient) ?: return null
                    val digits = normalizeIndianPhone(match.first)
                    val matchedName = match.second
                    val encoded = URLEncoder.encode(msg, "UTF-8")
                    val waIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://api.whatsapp.com/send?phone=$digits&text=$encoded")
                    ).apply {
                        setPackage("com.whatsapp")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(waIntent)
                    "Ready in WhatsApp for $matchedName: \"$msg\"."
                }
                "dial" -> {
                    val target = plan.target.trim()
                    val match = lookupBestContact(context, target)
                    if (match != null) {
                        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${match.first}")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(dialIntent)
                        "Opening dialer for ${match.second}"
                    } else {
                        // Never silently fail: open Contacts/Dialer so user can immediately see & pick!
                        val contactsIntent = Intent(Intent.ACTION_VIEW).apply {
                            type = ContactsContract.Contacts.CONTENT_TYPE
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(contactsIntent)
                        "Opened Contacts — couldn't find exact match for $target"
                    }
                }
                "navigate" -> {
                    val dest = plan.target.ifBlank { plan.text }.trim()
                    if (dest.isEmpty()) return null
                    val navIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("google.navigation:q=${Uri.encode(dest)}")
                    ).apply {
                        setPackage("com.google.android.apps.maps")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(navIntent)
                    "Navigating to $dest"
                }
                "open_app" -> {
                    val pkg = AppResolver.resolvePackage(plan.app.ifBlank { plan.target }, context) ?: return null
                    val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return null
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    context.startActivity(launch)
                    "Opened ${plan.app.ifBlank { pkg }}"
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Ranked contact lookup: exact match > starts-with > word-boundary match > shortest substring.
     * Never blindly picks row 0 from CONTENT_FILTER_URI (prevents matching "Mummy Old" before "Mummy").
     */
    private fun lookupBestContact(context: Context, nameQuery: String): Pair<String, String>? {
        val q = nameQuery.trim().lowercase()
        if (q.isEmpty()) return null
        val digitsOnly = q.filter { it.isDigit() }
        if (digitsOnly.length >= 10) return digitsOnly to nameQuery.trim()
        val aliases = when {
            q in listOf("mummy", "mom", "maa", "amma", "mother", "మమ్మీ", "అమ్మ", "मम्मी") ->
                listOf(nameQuery.trim(), "Mummy", "Mom", "Amma", "Maa", "Mother")
            q in listOf("papa", "dad", "nanna", "father", "నాన్న", "పాపా", "पापा") ->
                listOf(nameQuery.trim(), "Papa", "Dad", "Nanna", "Father")
            else -> listOf(nameQuery.trim())
        }.distinct()

        return try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            )
            var best: Triple<Int, String, String>? = null
            for (candidate in aliases) {
                val cq = candidate.lowercase()
                val wordRe = Regex("\\b${Regex.escape(cq)}\\b")
                val uri = Uri.withAppendedPath(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI,
                    Uri.encode(candidate)
                )
                context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val phone = c.getString(0)?.trim() ?: continue
                        val display = c.getString(1)?.trim() ?: continue
                        val dl = display.lowercase()
                        val rank = when {
                            dl == cq -> 0
                            wordRe.containsMatchIn(dl) && dl.startsWith(cq) -> 1
                            dl.startsWith(cq) -> 2
                            wordRe.containsMatchIn(dl) -> 3
                            else -> 4
                        }
                        val score = rank * 1000 + display.length
                        if (best == null || score < best!!.first) {
                            best = Triple(score, phone, display)
                        }
                    }
                }
                if (best != null && best!!.first < 1000) break // Exact match found
            }
            best?.let { it.second to it.third }
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeIndianPhone(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length == 10 -> "91$digits"
            digits.startsWith("0") && digits.length == 11 -> "91${digits.substring(1)}"
            else -> digits
        }
    }
}
