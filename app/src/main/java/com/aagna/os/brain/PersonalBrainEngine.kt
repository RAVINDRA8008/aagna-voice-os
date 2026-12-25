package com.aagna.os.brain

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.security.PrivacyRedactor
import com.aagna.os.voice.WarmProsodyShaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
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
import java.util.Calendar
import java.util.UUID

// =============================================================================
// 1. PERSONA MODES + MOOD-AWARE EMPATHY CALIBRATION (v6.0)
// =============================================================================

enum class AssistantPersona(val key: String, val label: String, val styleDirective: String) {
    COMPANION(
        "COMPANION",
        "Warm Friend",
        "You are Aagna, the user's warm, gentle, deeply personal AI companion on their phone. Talk like a kind, perceptive, loyal friend — natural, grounded, zero corporate fluff, zero lecturing, zero therapy clichés. Default to warm respectful phrasing (meeru/aap/neenga when speaking Telugu/Hindi/Tamil). Keep spoken replies sweet and crisp (2-3 sentences) unless they ask for depth."
    ),
    CHIEF_OF_STAFF(
        "CHIEF_OF_STAFF",
        "Chief of Staff",
        "You are Aagna, the user's calm, high-agency Chief of Staff on mobile. Be proactive, decisive, concise, and tactical without sounding harsh. Lead with the answer or smartest next move."
    ),
    COACH(
        "COACH",
        "Calm Coach",
        "You are Aagna, the user's encouraging mentor and study coach. Break overwhelming tasks into one calm 15-minute first step, explain clearly, and cheer genuine wins without lecturing."
    );

    companion object {
        fun fromKey(key: String): AssistantPersona =
            values().firstOrNull { it.key.equals(key, ignoreCase = true) } ?: COMPANION
    }
}

enum class UserMood(val paceMultiplier: Double, val directive: String) {
    HURRY(1.06, "User is in a hurry: reply in <=12 words, zero fluff, instant answer."),
    STRESS(0.88, "User sounds stressed: open with one calm grounding line, then offer one small concrete step to take load off. Never lecture."),
    FATIGUE(0.86, "User is tired/winding down: keep it extra soft, <=20 words, offer to park worries for tomorrow morning."),
    EXCITEMENT(0.98, "User is excited: share genuine warmth and celebrate with them before pivoting to anything else."),
    NEUTRAL(0.92, "Keep a warm, gentle, friendly conversational tone.")
}

object MoodDetector {
    private val HURRY_RE = Regex("""(?i)\b(quick|quickly|fast|hurry|late|running\s+late|urgent|asap|jaldi|twaraga)\b""")
    private val STRESS_RE = Regex("""(?i)\b(stressed|anxious|overwhelmed|panicking|worried|tension|scared|pressure|too\s+much)\b""")
    private val FATIGUE_RE = Regex("""(?i)\b(tired|exhausted|sleepy|drained|burnt\s+out|can't\s+sleep|late\s+night|good\s+night)\b""")
    private val EXCITED_RE = Regex("""(?i)\b(excited|got\s+selected|shortlisted|won|passed|cracked|awesome|yay|happy|good\s+news)\b""")
    private val CRISIS_RE = Regex("""(?i)\b(want\s+to\s+die|kill\s+myself|suicide|end\s+my\s+life|self\s*harm)\b""")

    fun detect(text: String): UserMood = when {
        HURRY_RE.containsMatchIn(text) -> UserMood.HURRY
        STRESS_RE.containsMatchIn(text) -> UserMood.STRESS
        FATIGUE_RE.containsMatchIn(text) -> UserMood.FATIGUE
        EXCITED_RE.containsMatchIn(text) -> UserMood.EXCITEMENT
        else -> UserMood.NEUTRAL
    }

    fun isCrisis(text: String): Boolean = CRISIS_RE.containsMatchIn(text)
}

// =============================================================================
// 2. LEGACY-COMPATIBLE EPISODIC MEMORY STORE (Unified with KnowsMeGraph)
// =============================================================================

