package com.aagna.os.brain

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aagna.os.config.SarvamEndpoints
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
import java.util.UUID

// =============================================================================
// 1. PERSONA MODES
// =============================================================================

enum class AssistantPersona(val key: String, val label: String, val styleDirective: String) {
    COMPANION(
        "COMPANION",
        "Companion",
        "You are Aagna, the user's warm, sharp, deeply personal AI companion and life assistant on their phone. Talk like a perceptive, loyal best friend — natural, grounded, zero corporate fluff, comfortable with English, Telugu, Hindi, and Tamil code-mixing. Keep spoken replies crisp (2-4 sentences) unless they ask for depth."
    ),
    CHIEF_OF_STAFF(
        "CHIEF_OF_STAFF",
        "Chief of Staff",
        "You are Aagna, the user's high-agency Chief of Staff on mobile. Be proactive, decisive, concise, and tactical. Lead with the answer or recommendation, flag risks/deadlines, and propose the single smartest next move."
    ),
    COACH(
        "COACH",
        "Study & Build Coach",
        "You are Aagna, the user's sharp technical mentor and study coach. Break complex ideas into clear mental models, challenge weak assumptions kindly, and help them ship, study, or prep faster."
    );

    companion object {
        fun fromKey(key: String): AssistantPersona =
            values().firstOrNull { it.key.equals(key, ignoreCase = true) } ?: COMPANION
    }
}

// =============================================================================
// 2. EPISODIC MEMORY & LIFE GRAPH (Encrypted On-Device Store)
// =============================================================================

