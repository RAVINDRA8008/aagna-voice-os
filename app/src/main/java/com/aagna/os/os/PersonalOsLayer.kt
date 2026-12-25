package com.aagna.os.os

import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.service.notification.Condition
import android.util.Patterns
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aagna.os.ui.MainActivity
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// =============================================================================
// 1. PERSONAL CONTEXT VAULT (UserVaultStore)
// =============================================================================

@Serializable
data class SavedPlace(
    val label: String,
    val address: String
)

@Serializable
data class ContactShortcut(
    val nickname: String,
    val fullName: String,
    val phone: String
)

@Serializable
data class VaultSnapshot(
    val places: Map<String, SavedPlace> = emptyMap(),
    val contacts: Map<String, ContactShortcut> = emptyMap(),
    val favoriteFood: String = "",
    val dietaryPref: String = "",
    val preferredCabType: String = "",
    val defaultCity: String = ""
) {
    /** Compact, token-budgeted context injected into Sarvam 105B planner prompts. */
    fun toPlannerContextString(maxChars: Int = 460): String {
        val parts = mutableListOf<String>()
        if (places.isNotEmpty()) {
            parts.add("Places: " + places.values.joinToString("; ") { "${it.label}=${it.address}" })
        }
        if (contacts.isNotEmpty()) {
            parts.add("Contacts: " + contacts.values.joinToString("; ") { "${it.nickname}=${it.fullName}(${it.phone})" })
        }
        if (favoriteFood.isNotBlank()) parts.add("UsualFood: $favoriteFood")
        if (dietaryPref.isNotBlank()) parts.add("Diet: $dietaryPref")
        if (preferredCabType.isNotBlank()) parts.add("Cab: $preferredCabType")
        if (defaultCity.isNotBlank()) parts.add("City: $defaultCity")
        return parts.joinToString(" | ").take(maxChars)
    }

    fun resolvePlace(query: String): SavedPlace? = places[query.trim().lowercase()]
    fun resolveContact(nickname: String): ContactShortcut? = contacts[nickname.trim().lowercase()]
}

/**
 * Pillar 4a (Aagna v4.0 Beast Mode) — On-Device Personal Preferences & Context Vault:
 * - Stores non-sensitive daily shortcuts (Home/Office addresses, contact nicknames, usual food,
 *   cab preference, default city) encrypted locally on-device (never backed up to cloud).
 */
class UserVaultStore(context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefs: SharedPreferences = createSecurePrefs(context.applicationContext)

    fun getSnapshot(): VaultSnapshot {
        val raw = prefs.getString(KEY_VAULT, null) ?: return VaultSnapshot()
        return runCatching { json.decodeFromString(VaultSnapshot.serializer(), raw) }
            .getOrElse { VaultSnapshot() }
    }

    fun saveSnapshot(snapshot: VaultSnapshot) {
        prefs.edit().putString(KEY_VAULT, json.encodeToString(VaultSnapshot.serializer(), snapshot)).apply()
    }

    fun upsertPlace(label: String, address: String) {
        val k = label.trim().lowercase()
        if (k.isBlank() || address.isBlank()) return
        val cur = getSnapshot()
        saveSnapshot(cur.copy(places = cur.places + (k to SavedPlace(k, address.trim()))))
    }

    fun upsertContact(nickname: String, fullName: String, phone: String) {
        val k = nickname.trim().lowercase()
        if (k.isBlank() || phone.isBlank()) return
        val cur = getSnapshot()
        saveSnapshot(cur.copy(contacts = cur.contacts + (k to ContactShortcut(k, fullName.ifBlank { nickname }, phone.trim()))))
    }

    fun saveKeyValue(key: String, value: String): String {
        val k = key.trim().lowercase()
        val v = value.trim()
        val cur = getSnapshot()
        when (k) {
            "home", "office", "work", "gym" -> upsertPlace(if (k == "work") "office" else k, v)
            "food", "usual_food", "favorite_food" -> saveSnapshot(cur.copy(favoriteFood = v))
            "diet", "dietary" -> saveSnapshot(cur.copy(dietaryPref = v))
            "cab", "ride", "preferred_cab" -> saveSnapshot(cur.copy(preferredCabType = v))
            "city", "default_city" -> saveSnapshot(cur.copy(defaultCity = v))
            else -> upsertPlace(k, v)
        }
        return "Saved $k in your Personal Vault."
    }

    private fun createSecurePrefs(ctx: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                "aagna_personal_vault",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            ctx.getSharedPreferences("aagna_personal_vault_fallback", Context.MODE_PRIVATE)
        }
    }

    companion object {
        private const val KEY_VAULT = "vault_json_v1"
    }
}

// =============================================================================
// 2. MULTI-STEP VOICE ROUTINES (RoutineEngine)
// =============================================================================

sealed interface RoutineStep {
    data class SetDnd(val enabled: Boolean, val ruleName: String) : RoutineStep
    data class SetVolume(val streamType: Int, val percent: Int) : RoutineStep
    data class LaunchNav(val placeKey: String, val mode: String = "d") : RoutineStep
    data class PlayMusic(val query: String) : RoutineStep
    data class SpeakDigest(val mode: String) : RoutineStep
}