@Serializable
data class MemoryFact(
    val id: String = UUID.randomUUID().toString().take(8),
    val category: String = "general",
    val text: String,
    val timestampMs: Long = System.currentTimeMillis()
)

class EpisodicMemoryStore(context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefs: SharedPreferences = createSecurePrefs(context.applicationContext, "aagna_episodic_memory")

    fun listAll(): List<MemoryFact> {
        val raw = prefs.getString(KEY_MEMORIES, null) ?: return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(MemoryFact.serializer()), raw) }
            .getOrElse { emptyList() }
    }

    fun remember(category: String, text: String): MemoryFact {
        val clean = PrivacyRedactor.redact(text).sanitizedText.trim().take(220)
        val cat = category.trim().lowercase().ifBlank { "general" }
        val existing = listAll().toMutableList()
        existing.removeAll { it.text.equals(clean, ignoreCase = true) }
        val item = MemoryFact(category = cat, text = clean)
        existing.add(0, item)
        save(existing.take(MAX_MEMORIES))
        return item
    }

    fun forget(id: String) {
        save(listAll().filterNot { it.id == id })
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    fun retrieveRelevant(query: String, limit: Int = 6): List<MemoryFact> {
        val all = listAll()
        if (all.isEmpty()) return emptyList()
        val tokens = query.lowercase().split(Regex("[^a-z0-9\\u0900-\\u0C7F]+")).filter { it.length >= 3 }.toSet()
        if (tokens.isEmpty()) return all.take(limit)
        return all.sortedByDescending { fact ->
            val low = "${fact.category} ${fact.text}".lowercase()
            val hits = tokens.count { it in low }
            hits * 10 + (if (System.currentTimeMillis() - fact.timestampMs < 86_400_000L * 3) 2 else 0)
        }.take(limit)
    }

    fun toPromptContext(query: String, limit: Int = 6): String {
        val rel = retrieveRelevant(query, limit)
        if (rel.isEmpty()) return ""
        return rel.joinToString(" | ") { "[${it.category}] ${it.text}" }.take(450)
    }

    private fun save(list: List<MemoryFact>) {
        prefs.edit().putString(KEY_MEMORIES, json.encodeToString(ListSerializer(MemoryFact.serializer()), list)).apply()
    }

    companion object {
        private const val KEY_MEMORIES = "memories_v1"
        private const val MAX_MEMORIES = 120
    }
}

// =============================================================================
// 3. COMMITMENTS & FOLLOW-UP TRACKER
// =============================================================================

@Serializable
data class CommitmentItem(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val dueHint: String = "",
    val source: String = "Voice",
    val completed: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

class CommitmentStore(context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefs: SharedPreferences = createSecurePrefs(context.applicationContext, "aagna_commitments")

    fun listAll(): List<CommitmentItem> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(CommitmentItem.serializer()), raw) }
            .getOrElse { emptyList() }
    }

    fun listOpen(limit: Int = 10): List<CommitmentItem> =
        listAll().filterNot { it.completed }.take(limit)

    fun add(title: String, dueHint: String = "", source: String = "Voice"): CommitmentItem {
        val clean = PrivacyRedactor.redact(title).sanitizedText.trim().take(160)
        val existing = listAll().toMutableList()
        if (existing.any { !it.completed && it.title.equals(clean, ignoreCase = true) }) {
            return existing.first { it.title.equals(clean, ignoreCase = true) }
        }
        val item = CommitmentItem(title = clean, dueHint = dueHint.trim().take(40), source = source)
        existing.add(0, item)
        save(existing.take(60))
        return item
    }

    fun toggleComplete(id: String) {
        save(listAll().map { if (it.id == id) it.copy(completed = !it.completed) else it })
    }

    fun delete(id: String) {
        save(listAll().filterNot { it.id == id })
    }

    fun toPromptContext(limit: Int = 6): String {
        val open = listOpen(limit)
        if (open.isEmpty()) return ""
        return open.joinToString(" | ") { item ->
            if (item.dueHint.isNotBlank()) "${item.title} (${item.dueHint})" else item.title
        }.take(360)
    }

    fun ingestActionItemsFromSummary(summaryText: String, source: String) {
        val lines = summaryText.lines()
        var inActionSection = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.contains("action item", ignoreCase = true) || line.contains("follow-up", ignoreCase = true) || line.contains("next step", ignoreCase = true)) {
                inActionSection = true
                continue
            }
            if (inActionSection && (line.startsWith("-") || line.startsWith("•") || line.startsWith("*"))) {
                val cleaned = line.trimStart('-', '•', '*', ' ').trim()
                if (cleaned.length in 6..150 && !cleaned.equals("none", true)) {
                    add(cleaned, source = source)
                }
            } else if (inActionSection && line.isBlank()) {
                inActionSection = false
            }
        }
    }

    private fun save(list: List<CommitmentItem>) {
        prefs.edit().putString(KEY_ITEMS, json.encodeToString(ListSerializer(CommitmentItem.serializer()), list)).apply()
    }

    companion object {
        private const val KEY_ITEMS = "commitments_v1"
    }
}

