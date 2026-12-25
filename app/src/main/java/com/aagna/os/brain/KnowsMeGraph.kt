package com.aagna.os.brain

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aagna.os.security.PrivacyRedactor
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.pow

// =============================================================================
// AAGNA v6.0 "KNOWS ME ENGINE" — 5-LAYER ENCRYPTED PERSONAL MEMORY & LIFE GRAPH
// =============================================================================

enum class MemoryLayer { IDENTITY, PEOPLE, GOAL, PREFERENCE, EPISODIC }
enum class PrefPolarity { LIKE, DISLIKE, STRICT_AVOID }

@Serializable
data class CoreIdentity(
    val displayName: String = "",
    val roleSummary: String = "",
    val city: String = "",
    val languagesCsv: String = "en-IN",
    val preferredTone: String = "warm, concise",
    val wakeWindow: String = "07:00",
    val sleepWindow: String = "23:00",
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class PersonNode(
    val id: String = UUID.randomUUID().toString().take(8),
    val canonicalName: String,
    val relationship: String = "contact",
    val aliases: List<String> = emptyList(),
    val phone: String = "",
    val notes: String = "",
    val closeness: Float = 0.7f,
    val lastMentionedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class ActiveGoal(
    val id: String = UUID.randomUUID().toString().take(8),
    val canonicalKey: String,
    val title: String,
    val category: String = "personal",
    val dueHint: String = "",
    val priority: Float = 0.75f,
    val completed: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class PreferenceHabit(
    val id: String = UUID.randomUUID().toString().take(8),
    val slotKey: String,
    val domain: String = "general",
    val value: String,
    val polarity: PrefPolarity = PrefPolarity.LIKE,
    val strength: Float = 0.7f,
    val supersededValue: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class EpisodicMoment(
    val id: String = UUID.randomUUID().toString().take(8),
    val summary: String,
    val domain: String = "general",
    val importance: Float = 0.65f,
    val halfLifeDays: Float = 30f,
    val occurredAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class ForgottenTombstone(
    val fingerprint: String,
    val blockUntilMs: Long
)

@Serializable
data class KnowsMeSnapshot(
    val identity: CoreIdentity = CoreIdentity(),
    val people: List<PersonNode> = emptyList(),
    val goals: List<ActiveGoal> = emptyList(),
    val preferences: List<PreferenceHabit> = emptyList(),
    val episodes: List<EpisodicMoment> = emptyList(),
    val tombstones: List<ForgottenTombstone> = emptyList()
)

/**
 * Encrypted on-device 5-layer Personal Knowledge Graph:
 * - Core Identity, Inner Circle People Graph, Active Goals, Preferences/Habits, Episodic Moments
 * - Token-budgeted (<550 chars) relevance-ranked injector with exponential recency decay
 * - 90-day Forgotten Tombstones so deleted facts never silently reappear
 * - Local "What do you know about me?" transparency + 4-level Instant Forget & Nuclear Wipe
 */
class KnowsMeGraphStore(context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefs: SharedPreferences = createGraphPrefs(context.applicationContext)

    fun load(): KnowsMeSnapshot {
        val raw = prefs.getString(KEY_GRAPH, null) ?: return KnowsMeSnapshot()
        return runCatching { json.decodeFromString(KnowsMeSnapshot.serializer(), raw) }
            .getOrElse { KnowsMeSnapshot() }
    }

    private fun save(snap: KnowsMeSnapshot) {
        prefs.edit().putString(KEY_GRAPH, json.encodeToString(snap)).apply()
    }

    fun updateIdentity(transform: (CoreIdentity) -> CoreIdentity) {
        val snap = load()
        save(snap.copy(identity = transform(snap.identity).copy(updatedAtMs = System.currentTimeMillis())))
    }

    fun upsertPerson(
        name: String,
        relationship: String = "contact",
        aliases: List<String> = emptyList(),
        phone: String = "",
        notes: String = "",
        explicitUser: Boolean = true
    ): PersonNode? {
        val cleanName = PrivacyRedactor.redact(name).sanitizedText.trim().take(48)
        if (cleanName.isBlank()) return null
        val snap = load()
        val fp = fingerprint(MemoryLayer.PEOPLE, cleanName)
        if (!explicitUser && isTombstoned(snap, fp)) return null

        val list = snap.people.toMutableList()
        val existingIdx = list.indexOfFirst {
            it.canonicalName.equals(cleanName, true) ||
                it.aliases.any { a -> a.equals(cleanName, true) }
        }
        val merged = if (existingIdx >= 0) {
            val prev = list[existingIdx]
            prev.copy(
                relationship = relationship.ifBlank { prev.relationship },
                aliases = (prev.aliases + aliases).map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                phone = phone.ifBlank { prev.phone },
                notes = notes.ifBlank { prev.notes }.take(120),
                closeness = (prev.closeness + 0.08f).coerceAtMost(1f),
                lastMentionedAtMs = System.currentTimeMillis()
            ).also { list[existingIdx] = it }
        } else {
            PersonNode(
                canonicalName = cleanName,
                relationship = relationship.ifBlank { "contact" },
                aliases = aliases.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                phone = phone.trim(),
                notes = notes.trim().take(120)
            ).also { list.add(0, it) }
        }
        save(snap.copy(people = list.take(50)))
        return merged
    }

    fun upsertGoal(title: String, category: String = "personal", dueHint: String = "", explicitUser: Boolean = true): ActiveGoal? {
        val clean = PrivacyRedactor.redact(title).sanitizedText.trim().take(64)
        if (clean.isBlank()) return null
        val key = "${category.lowercase()}:${clean.lowercase().replace(Regex("[^a-z0-9]+"), "_").take(32)}"
        val snap = load()
        val fp = fingerprint(MemoryLayer.GOAL, key)
        if (!explicitUser && isTombstoned(snap, fp)) return null

        val list = snap.goals.toMutableList()
        val idx = list.indexOfFirst { it.canonicalKey == key || it.title.equals(clean, true) }
        val item = if (idx >= 0) {
            list[idx].copy(
                title = clean,
                dueHint = dueHint.ifBlank { list[idx].dueHint }.take(32),
                completed = false,
                updatedAtMs = System.currentTimeMillis()
            ).also { list[idx] = it }
        } else {
            ActiveGoal(canonicalKey = key, title = clean, category = category.lowercase(), dueHint = dueHint.take(32))
                .also { list.add(0, it) }
        }
        save(snap.copy(goals = list.take(30)))
        return item
    }

    fun upsertPreference(
        slotKey: String,
        domain: String,
        value: String,
        polarity: PrefPolarity = PrefPolarity.LIKE,
        explicitUser: Boolean = true
    ): PreferenceHabit? {
        val cleanVal = PrivacyRedactor.redact(value).sanitizedText.trim().take(72)
        if (cleanVal.isBlank()) return null
        val cleanSlot = slotKey.lowercase().trim().ifBlank { "${domain.lowercase()}:pref" }
        val snap = load()
        val fp = fingerprint(MemoryLayer.PREFERENCE, "$cleanSlot:$cleanVal")
        if (!explicitUser && isTombstoned(snap, fp)) return null

        val list = snap.preferences.toMutableList()
        val idx = list.indexOfFirst { it.slotKey == cleanSlot }
        val item = if (idx >= 0) {
            val prev = list[idx]
            // Safety rule: STRICT_AVOID (e.g. allergies) cannot be silently overwritten by inferred turns
            if (prev.polarity == PrefPolarity.STRICT_AVOID && !explicitUser) return prev
            val sameVal = prev.value.equals(cleanVal, true)
            prev.copy(
                value = cleanVal,
                polarity = polarity,
                strength = if (sameVal) (prev.strength + 0.1f).coerceAtMost(1f) else prev.strength,
                supersededValue = if (sameVal) prev.supersededValue else prev.value,
                updatedAtMs = System.currentTimeMillis()
            ).also { list[idx] = it }
        } else {
            PreferenceHabit(slotKey = cleanSlot, domain = domain.lowercase(), value = cleanVal, polarity = polarity)
                .also { list.add(0, it) }
        }
        save(snap.copy(preferences = list.take(50)))
        return item
    }

    fun addEpisode(summary: String, domain: String = "general", importance: Float = 0.65f, explicitUser: Boolean = false): EpisodicMoment? {
        val clean = PrivacyRedactor.redact(summary).sanitizedText.trim().take(120)
        if (clean.length < 6) return null
        val snap = load()
        val fp = fingerprint(MemoryLayer.EPISODIC, clean)
        if (!explicitUser && isTombstoned(snap, fp)) return null

        val list = snap.episodes.toMutableList()
        list.removeAll { it.summary.equals(clean, true) }
        val ep = EpisodicMoment(summary = clean, domain = domain.lowercase(), importance = importance.coerceIn(0.2f, 1f))
        list.add(0, ep)
        save(snap.copy(episodes = list.take(80)))
        return ep
    }

    fun forgetPerson(id: String) {
        val snap = load()
        val target = snap.people.firstOrNull { it.id == id } ?: return
        val fp = fingerprint(MemoryLayer.PEOPLE, target.canonicalName)
        val terms = (listOf(target.canonicalName) + target.aliases).map { it.lowercase() }
        val prunedEps = snap.episodes.filterNot { ep -> terms.any { it.length >= 3 && ep.summary.lowercase().contains(it) } }
        save(
            snap.copy(
                people = snap.people.filterNot { it.id == id },
                episodes = prunedEps,
                tombstones = addTombstone(snap.tombstones, fp)
            )
        )
    }

    fun forgetGoal(id: String) {
        val snap = load()
        val target = snap.goals.firstOrNull { it.id == id } ?: return
        save(
            snap.copy(
                goals = snap.goals.filterNot { it.id == id },
                tombstones = addTombstone(snap.tombstones, fingerprint(MemoryLayer.GOAL, target.canonicalKey))
            )
        )
    }

    fun forgetPreference(id: String) {
        val snap = load()
        val target = snap.preferences.firstOrNull { it.id == id } ?: return
        save(
            snap.copy(
                preferences = snap.preferences.filterNot { it.id == id },
                tombstones = addTombstone(snap.tombstones, fingerprint(MemoryLayer.PREFERENCE, "${target.slotKey}:${target.value}"))
            )
        )
    }

    fun forgetEpisode(id: String) {
        val snap = load()
        val target = snap.episodes.firstOrNull { it.id == id } ?: return
        save(
            snap.copy(
                episodes = snap.episodes.filterNot { it.id == id },
                tombstones = addTombstone(snap.tombstones, fingerprint(MemoryLayer.EPISODIC, target.summary))
            )
        )
    }

    /** Nuclear Wipe: clears all 5 layers immediately. */
    fun wipeAll() {
        prefs.edit().clear().apply()
    }

    /** Dynamic STT keyterms extracted from Inner Circle People Graph & User City. */
    fun extractDynamicKeyterms(limit: Int = 20): List<String> {
        val snap = load()
        val terms = mutableListOf<String>()
        if (snap.identity.displayName.isNotBlank()) terms += snap.identity.displayName
        if (snap.identity.city.isNotBlank()) terms += snap.identity.city
        snap.people.take(12).forEach { p ->
            terms += p.canonicalName
            terms += p.aliases
        }
        return terms.map { it.trim().take(64) }.filter { it.length >= 2 }.distinct().take(limit)
    }

    /**
     * Local zero-hallucination answer for "What do you know about me?"
     */
    fun buildTransparencySummary(): String {
        val snap = load()
        val parts = mutableListOf<String>()
        val id = snap.identity
        if (id.displayName.isNotBlank()) {
            val roleCity = listOf(id.roleSummary, id.city).filter { it.isNotBlank() }.joinToString(" in ")
            parts += if (roleCity.isNotBlank()) "You're ${id.displayName}, $roleCity" else "Your name is ${id.displayName}"
        }
        if (snap.people.isNotEmpty()) {
            parts += "Your inner circle includes " + snap.people.take(4).joinToString(", ") {
                "${it.canonicalName} (${it.relationship})"
            }
        }
        val activeGoals = snap.goals.filterNot { it.completed }
        if (activeGoals.isNotEmpty()) {
            parts += "Your active goals are " + activeGoals.take(3).joinToString(", ") { it.title }
        }
        if (snap.preferences.isNotEmpty()) {
            parts += "I remember preferences like " + snap.preferences.take(4).joinToString(", ") { it.value }
        }
        if (parts.isEmpty()) {
            return "I'm still getting to know you. Tell me your name, favorite food, or people you care about anytime."
        }
        return parts.joinToString(". ") + ". You can edit or forget anything anytime in Aagna."
    }

    /**
     * Deterministic fast distiller for natural personal facts in user utterances (zero LLM latency).
     */
    fun distillFromUtteranceFast(utterance: String, incognito: Boolean): String? {
        if (incognito) return null
        val clean = PrivacyRedactor.redact(utterance).sanitizedText.trim()
        if (clean.length < 10) return null

        // "My name is X" / "Call me X"
        NAME_RE.find(clean)?.let { m ->
            val name = m.groupValues[1].trim()
            if (name.length in 2..28) {
                updateIdentity { it.copy(displayName = name) }
                return "Name: $name"
            }
        }
        // "I live in X" / "I'm from X"
        CITY_RE.find(clean)?.let { m ->
            val city = m.groupValues[1].trim()
            if (city.length in 2..36) {
                updateIdentity { it.copy(city = city) }
                return "City: $city"
            }
        }
        // "I'm allergic to X" -> STRICT_AVOID
        ALLERGY_RE.find(clean)?.let { m ->
            val item = m.groupValues[1].trim()
            if (item.length in 2..40) {
                upsertPreference("health:allergy_${item.lowercase().take(16)}", "food", "allergic to $item", PrefPolarity.STRICT_AVOID, explicitUser = true)
                return "Allergy: $item"
            }
        }
        // "My <relation> is <Name>" (e.g. "my roommate is Rohan", "my mom is Lakshmi")
        RELATION_RE.find(clean)?.let { m ->
            val rel = m.groupValues[1].trim().lowercase()
            val person = m.groupValues[2].trim()
            if (person.length in 2..32) {
                upsertPerson(person, relationship = rel, explicitUser = true)
                return "$person ($rel)"
            }
        }
        // "I love / prefer / hate X"
        PREF_RE.find(clean)?.let { m ->
            val verb = m.groupValues[1].lowercase()
            val obj = m.groupValues[2].trim().take(50)
            if (obj.length in 3..50) {
                val pol = if (verb in setOf("hate", "dislike", "don't like")) PrefPolarity.DISLIKE else PrefPolarity.LIKE
                val slot = "pref:${obj.lowercase().replace(Regex("[^a-z0-9]+"), "_").take(20)}"
                upsertPreference(slot, "general", "${if (pol == PrefPolarity.DISLIKE) "dislikes " else ""}$obj", pol, explicitUser = true)
                return "Preference: $obj"
            }
        }
        return null
    }

    /**
     * Token-budgeted (<550 chars) relevance-ranked Memory Injector for Sarvam LLM prompts.
     */
    fun buildPromptBlock(query: String, nowMs: Long = System.currentTimeMillis()): String {
        val snap = load()
        return KnowsMeInjector.buildPromptBlock(snap, query, nowMs)
    }

    private fun isTombstoned(snap: KnowsMeSnapshot, fp: String): Boolean {
        val now = System.currentTimeMillis()
        return snap.tombstones.any { it.fingerprint == fp && it.blockUntilMs > now }
    }

    private fun addTombstone(existing: List<ForgottenTombstone>, fp: String): List<ForgottenTombstone> {
        val now = System.currentTimeMillis()
        val blockUntil = now + 90L * 86_400_000L
        return (existing.filter { it.blockUntilMs > now && it.fingerprint != fp } + ForgottenTombstone(fp, blockUntil)).takeLast(100)
    }

    private fun fingerprint(layer: MemoryLayer, key: String): String {
        val raw = "${layer.name}:${key.lowercase().trim()}"
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun createGraphPrefs(ctx: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                ctx,
                "aagna_knows_me_graph_v6",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            ctx.getSharedPreferences("aagna_knows_me_graph_v6_fb", Context.MODE_PRIVATE)
        }
    }

    companion object {
        private const val KEY_GRAPH = "graph_json_v6"
        private val NAME_RE = Regex("""(?i)\b(?:my\s+name\s+is|call\s+me)\s+([A-Za-z][A-Za-z\s]{1,26}?)(?:[.,!?]|$)""")
        private val CITY_RE = Regex("""(?i)\b(?:i\s+live\s+in|i(?:'m|\s+am)\s+from)\s+([A-Za-z][A-Za-z\s]{1,30}?)(?:[.,!?]|$)""")
        private val ALLERGY_RE = Regex("""(?i)\b(?:i(?:'m|\s+am)\s+allergic\s+to|allergy\s+to)\s+([A-Za-z][A-Za-z\s]{1,34}?)(?:[.,!?]|$)""")
        private val RELATION_RE = Regex("""(?i)\bmy\s+(mom|mother|amma|dad|father|nanna|sister|brother|roommate|friend|boss|manager|partner|wife|husband)\s+(?:is|name\s+is)\s+([A-Za-z][A-Za-z\s]{1,26}?)(?:[.,!?]|$)""")
        private val PREF_RE = Regex("""(?i)\bi\s+(love|prefer|really\s+like|hate|dislike|don't\s+like)\s+([A-Za-z0-9\s]{3,42}?)(?:[.,!?]|$)""")
    }
}

/**
 * Pure Kotlin relevance-ranked <550-char memory packer (easily unit-testable without Android Context).
 * Score(m, q, t) = 0.45*R + 0.25*I + 0.15*D + 0.15*U + B_safety
 */
object KnowsMeInjector {
    const val MAX_TOTAL_CHARS = 549
    private const val HEADER = "[USER_MEMORY v6]\n"
    private const val FOOTER = "\n[/USER_MEMORY]"

    private data class Candidate(val layer: MemoryLayer, val compactText: String, val score: Double)

    fun buildPromptBlock(snap: KnowsMeSnapshot, query: String, nowMs: Long = System.currentTimeMillis()): String {
        val qTokens = tokenize(query)
        val foodOrHealthQuery = qTokens.any { it in setOf("food", "eat", "order", "swiggy", "zomato", "dinner", "lunch", "breakfast", "snack", "allergy", "coffee", "tea") }
        val candidates = mutableListOf<Candidate>()

        // People
        snap.people.forEach { p ->
            val pTokens = tokenize("${p.canonicalName} ${p.relationship} ${p.aliases.joinToString(" ")} ${p.notes}")
            val exactAlias = (listOf(p.canonicalName, p.relationship) + p.aliases).any { a -> a.length >= 2 && query.contains(a, ignoreCase = true) }
            val r = if (exactAlias) 1.0 else jaccard(qTokens, pTokens)
            val d = decay(nowMs, p.lastMentionedAtMs, 120.0)
            val score = 0.45 * r + 0.25 * p.closeness + 0.15 * d
            val notePart = if (p.notes.isNotBlank()) ",${p.notes.take(28)}" else ""
            candidates += Candidate(MemoryLayer.PEOPLE, "${p.canonicalName}(${p.relationship}$notePart)", score)
        }

        // Goals
        snap.goals.filterNot { it.completed }.forEach { g ->
            val r = jaccard(qTokens, tokenize("${g.title} ${g.category} ${g.dueHint}"))
            val d = decay(nowMs, g.updatedAtMs, 90.0)
            val u = if (g.dueHint.isNotBlank()) 0.75 else 0.35
            val score = 0.45 * r + 0.25 * g.priority + 0.15 * d + 0.15 * u
            val due = if (g.dueHint.isNotBlank()) "(${g.dueHint})" else ""
            candidates += Candidate(MemoryLayer.GOAL, "${g.title}$due", score)
        }

        // Preferences
        snap.preferences.forEach { pr ->
            val r = jaccard(qTokens, tokenize("${pr.domain} ${pr.slotKey} ${pr.value}"))
            val d = decay(nowMs, pr.updatedAtMs, 120.0)
            val safetyBoost = if (pr.polarity == PrefPolarity.STRICT_AVOID && foodOrHealthQuery) 0.50 else 0.0
            val score = 0.45 * r + 0.25 * pr.strength + 0.15 * d + safetyBoost
            val tag = if (pr.polarity == PrefPolarity.STRICT_AVOID) "AVOID:" else ""
            candidates += Candidate(MemoryLayer.PREFERENCE, "$tag${pr.value}", score)
        }

        // Episodes
        snap.episodes.forEach { ep ->
            val r = jaccard(qTokens, tokenize("${ep.domain} ${ep.summary}"))
            val d = decay(nowMs, ep.occurredAtMs, ep.halfLifeDays.toDouble())
            val score = 0.45 * r + 0.25 * ep.importance + 0.15 * d
            candidates += Candidate(MemoryLayer.EPISODIC, ep.summary.take(64), score)
        }

        val idParts = listOfNotNull(
            snap.identity.displayName,
            snap.identity.roleSummary,
            snap.identity.city,
            snap.identity.languagesCsv.takeIf { it.isNotBlank() }
        ).map { sanitizeField(it) }.filter { it.isNotBlank() }

        val ranked = candidates.filter { it.score >= 0.20 }.sortedByDescending { it.score }
        if (idParts.isEmpty() && ranked.isEmpty()) return ""

        val sb = StringBuilder(MAX_TOTAL_CHARS)
        sb.append(HEADER)
        if (idParts.isNotEmpty()) {
            sb.append("ID: ").append(idParts.joinToString(" | ").take(86)).append('\n')
        }

        val budget = MAX_TOTAL_CHARS - FOOTER.length
        val buckets = linkedMapOf<MemoryLayer, MutableList<String>>()
        for (item in ranked) {
            val clean = sanitizeField(item.compactText)
            if (clean.isEmpty()) continue
            val list = buckets.getOrPut(item.layer) { mutableListOf() }
            val prefixLen = prefixFor(item.layer).length
            val delta = clean.length + if (list.isEmpty()) prefixLen + 1 else 2
            val currentBucketsChars = buckets.entries.sumOf { (layer, entries) ->
                if (entries.isEmpty()) 0 else prefixFor(layer).length + entries.joinToString("; ").length + 1
            }
            if (sb.length + currentBucketsChars + delta <= budget) {
                list.add(clean)
            }
        }
        buckets.forEach { (layer, entries) ->
            if (entries.isNotEmpty()) {
                sb.append(prefixFor(layer)).append(entries.joinToString("; ")).append('\n')
            }
        }
        return sb.toString().trimEnd() + FOOTER
    }

    private fun prefixFor(layer: MemoryLayer): String = when (layer) {
        MemoryLayer.PEOPLE -> "PPL: "
        MemoryLayer.GOAL -> "GOALS: "
        MemoryLayer.PREFERENCE -> "PREFS: "
        MemoryLayer.EPISODIC -> "EP: "
        MemoryLayer.IDENTITY -> ""
    }

    private fun decay(nowMs: Long, thenMs: Long, halfLifeDays: Double): Double {
        val days = ((nowMs - thenMs).coerceAtLeast(0L)) / 86_400_000.0
        return 0.5.pow(days / halfLifeDays.coerceAtLeast(1.0))
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase().split(Regex("[^a-z0-9\\u0900-\\u0C7F]+")).filter { it.length >= 2 }.toSet()

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }
        val union = a.size + b.size - inter
        return if (union > 0) inter.toDouble() / union.toDouble() else 0.0
    }

    private fun sanitizeField(raw: String): String =
        raw.replace(Regex("[\\[\\]\\r\\n\\t]+"), " ").trim()
}