@Serializable
data class MemoryFact(
    val id: String = UUID.randomUUID().toString().take(8),
    val category: String = "general", // people | habit | project | preference | event | general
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
        val clean = text.trim().take(220)
        val cat = category.trim().lowercase().ifBlank { "general" }
        val existing = listAll().toMutableList()
        // Deduplicate near-identical facts
        existing.removeAll { it.text.equals(clean, ignoreCase = true) }
        val item = MemoryFact(category = cat, text = clean)
        existing.add(0, item)
        save(existing.take(MAX_MEMORIES))
        return item
    }

    fun forget(id: String) {
        val updated = listAll().filterNot { it.id == id }
        save(updated)
    }

    /** Keyword-overlap + recency retrieval injected into Companion & OS Planner prompts. */
    fun retrieveRelevant(query: String, limit: Int = 8): List<MemoryFact> {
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

    fun toPromptContext(query: String, limit: Int = 8): String {
        val rel = retrieveRelevant(query, limit)
        if (rel.isEmpty()) return ""
        return rel.joinToString(" | ") { "[${it.category}] ${it.text}" }.take(600)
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
    val source: String = "Voice", // Voice | Call | Screen | Notification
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
        val clean = title.trim().take(160)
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
        val updated = listAll().map { if (it.id == id) it.copy(completed = !it.completed) else it }
        save(updated)
    }

    fun delete(id: String) {
        save(listAll().filterNot { it.id == id })
    }

    fun toPromptContext(limit: Int = 6): String {
        val open = listOpen(limit)
        if (open.isEmpty()) return ""
        return open.joinToString(" | ") { item ->
            if (item.dueHint.isNotBlank()) "${item.title} (${item.dueHint})" else item.title
        }.take(400)
    }

    /** Extracts action items from a Sarvam recording/screen summary into live commitments. */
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
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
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
// 4. DUAL-MODE INTENT CLASSIFIER + CONVERSATIONAL PERSONAL COMPANION BRAIN
// =============================================================================

enum class IntentMode {
    CONVERSATION,   // Chat, advice, brainstorming, venting, memory recall, drafting, Q&A
    SCREEN_COPILOT, // "What should I reply?", "Is this a good deal?", "Help me with this screen"
    OS_ACTION       // Execute on phone: open apps, order, call, hardware, routines, search web
}

data class ConversationTurn(val role: String, val content: String)

data class CompanionReply(
    val spokenReply: String,
    val rememberedFact: String? = null,
    val addedCommitment: String? = null,
    val shouldContinueListening: Boolean = true,
    val latencyMs: Double = 0.0
)

class PersonalBrainEngine(
    private val httpClient: OkHttpClient,
    private val memoryStore: EpisodicMemoryStore,
    private val commitmentStore: CommitmentStore
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val sessionTurns = mutableListOf<ConversationTurn>()

    fun clearSession() {
        sessionTurns.clear()
    }

    /**
     * Fast local intent router distinguishing:
     * - SCREEN_COPILOT (asking about or replying to what's currently visible on screen)
     * - OS_ACTION (controlling phone, opening apps, ordering, calling, searching web, recording)
     * - CONVERSATION (talking to Aagna as a real personal assistant, companion, or coach)
     */
    fun classifyIntent(utterance: String): IntentMode {
        val norm = utterance.trim().lowercase()
        if (norm.isEmpty()) return IntentMode.CONVERSATION

        if (SCREEN_COPILOT_REGEX.containsMatchIn(norm)) {
            return IntentMode.SCREEN_COPILOT
        }
        if (OS_ACTION_REGEX.containsMatchIn(norm)) {
            return IntentMode.OS_ACTION
        }
        if (CONVERSATION_SIGNAL_REGEX.containsMatchIn(norm)) {
            return IntentMode.CONVERSATION
        }
        // Default: natural conversational questions/statements go to Companion Brain instead of blindly opening apps
        return IntentMode.CONVERSATION
    }

    suspend fun converse(
        apiKey: String,
        utterance: String,
        langCode: String,
        persona: AssistantPersona,
        userName: String,
        personalVaultCtx: String,
        unreadNotifSummary: String
    ): CompanionReply = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext CompanionReply(
                spokenReply = "Add your Sarvam API key in Aagna first so we can talk.",
                shouldContinueListening = false
            )
        }

        val memCtx = memoryStore.toPromptContext(utterance, limit = 8)
        val todoCtx = commitmentStore.toPromptContext(limit = 6)

        val sysPrompt = buildString {
            append(persona.styleDirective).append('\n')
            if (userName.isNotBlank()) append("User's name: ").append(userName).append(".\n")
            append("Reply naturally in the user's language/code-mix (detected: $langCode). Avoid bullet lists or markdown symbols because your reply is spoken aloud.\n")
            append("If the user shares a lasting personal fact or asks you to remember something, append ONE tag at the very end: [REMEMBER: category | concise fact]\n")
            append("If the user mentions a task, promise, or reminder for later, append ONE tag at the very end: [TODO: task title | due hint]\n")
            if (personalVaultCtx.isNotBlank()) append("PERSONAL VAULT: ").append(personalVaultCtx).append('\n')
            if (memCtx.isNotBlank()) append("LONG-TERM MEMORY: ").append(memCtx).append('\n')
            if (todoCtx.isNotBlank()) append("OPEN COMMITMENTS: ").append(todoCtx).append('\n')
            if (unreadNotifSummary.isNotBlank()) append("UNREAD NOTIFICATIONS: ").append(unreadNotifSummary.take(260)).append('\n')
        }

        sessionTurns.add(ConversationTurn("user", utterance))
        while (sessionTurns.size > 10) sessionTurns.removeAt(0)

        val payload = buildJsonObject {
            put("model", "sarvam-105b")
            put("temperature", 0.55)
            put("max_tokens", 320)
            put("reasoning_effort", JsonNull)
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
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val t0 = System.nanoTime()
        try {
            httpClient.newCall(req).execute().use { resp ->
                val latMs = (System.nanoTime() - t0) / 1_000_000.0
                if (!resp.isSuccessful) {
                    return@withContext CompanionReply(
                        spokenReply = "I hit a quick network hiccup. Say that again?",
                        shouldContinueListening = true,
                        latencyMs = latMs
                    )
                }
                val raw = resp.body?.string().orEmpty()
                val content = json.parseToJsonElement(raw).jsonObject["choices"]
                    ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                    ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty().trim()

                var cleanReply = content
                var remembered: String? = null
                var addedTodo: String? = null

                REMEMBER_TAG_RE.find(cleanReply)?.let { m ->
                    val cat = m.groupValues[1].trim().ifBlank { "general" }
                    val fact = m.groupValues[2].trim()
                    if (fact.isNotBlank()) {
                        memoryStore.remember(cat, fact)
                        remembered = fact
                    }
                    cleanReply = cleanReply.replace(m.value, "").trim()
                }
                TODO_TAG_RE.find(cleanReply)?.let { m ->
                    val title = m.groupValues[1].trim()
                    val due = m.groupValues[2].trim()
                    if (title.isNotBlank()) {
                        commitmentStore.add(title, due, source = "Voice")
                        addedTodo = title
                    }
                    cleanReply = cleanReply.replace(m.value, "").trim()
                }

                cleanReply = cleanReply.replace(Regex("[*_#`]+"), "").trim()
                if (cleanReply.isBlank()) cleanReply = "Got it, I've saved that for you."

                sessionTurns.add(ConversationTurn("assistant", cleanReply))
                val isFarewell = FAREWELL_RE.containsMatchIn(utterance)
                CompanionReply(
                    spokenReply = cleanReply,
                    rememberedFact = remembered,
                    addedCommitment = addedTodo,
                    shouldContinueListening = !isFarewell,
                    latencyMs = latMs
                )
            }
        } catch (_: Exception) {
            CompanionReply("Couldn't reach Sarvam right now — check your connection.", shouldContinueListening = false)
        }
    }

    companion object {
        private val REMEMBER_TAG_RE = Regex("""\[REMEMBER:\s*([^|\]]+)\|\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
        private val TODO_TAG_RE = Regex("""\[TODO:\s*([^|\]]+)(?:\|\s*([^\]]*))?\]""", RegexOption.IGNORE_CASE)
        private val FAREWELL_RE = Regex("""\b(bye|good\s*night|thanks\s*aagna|that's\s*all|stop\s*listening|see\s*you)\b""", RegexOption.IGNORE_CASE)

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