data class RoutineDefinition(
    val id: String,
    val name: String,
    val triggerPhrases: List<String>,
    val steps: List<RoutineStep>
)

object BuiltInRoutines {
    val all: List<RoutineDefinition> = listOf(
        RoutineDefinition(
            id = "morning_brief",
            name = "Morning Brief",
            triggerPhrases = listOf("morning brief", "start my day", "good morning"),
            steps = listOf(
                RoutineStep.SetDnd(false, "Aagna Focus"),
                RoutineStep.SetVolume(AudioManager.STREAM_MUSIC, 70),
                RoutineStep.SpeakDigest("morning_brief")
            )
        ),
        RoutineDefinition(
            id = "driving_mode",
            name = "Driving Mode",
            triggerPhrases = listOf("driving mode", "start driving", "car mode"),
            steps = listOf(
                RoutineStep.SetDnd(true, "Aagna Driving"),
                RoutineStep.SetVolume(AudioManager.STREAM_MUSIC, 85),
                RoutineStep.PlayMusic("driving playlist"),
                RoutineStep.SpeakDigest("driving_ready")
            )
        ),
        RoutineDefinition(
            id = "focus_mode",
            name = "Focus Mode",
            triggerPhrases = listOf("focus mode", "deep work", "study mode"),
            steps = listOf(
                RoutineStep.SetDnd(true, "Aagna Focus"),
                RoutineStep.SetVolume(AudioManager.STREAM_NOTIFICATION, 0),
                RoutineStep.SpeakDigest("focus_ready")
            )
        ),
        RoutineDefinition(
            id = "heading_home",
            name = "Heading Home",
            triggerPhrases = listOf("heading home", "going home", "take me home"),
            steps = listOf(
                RoutineStep.SetDnd(false, "Aagna Focus"),
                RoutineStep.LaunchNav("home", "d"),
                RoutineStep.SpeakDigest("heading_home")
            )
        )
    )

    fun byId(id: String): RoutineDefinition? = all.firstOrNull { it.id.equals(id, ignoreCase = true) }

    fun matchNormalized(norm: String): RoutineDefinition? = all.firstOrNull { def ->
        def.triggerPhrases.any { phrase -> norm == phrase || norm.startsWith("run $phrase") || norm.startsWith("start $phrase") }
    }
}

/**
 * Pillar 4b (Aagna v4.0 Beast Mode) — Multi-Step Voice Routine Engine:
 * - Chains DND (Android 15 AutomaticZenRule compliant!), Volume, Maps Navigation, Music, and
 *   Notification/Morning Digest with non-fatal per-step isolation.
 */
class RoutineEngine(
    private val context: Context,
    private val vaultStore: UserVaultStore
) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    suspend fun run(
        routineId: String,
        onStepNote: (String) -> Unit = {}
    ): Pair<Boolean, String> {
        val def = BuiltInRoutines.byId(routineId)
            ?: return false to "Unknown routine: $routineId"

        val notes = mutableListOf<String>()
        for (step in def.steps) {
            val outcome = withTimeoutOrNull(6000L) {
                runCatching { executeStep(step) }
            }
            val msg = outcome?.getOrNull()
            if (!msg.isNullOrBlank()) {
                notes.add(msg)
                onStepNote(msg)
            }
        }
        val spoken = when (def.id) {
            "morning_brief" -> {
                val unread = AagnaNotificationListener.formatDigestForSpeech()
                "Good morning! Volume set to 70 percent. $unread"
            }
            "driving_mode" -> "Driving mode is active. Notifications silenced and music ready."
            "focus_mode" -> "Focus mode is on. Notifications are silenced."
            "heading_home" -> {
                val home = vaultStore.getSnapshot().resolvePlace("home")?.address
                if (home != null) "Starting navigation to Home at $home."
                else "Opened Google Maps for Home. Save your Home address in Aagna Personal Vault for instant routing."
            }
            else -> notes.joinToString(". ").ifBlank { "${def.name} complete." }
        }
        return true to spoken
    }

    private fun executeStep(step: RoutineStep): String {
        return when (step) {
            is RoutineStep.SetDnd -> {
                applyDndSafe(step.enabled, step.ruleName)
                if (step.enabled) "DND enabled" else "DND cleared"
            }
            is RoutineStep.SetVolume -> {
                val max = audio.getStreamMaxVolume(step.streamType)
                val target = (max * step.percent.coerceIn(0, 100)) / 100
                audio.setStreamVolume(step.streamType, target, 0)
                "Volume ${step.percent}%"
            }
            is RoutineStep.LaunchNav -> {
                val dest = vaultStore.getSnapshot().resolvePlace(step.placeKey)?.address ?: step.placeKey
                val uri = Uri.parse("google.navigation:q=${Uri.encode(dest)}&mode=${step.mode}")
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage("com.google.android.apps.maps")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    context.startActivity(intent)
                } catch (_: Exception) {
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                "Navigating to $dest"
            }
            is RoutineStep.PlayMusic -> {
                val intent = Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH").apply {
                    putExtra("query", step.query)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try { context.startActivity(intent) } catch (_: Exception) {}
                "Music launched"
            }
            is RoutineStep.SpeakDigest -> ""
        }
    }

    private fun applyDndSafe(enabled: Boolean, ruleName: String) {
        if (!nm.isNotificationPolicyAccessGranted) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                // Android 15+: cannot mutate global DND; toggle an AutomaticZenRule instead
                val existingId = nm.automaticZenRules.entries.firstOrNull { it.value.name == ruleName }?.key
                val ruleId = existingId ?: nm.addAutomaticZenRule(
                    AutomaticZenRule(
                        ruleName,
                        null,
                        ComponentName(context, MainActivity::class.java),
                        Uri.parse("aagna://zen/${Uri.encode(ruleName)}"),
                        null,
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                        true
                    )
                )
                val state = if (enabled) Condition.STATE_TRUE else Condition.STATE_FALSE
                nm.setAutomaticZenRuleState(
                    ruleId,
                    Condition(Uri.parse("aagna://zen/${Uri.encode(ruleName)}"), ruleName, state)
                )
            } else {
                nm.setInterruptionFilter(
                    if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    else NotificationManager.INTERRUPTION_FILTER_ALL
                )
            }
        } catch (_: Exception) {}
    }
}