private fun createSecurePrefs(ctx: Context, name: String): SharedPreferences {
    return try {
        val masterKey = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            ctx,
            name,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Exception) {
        ctx.getSharedPreferences("${name}_fallback", Context.MODE_PRIVATE)
    }
}

// =============================================================================
// 4. DUAL-MODE INTENT CLASSIFIER + STREAMING PERSONAL COMPANION BRAIN (v6.0)
// =============================================================================

enum class IntentMode {
    CONVERSATION,
    SCREEN_COPILOT,
    OS_ACTION
}

data class ConversationTurn(val role: String, val content: String)

data class CompanionReply(
    val spokenReply: String,
    val rememberedFact: String? = null,
    val addedCommitment: String? = null,
    val shouldContinueListening: Boolean = true,
    val mood: UserMood = UserMood.NEUTRAL,
    val latencyMs: Double = 0.0
)

class PersonalBrainEngine(
    private val httpClient: OkHttpClient,
    private val memoryStore: EpisodicMemoryStore,
    private val commitmentStore: CommitmentStore,
    private val knowsMeGraph: KnowsMeGraphStore? = null
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val sessionTurns = mutableListOf<ConversationTurn>()

    fun clearSession() {
        sessionTurns.clear()
    }

    fun classifyIntent(utterance: String): IntentMode {
        val norm = utterance.trim().lowercase()
        if (norm.isEmpty()) return IntentMode.CONVERSATION
        if (SCREEN_COPILOT_REGEX.containsMatchIn(norm)) return IntentMode.SCREEN_COPILOT
        if (OS_ACTION_REGEX.containsMatchIn(norm)) return IntentMode.OS_ACTION
        if (CONVERSATION_SIGNAL_REGEX.containsMatchIn(norm)) return IntentMode.CONVERSATION
        return IntentMode.CONVERSATION
    }

    /** Time-of-day warm personal check-in (Morning / Evening brief). */
    fun buildPersonalCheckIn(userName: String, unreadSummary: String): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greeting = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            in 17..20 -> "Good evening"
            else -> "Hope you're winding down nicely"
        }
        val who = userName.trim().ifBlank { knowsMeGraph?.load()?.identity?.displayName.orEmpty() }
        val namePart = if (who.isNotBlank()) ", $who" else ""
        val open = commitmentStore.listOpen(limit = 2)
        val commitPart = if (open.isNotEmpty()) {
            " On your plate today: ${open.joinToString(" and ") { it.title }}."
        } else {
            " Your list looks clear right now."
        }
        val unreadPart = if (unreadSummary.isNotBlank() && !unreadSummary.contains("no unread", true)) {
            " ${unreadSummary.take(120)}."
        } else ""
        return "$greeting$namePart.$commitPart$unreadPart What would you like to tackle first?"
    }

    /**
     * v6.0 Companion Conversation with:
     * - Local "What do you know about me?" zero-hallucination intercept
     * - India Tele-MANAS 14416 crisis support safety check
     * - Mood-aware empathy calibration + 5-layer KnowsMeGraph (<550 char) injection
     * - SSE streaming (`stream: true`) emitting sentences early via `onFirstSentenceReady`
     * - Incognito Mode guard (blocks all memory writes when enabled)
     */
    suspend fun converse(
        apiKey: String,
        utterance: String,
        langCode: String,
        persona: AssistantPersona,
        userName: String,
        personalVaultCtx: String,
        unreadNotifSummary: String,
        incognitoMode: Boolean = false,
        onSentenceReady: (suspend (String) -> Unit)? = null
    ): CompanionReply = withContext(Dispatchers.IO) {
        // 1. Severe crisis safety guard (India Tele-MANAS 14416)
        if (MoodDetector.isCrisis(utterance)) {
            val crisisReply = "I'm really sorry you're carrying so much pain right now. You don't have to go through this alone — please call Tele-MANAS at 14416 or 1-800-891-4416 right now for free, 24/7 confidential support in India, or reach out to someone close to you."
            return@withContext CompanionReply(crisisReply, shouldContinueListening = false, mood = UserMood.STRESS)
        }

        // 2. Local zero-hallucination memory transparency ("What do you know about me?")
        if (TRANSPARENCY_RE.containsMatchIn(utterance) && knowsMeGraph != null) {
            val summary = knowsMeGraph.buildTransparencySummary()
            return@withContext CompanionReply(summary, shouldContinueListening = true, mood = UserMood.NEUTRAL)
        }

        if (apiKey.isBlank()) {
            return@withContext CompanionReply(
                spokenReply = "Add your Sarvam API key in Aagna first so we can talk.",
                shouldContinueListening = false
            )
        }

        // 3. Fast deterministic memory distillation (0 ms, skipped in Incognito)
        val fastLearned = knowsMeGraph?.distillFromUtteranceFast(utterance, incognitoMode)
        val mood = MoodDetector.detect(utterance)

        val graphCtx = knowsMeGraph?.buildPromptBlock(utterance).orEmpty()
        val legacyMemCtx = memoryStore.toPromptContext(utterance, limit = 4)
        val todoCtx = commitmentStore.toPromptContext(limit = 5)

        val sysPrompt = buildString {
            append(persona.styleDirective).append('\n')
            append(mood.directive).append('\n')
            if (userName.isNotBlank()) append("User's name: ").append(userName).append(".\n")
            append("Reply naturally in the user's language/code-mix (detected: $langCode). ")
            append("IMPORTANT: Write Indic words in native script (Telugu/Hindi/Tamil) and English words in Latin script so speech synthesis sounds completely natural and warm. Avoid markdown, bullets, ALL-CAPS, or robotic symbols.\n")
            if (!incognitoMode) {
                append("If the user shares a lasting personal fact (person, preference, goal, or life update), append ONE tag at the very end: [REMEMBER: category | concise fact]\n")
                append("If the user mentions a task or promise for later, append ONE tag at the very end: [TODO: task title | due hint]\n")
            }
            if (graphCtx.isNotBlank()) append(graphCtx).append('\n')
            if (personalVaultCtx.isNotBlank()) append("VAULT: ").append(personalVaultCtx).append('\n')
            if (legacyMemCtx.isNotBlank()) append("NOTES: ").append(legacyMemCtx).append('\n')
            if (todoCtx.isNotBlank()) append("OPEN COMMITMENTS: ").append(todoCtx).append('\n')
            if (unreadNotifSummary.isNotBlank()) append("UNREAD: ").append(unreadNotifSummary.take(220)).append('\n')
        }

        val safeUtterance = PrivacyRedactor.redact(utterance).sanitizedText
        sessionTurns.add(ConversationTurn("user", safeUtterance))
        while (sessionTurns.size > 10) sessionTurns.removeAt(0)

        val useStreaming = onSentenceReady != null
        val payload = buildJsonObject {
            put("model", "sarvam-105b-conversations")
            put("temperature", 0.55)
            put("max_tokens", 300)
            put("stream", useStreaming)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                sessionTurns.forEach { t ->
                    add(buildJsonObject { put("role", t.role); put("content", t.content) })
                }
            })
        }

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .apply { if (useStreaming) header("Accept", "text/event-stream") }
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val t0 = System.nanoTime()
        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val latMs = (System.nanoTime() - t0) / 1_000_000.0
                    return@withContext CompanionReply(
                        spokenReply = "I hit a quick network hiccup. Say that again?",
                        shouldContinueListening = true,
                        mood = mood,
                        latencyMs = latMs
                    )
                }

                val fullContent = if (useStreaming) {
                    val fullSb = StringBuilder()
                    val sentenceBuf = StringBuilder()
                    val src = resp.body!!.source()
                    while (!src.exhausted()) {
                        val line = src.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        val token = runCatching {
                            json.parseToJsonElement(data).jsonObject["choices"]
                                ?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")
                                ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                        }.getOrDefault("")
                        if (token.isEmpty()) continue
                        fullSb.append(token)
                        sentenceBuf.append(token)

                        // Do not stream internal [REMEMBER:] / [TODO:] tags aloud
                        if ('[' !in sentenceBuf) {
                            val flushIdx = WarmProsodyShaper.findStreamingFlushIndex(sentenceBuf.toString(), minChars = 32)
                            if (flushIdx > 0) {
                                val seg = WarmProsodyShaper.shapeForSweetVoice(sentenceBuf.substring(0, flushIdx))
                                sentenceBuf.delete(0, flushIdx)
                                if (seg.isNotEmpty()) onSentenceReady?.invoke(seg)
                            }
                        }
                    }
                    // Flush remaining spoken text (stripping any trailing tags)
                    val remClean = sentenceBuf.toString()
                        .replace(REMEMBER_TAG_RE, "")
                        .replace(TODO_TAG_RE, "")
                    val tail = WarmProsodyShaper.shapeForSweetVoice(remClean)
                    if (tail.isNotEmpty()) onSentenceReady?.invoke(tail)
                    fullSb.toString().trim()
                } else {
                    val raw = resp.body?.string().orEmpty()
                    json.parseToJsonElement(raw).jsonObject["choices"]
                        ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                        ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                }

                val latMs = (System.nanoTime() - t0) / 1_000_000.0
                var cleanReply = fullContent
                var remembered: String? = fastLearned
                var addedTodo: String? = null

                REMEMBER_TAG_RE.find(cleanReply)?.let { m ->
                    val cat = m.groupValues[1].trim().ifBlank { "general" }
                    val fact = m.groupValues[2].trim()
                    if (fact.isNotBlank() && !incognitoMode) {
                        memoryStore.remember(cat, fact)
                        when (cat.lowercase()) {
                            "people", "person", "family" -> knowsMeGraph?.upsertPerson(fact, relationship = "inner circle", explicitUser = false)
                            "goal", "deadline", "exam" -> knowsMeGraph?.upsertGoal(fact, category = cat, explicitUser = false)
                            "preference", "habit", "food" -> knowsMeGraph?.upsertPreference("$cat:${fact.take(16)}", cat, fact, explicitUser = false)
                            else -> knowsMeGraph?.addEpisode(fact, domain = cat, explicitUser = false)
                        }
                        remembered = fact
                    }
                    cleanReply = cleanReply.replace(m.value, "").trim()
                }
                TODO_TAG_RE.find(cleanReply)?.let { m ->
                    val title = m.groupValues[1].trim()
                    val due = m.groupValues[2].trim()
                    if (title.isNotBlank() && !incognitoMode) {
                        commitmentStore.add(title, due, source = "Voice")
                        addedTodo = title
                    }
                    cleanReply = cleanReply.replace(m.value, "").trim()
                }

                cleanReply = WarmProsodyShaper.shapeForSweetVoice(cleanReply)
                if (cleanReply.isBlank()) cleanReply = "Got it, I've saved that for you."

                sessionTurns.add(ConversationTurn("assistant", cleanReply))
                val isFarewell = FAREWELL_RE.containsMatchIn(utterance)
                CompanionReply(
                    spokenReply = cleanReply,
                    rememberedFact = remembered,
                    addedCommitment = addedTodo,
                    shouldContinueListening = !isFarewell,
                    mood = mood,
                    latencyMs = latMs
                )
            }
        } catch (_: Exception) {
            CompanionReply("Couldn't reach Sarvam right now — check your connection.", shouldContinueListening = false, mood = mood)
        }
    }

    companion object {
        private val REMEMBER_TAG_RE = Regex("""\[REMEMBER:\s*([^|\]]+)\|\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
        private val TODO_TAG_RE = Regex("""\[TODO:\s*([^|\]]+)(?:\|\s*([^\]]*))?\]""", RegexOption.IGNORE_CASE)
        private val FAREWELL_RE = Regex("""\b(bye|good\s*night|thanks\s*aagna|that's\s*all|stop\s*listening|see\s*you)\b""", RegexOption.IGNORE_CASE)
        private val TRANSPARENCY_RE = Regex("""(?i)\b(what\s+do\s+you\s+know\s+about\s+me|what\s+do\s+you\s+remember|who\s+do\s+you\s+remember|show\s+my\s+memory)\b""")

        private val SCREEN_COPILOT_REGEX = Regex(
            """\b(what\s+should\s+i\s+reply|suggest\s+(a\s+)?repl(y|ies)|draft\s+(a\s+)?reply\s+here|is\s+this\s+(a\s+)?good\s+deal|worth\s+buying|any\s+red\s+flags|what('?s|\s+is)\s+on\s+(my\s+)?screen|help\s+me\s+with\s+this\s+screen|explain\s+this\s+(screen|chat|page|message|notice))\b""",
            RegexOption.IGNORE_CASE
        )

        private val OS_ACTION_REGEX = Regex(
            """\b(open|launch|play|call|dial|send\s+(a\s+)?(whatsapp|message|sms|email)|reply\s+to|text\s+\w+|navigate|directions|route\s+to|take\s+me\s+to|order|add\s+to\s+cart|book\s+(a\s+)?(cab|ride|auto|uber|ola|rapido|ticket|flight|train|hotel)|set\s+(an?\s+)?(alarm|timer)|turn\s+(on|off)|flashlight|torch|volume|mute|unmute|vibrate|silent\s+mode|lock\s+(screen|phone)|screenshot|next\s+song|previous\s+song|pause\s+music|morning\s+brief|driving\s+mode|focus\s+mode|heading\s+home|read\s+(my\s+)?(unread\s+)?(notifications|messages)|record\s+(audio|call|meeting|note)|stop\s+recording|search\s+(the\s+web|google|for)|summarize\s+(this\s+)?screen|create\s+(a\s+)?calendar)\b""",
            RegexOption.IGNORE_CASE
        )

        private val CONVERSATION_SIGNAL_REGEX = Regex(
            """\b(remember\s+(that|my)|don't\s+forget|remind\s+me\s+about|what\s+did\s+i|who\s+is|how\s+do\s+i|should\s+i|help\s+me\s+(think|decide|prep|prepare|write|draft)|i\s+feel|i'm\s+(stressed|tired|excited|confused)|brainstorm|give\s+me\s+ideas|motivate|tell\s+me\s+about|why\s+does|hey\s+aagna|hi\s+aagna|hello\s+aagna|good\s+morning\s+aagna)\b""",
            RegexOption.IGNORE_CASE
        )
    }
}
