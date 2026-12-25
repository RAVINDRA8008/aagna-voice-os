package com.aagna.os.brain

import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.security.PrivacyRedactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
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

data class DistillTurn(
    val userText: String,
    val assistantText: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * v7.0 Asynchronous Post-Conversation Background Memory Distiller:
 * - Zero impact on voice TTFT / TTS latency: runs completely off the voice path on Dispatchers.IO.
 * - Debounces rapid turns (4 s quiet window) so multi-turn chats coalesce into 1 cheap delta call.
 * - Stage 0 deterministic privacy & noise gate skips Incognito turns, short commands, and non-personal chat.
 * - Stage 1 calls sarvam-105b-conversations (max_tokens=240, temperature=0.2) to extract subtle
 *   implicit facts (identity, people, goals, preferences/allergies, episodes) as strict JSON.
 * - Stage 2 upserts into KnowsMeGraphStore while honoring STRICT_AVOID safety & 90-day tombstones.
 */
class BackgroundMemoryDistiller(
    private val httpClient: OkHttpClient,
    private val graphStore: KnowsMeGraphStore,
    private val apiKeyProvider: () -> String,
    private val isIncognitoProvider: () -> Boolean
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val channel = Channel<DistillTurn>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var workerJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (workerJob?.isActive == true) return
        workerJob = scope.launch(Dispatchers.IO) {
            val batch = mutableListOf<DistillTurn>()
            for (first in channel) {
                if (isIncognitoProvider()) continue
                if (shouldConsiderForDistillation(first.userText)) {
                    batch += first
                }
                // Wait 4 s quiet window to coalesce back-to-back voice turns (max 5 turns)
                var waited = 0L
                while (waited < QUIET_WINDOW_MS && batch.size < MAX_BATCH_TURNS) {
                    delay(400L)
                    waited += 400L
                    val next = channel.tryReceive().getOrNull()
                    if (next != null) {
                        if (!isIncognitoProvider() && shouldConsiderForDistillation(next.userText)) {
                            batch += next
                        }
                        waited = 0L
                    }
                }
                if (batch.isNotEmpty() && !isIncognitoProvider()) {
                    distillBatch(batch.toList())
                    batch.clear()
                }
            }
        }
    }

    fun submitTurn(userText: String, assistantText: String) {
        if (isIncognitoProvider()) return
        if (!shouldConsiderForDistillation(userText)) return
        channel.trySend(DistillTurn(userText, assistantText))
    }

    fun stop() {
        workerJob?.cancel()
        workerJob = null
    }

    private fun distillBatch(turns: List<DistillTurn>) {
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) return

        val safeTranscript = turns.joinToString("\n") { t ->
            val u = PrivacyRedactor.redact(t.userText).sanitizedText.take(260)
            val a = PrivacyRedactor.redact(t.assistantText).sanitizedText.take(180)
            "User: $u\nAagna: $a"
        }

        val existingKeys = graphStore.load().let { s ->
            val ppl = s.people.take(8).joinToString(",") { it.canonicalName }
            val goals = s.goals.take(6).joinToString(",") { it.title }
            "existing_name=${s.identity.displayName}; existing_people=[$ppl]; existing_goals=[$goals]"
        }

        val sysPrompt = """
            You are a silent personal memory distiller. Extract ONLY enduring, verified personal facts about the User from the conversation below.
            NEVER extract OTPs, passwords, bank/card numbers, or trivial commands ("open whatsapp", "set timer").
            Return ONLY valid JSON with these optional keys:
            {"identity":{"name":"","role":"","city":""},"people":[{"name":"","relationship":"","notes":""}],"goals":[{"title":"","due":""}],"preferences":[{"slot":"","domain":"","value":"","avoid":false}],"episodes":[""]}
            If nothing lasting was shared, return {}.
            Context: $existingKeys
        """.trimIndent()

        val payload = buildJsonObject {
            put("model", "sarvam-105b-conversations")
            put("temperature", 0.2)
            put("max_tokens", 240)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                add(buildJsonObject { put("role", "user"); put("content", safeTranscript) })
            })
        }

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val raw = resp.body?.string().orEmpty()
                val content = json.parseToJsonElement(raw).jsonObject["choices"]
                    ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                    ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                applyDeltaJson(content)
            }
        }
    }

    internal fun applyDeltaJson(rawContent: String): Int {
        val start = rawContent.indexOf('{')
        val end = rawContent.lastIndexOf('}')
        if (start < 0 || end <= start) return 0
        val obj = runCatching { json.parseToJsonElement(rawContent.substring(start, end + 1)).jsonObject }.getOrNull()
            ?: return 0

        var applied = 0

        obj["identity"]?.jsonObject?.let { idObj ->
            val name = idObj["name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val role = idObj["role"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val city = idObj["city"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (name.isNotBlank() || role.isNotBlank() || city.isNotBlank()) {
                graphStore.updateIdentity { cur ->
                    cur.copy(
                        displayName = name.ifBlank { cur.displayName },
                        roleSummary = role.ifBlank { cur.roleSummary },
                        city = city.ifBlank { cur.city }
                    )
                }
                applied++
            }
        }

        obj["people"]?.jsonArray?.forEach { el ->
            val p = el.jsonObject
            val name = p["name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val rel = p["relationship"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val notes = p["notes"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (name.length >= 2) {
                if (graphStore.upsertPerson(name, rel, notes = notes, explicitUser = false) != null) applied++
            }
        }

        obj["goals"]?.jsonArray?.forEach { el ->
            val g = el.jsonObject
            val title = g["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val due = g["due"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (title.length >= 3) {
                if (graphStore.upsertGoal(title, dueHint = due, explicitUser = false) != null) applied++
            }
        }

        obj["preferences"]?.jsonArray?.forEach { el ->
            val pr = el.jsonObject
            val slot = pr["slot"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val domain = pr["domain"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().ifBlank { "general" }
            val value = pr["value"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val avoid = pr["avoid"]?.jsonPrimitive?.contentOrNull.equals("true", true)
            if (value.length >= 2) {
                val pol = if (avoid) PrefPolarity.STRICT_AVOID else PrefPolarity.LIKE
                if (graphStore.upsertPreference(slot.ifBlank { "$domain:${value.take(16)}" }, domain, value, pol, explicitUser = false) != null) {
                    applied++
                }
            }
        }

        obj["episodes"]?.jsonArray?.forEach { el ->
            val summary = el.jsonPrimitive.contentOrNull.orEmpty().trim()
            if (summary.length >= 8) {
                if (graphStore.addEpisode(summary, explicitUser = false) != null) applied++
            }
        }

        return applied
    }

    companion object {
        private const val QUIET_WINDOW_MS = 4_000L
        private const val MAX_BATCH_TURNS = 5

        private val PURE_COMMAND_RE = Regex(
            """^(?:turn\s+(?:on|off)|open|launch|volume|mute|unmute|set\s+(?:a\s+)?(?:timer|alarm)|what\s+time|stop|cancel|pause|next|previous)\b""",
            RegexOption.IGNORE_CASE
        )
        private val PERSONAL_SIGNAL_RE = Regex(
            """(?i)\b(i|i'm|i've|my|me|mine|we|our|amma|nanna|mom|dad|sister|brother|roommate|friend|boss|manager|wife|husband|partner|shifting|moving|studying|working|exam|interview|deadline|project|startup|love|prefer|hate|dislike|allergic|vegetarian|veg|non-veg|wake|sleep|usually|always|birthday|live\s+in|from)\b"""
        )

        fun shouldConsiderForDistillation(userText: String): Boolean {
            val trimmed = userText.trim()
            if (trimmed.length < 14) return false
            if (PURE_COMMAND_RE.containsMatchIn(trimmed)) return false
            return PERSONAL_SIGNAL_RE.containsMatchIn(trimmed)
        }
    }
}