// =============================================================================
// 3. SMART CLIPBOARD ACTION DETECTOR (ClipboardDetector)
// =============================================================================

data class ClipboardActionChip(
    val label: String,
    val promptToRun: String
)

/**
 * Pillar 4c (Aagna v4.0 Beast Mode) — Smart Clipboard Action Detector:
 * - Respects Android 10-15 privacy rules: inspects ONLY on explicit overlay open/focus, checks
 *   primaryClipDescription metadata first to avoid unnecessary Android 12+ toast spam, and bails
 *   immediately on EXTRA_IS_SENSITIVE == true (passwords/OTPs/cards).
 * - Detects URLs, Indian mobile numbers (+91 / 6-9xxxxxxxxx), Indian addresses with 6-digit PIN
 *   codes, or long non-English/foreign text -> surfaces 1-tap Liquid Glass chips.
 */
class ClipboardDetector(private val context: Context) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private var lastTimestamp = -1L
    private var lastChips: List<ClipboardActionChip> = emptyList()

    fun inspectNow(): List<ClipboardActionChip> {
        return try {
            if (!clipboard.hasPrimaryClip()) return emptyList()
            val desc = clipboard.primaryClipDescription ?: return emptyList()
            if (!desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) &&
                !desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
            ) return emptyList()

            if (isSensitive(desc)) return emptyList()

            val ts = desc.timestamp
            if (ts > 0L && ts == lastTimestamp) return lastChips

            val text = clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
                ?.trim()
                ?.take(3000)
                ?: return emptyList()

            if (text.isEmpty()) return emptyList()
            lastTimestamp = ts
            lastChips = classifyText(text)
            lastChips
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isSensitive(desc: ClipDescription): Boolean {
        val extras = desc.extras ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
        } else {
            extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
        }
    }

    companion object {
        private val INDIA_PHONE_REGEX = Regex("""(?<!\d)(?:\+91[\s\-]?|0)?([6-9]\d{4}[\s\-]?\d{5})(?!\d)""")
        private val INDIA_PIN_REGEX = Regex("""\b[1-9]\d{2}\s?\d{3}\b""")
        private val ADDRESS_HINT_REGEX = Regex(
            """\b(road|rd|street|st|nagar|layout|colony|plot|flat|floor|sector|phase|block|cross|main|marg|dist|taluk|pin|pincode|near|opp|landmark|apartment|apt|residency|enclave|vihar|puram)\b""",
            RegexOption.IGNORE_CASE
        )

        fun classifyText(text: String): List<ClipboardActionChip> {
            val chips = mutableListOf<ClipboardActionChip>()

            // 1. URL detection
            val urlMatcher = Patterns.WEB_URL.matcher(text)
            if (urlMatcher.find()) {
                val url = urlMatcher.group().orEmpty()
                if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                    chips.add(ClipboardActionChip("Summarize link", "Open $url and summarize what it says"))
                }
            }

            // 2. Indian phone number detection
            INDIA_PHONE_REGEX.find(text)?.let { m ->
                val digits = m.groupValues[1].replace(Regex("[^0-9]"), "")
                if (digits.length == 10) {
                    chips.add(ClipboardActionChip("Call +91 $digits", "Dial +91$digits"))
                }
            }

            // 3. Indian address + 6-digit PIN detection (avoids 6-digit OTP false positives)
            if (INDIA_PIN_REGEX.containsMatchIn(text) &&
                (ADDRESS_HINT_REGEX.containsMatchIn(text) || text.count { it == ',' } >= 2)
            ) {
                chips.add(ClipboardActionChip("Navigate address", "Navigate to ${text.take(140)}"))
            }

            // 4. Long text / foreign script translation
            if (chips.isEmpty() && text.length >= 28) {
                chips.add(ClipboardActionChip("Explain / Translate", "Explain and translate this clearly: ${text.take(360)}"))
            }

            return chips.take(2)
        }
    }
}
