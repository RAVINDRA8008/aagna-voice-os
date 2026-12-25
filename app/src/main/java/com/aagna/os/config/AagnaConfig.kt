package com.aagna.os.config

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aagna.os.BuildConfig

object SarvamEndpoints {
    const val STT_WS_URL = "wss://api.sarvam.ai/speech-to-text-realtime/ws"
    const val TTS_WS_URL = "wss://api.sarvam.ai/text-to-speech/ws"
    const val TTS_STREAM_URL = "https://api.sarvam.ai/text-to-speech/stream"
    const val CHAT_URL = "https://api.sarvam.ai/v2/chat/completions"
    const val PRISM_URL = "https://api.sarvam.ai/v2/systemone"
}

/**
 * v6.0 Sweet Voice Tuning Presets for bulbul:v4-flash:
 * Eliminates harsh/clipped telephony audio by using warm, unhurried pace,
 * neutral/warm pitch, gentle loudness, and low-jitter temperature.
 */
enum class VoiceWarmthPreset(
    val key: String,
    val label: String,
    val subtitle: String,
    val pace: Double,
    val pitch: Double,
    val loudness: Double,
    val temperature: Double
) {
    SWEET_WARM(
        key = "SWEET_WARM",
        label = "Sweet & Warm",
        subtitle = "Soft, gentle, unhurried companion",
        pace = 0.92,
        pitch = 0.0,
        loudness = 0.90,
        temperature = 0.45
    ),
    CALM_SOFT(
        key = "CALM_SOFT",
        label = "Calm & Soothing",
        subtitle = "Extra-gentle low-pitched warmth",
        pace = 0.88,
        pitch = -0.04,
        loudness = 0.86,
        temperature = 0.40
    ),
    BRIGHT_FRIENDLY(
        key = "BRIGHT_FRIENDLY",
        label = "Bright & Friendly",
        subtitle = "Warm upbeat everyday energy",
        pace = 0.97,
        pitch = 0.02,
        loudness = 0.92,
        temperature = 0.50
    ),
    CRISP_DIRECT(
        key = "CRISP_DIRECT",
        label = "Crisp & Clear",
        subtitle = "Balanced clear pace when busy",
        pace = 1.02,
        pitch = 0.0,
        loudness = 0.94,
        temperature = 0.45
    );

    companion object {
        fun fromKey(key: String?): VoiceWarmthPreset =
            values().firstOrNull { it.key.equals(key, ignoreCase = true) } ?: SWEET_WARM
    }
}

data class SpeakerOption(
    val id: String,
    val displayName: String,
    val vibe: String,
    val langCode: String
)

object VerifiedSpeakers {
    /**
     * Verified sweetest bulbul:v4-flash companion & conversation personas.
     * Switched Telugu default from narration -> kavitha_te_conversation for natural warmth.
     */
    val DEFAULT_BY_LANG: Map<String, String> = mapOf(
        "en-IN" to "aparna_en_companion",
        "hi-IN" to "roopa_hi_companion",
        "te-IN" to "kavitha_te_conversation",
        "ta-IN" to "gokul_ta_narration"
    )

    val SPEAKER_OPTIONS_BY_LANG: Map<String, List<SpeakerOption>> = mapOf(
        "en-IN" to listOf(
            SpeakerOption("aparna_en_companion", "Aparna", "Warm & gentle companion", "en-IN"),
            SpeakerOption("sanchita_en_companion", "Sanchita", "Soft & friendly tone", "en-IN"),
            SpeakerOption("ishita_enhi_companion", "Ishita", "Intimate, slow & expressive", "en-IN"),
            SpeakerOption("shubh_enhi_banking", "Shubh", "Warm soft-spoken male", "en-IN")
        ),
        "hi-IN" to listOf(
            SpeakerOption("roopa_hi_companion", "Roopa", "Soothing & soft-spoken", "hi-IN"),
            SpeakerOption("ritu_hi_customer_warm", "Ritu", "Warm conversational", "hi-IN"),
            SpeakerOption("aparna_hi_customer", "Aparna", "Friendly & clear", "hi-IN"),
            SpeakerOption("shubh_hi_ecomm", "Shubh", "Calm soft male", "hi-IN")
        ),
        "te-IN" to listOf(
            SpeakerOption("kavitha_te_conversation", "Kavitha", "Warm natural Telugu", "te-IN"),
            SpeakerOption("pooja_te_conversation", "Pooja", "Sweet friendly Telugu", "te-IN"),
            SpeakerOption("kavitha_te_narration", "Kavitha Classic", "Clear storytelling", "te-IN")
        ),
        "ta-IN" to listOf(
            SpeakerOption("gokul_ta_narration", "Gokul", "Steady Tamil voice", "ta-IN")
        )
    )

    val ALL_BY_LANG: Map<String, List<String>> =
        SPEAKER_OPTIONS_BY_LANG.mapValues { (_, list) -> list.map { it.id } }

    val EXPRESSIVE_SAFE_BY_LANG: Map<String, String> = DEFAULT_BY_LANG

    val INDIC_LANGS: Set<String> = setOf("hi-IN", "te-IN", "ta-IN")

    val DEFAULT_KEYTERMS: List<String> = listOf(
        "Aagna", "Swiggy", "Zomato", "Blinkit", "Zepto", "Uber", "Ola", "Rapido",
        "WhatsApp", "PhonePe", "Paytm", "GPay", "UPI", "Amma", "Nanna", "Secunderabad", "Hyderabad"
    )

    fun speakerFor(langCode: String): String =
        DEFAULT_BY_LANG[langCode] ?: DEFAULT_BY_LANG.getValue("en-IN")

    fun optionsFor(langCode: String): List<SpeakerOption> =
        SPEAKER_OPTIONS_BY_LANG[langCode] ?: SPEAKER_OPTIONS_BY_LANG.getValue("en-IN")

    fun expressiveSpeakerFor(langCode: String): String =
        EXPRESSIVE_SAFE_BY_LANG[langCode] ?: EXPRESSIVE_SAFE_BY_LANG.getValue("en-IN")

    fun resolveDetectedLang(text: String, saarasLang: String, fallback: String): String {
        val clean = saarasLang.trim()
        if (clean in DEFAULT_BY_LANG.keys) return clean
        var te = 0; var hi = 0; var ta = 0; var latin = 0
        for (ch in text) {
            when (ch.code) {
                in 0x0C00..0x0C7F -> te++
                in 0x0900..0x097F -> hi++
                in 0x0B80..0x0BFF -> ta++
                in 'a'.code..'z'.code, in 'A'.code..'Z'.code -> latin++
            }
        }
        val maxIndic = maxOf(te, hi, ta)
        return when {
            maxIndic > 0 && te == maxIndic -> "te-IN"
            maxIndic > 0 && hi == maxIndic -> "hi-IN"
            maxIndic > 0 && ta == maxIndic -> "ta-IN"
            latin > 0 -> {
                val low = text.lowercase()
                when {
                    listOf("chey", "avunu", "vaddu", "aapu", "amma", "naaku", "undi", "pettu", "kavali").any { it in low } -> "te-IN"
                    listOf("karo", "bhej", "haan", "nahi", "ruko", "mujhe", "chahiye", "kholo", "mangao").any { it in low } -> "hi-IN"
                    else -> "en-IN"
                }
            }
            else -> fallback
        }
    }
}

class AagnaConfig(context: Context) {
    private val prefs: SharedPreferences = createSecurePrefs(context.applicationContext)

    var sarvamApiKey: String
        get() {
            val saved = prefs.getString(KEY_API_KEY, "") ?: ""
            return saved.ifBlank { BuildConfig.DEFAULT_SARVAM_API_KEY }
        }
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var defaultLang: String
        get() = prefs.getString(KEY_LANG, "en-IN") ?: "en-IN"
        set(value) = prefs.edit().putString(KEY_LANG, value).apply()

    var defaultSpeaker: String
        get() = prefs.getString(KEY_SPEAKER, VerifiedSpeakers.speakerFor(defaultLang))
            ?: VerifiedSpeakers.speakerFor(defaultLang)
        set(value) = prefs.edit().putString(KEY_SPEAKER, value).apply()

    /** v6.0 Sweet Voice Warmth Preset (default: SWEET_WARM). */
    var voiceWarmthPreset: VoiceWarmthPreset
        get() = VoiceWarmthPreset.fromKey(prefs.getString(KEY_VOICE_PRESET, VoiceWarmthPreset.SWEET_WARM.key))
        set(value) = prefs.edit().putString(KEY_VOICE_PRESET, value.key).apply()

    /** Optional NDA-safe custom model ID for Sarvam's latest TTS model (empty on public builds). */
    var customExpressiveTtsModel: String
        get() {
            val saved = prefs.getString(KEY_EXPRESSIVE_MODEL, "") ?: ""
            return saved.ifBlank { BuildConfig.DEFAULT_EXPRESSIVE_MODEL }
        }
        set(value) = prefs.edit().putString(KEY_EXPRESSIVE_MODEL, value.trim()).apply()

    /** Persona mode: COMPANION | CHIEF_OF_STAFF | COACH */
    var personaMode: String
        get() = prefs.getString(KEY_PERSONA, "COMPANION") ?: "COMPANION"
        set(value) = prefs.edit().putString(KEY_PERSONA, value).apply()

    /** Hands-Free Continuous Conversation: auto-reopens mic after conversational replies. */
    var handsFreeContinuous: Boolean
        get() = prefs.getBoolean(KEY_HANDS_FREE, true)
        set(value) = prefs.edit().putBoolean(KEY_HANDS_FREE, value).apply()

    /** v7.0 On-device "Hey Aagna" wake-word listener (auto-pauses in Pocket Mode & calls). */
    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD, true)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_WORD, value).apply()

    /** v7.0 Smart Pocket Mode Guard: blocks wake-word when phone is in pocket or screen off. */
    var pocketModeGuardEnabled: Boolean
        get() = prefs.getBoolean(KEY_POCKET_GUARD, true)
        set(value) = prefs.edit().putBoolean(KEY_POCKET_GUARD, value).apply()

    /** v6.0 Private / Incognito Voice Mode: pauses all memory saving & background ingestion. */
    var incognitoMode: Boolean
        get() = prefs.getBoolean(KEY_INCOGNITO, false)
        set(value) = prefs.edit().putBoolean(KEY_INCOGNITO, value).apply()

    /** v6.0 One-shot "Get to Know Me" onboarding completion flag. */
    var onboardingCompletedV6: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_V6, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_V6, value).apply()

    /** Preferred name so Aagna greets and addresses you warmly. */
    var userDisplayName: String
        get() = prefs.getString(KEY_USER_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_USER_NAME, value.trim()).apply()

    var wakeWindow: String
        get() = prefs.getString(KEY_WAKE_WINDOW, "07:00") ?: "07:00"
        set(value) = prefs.edit().putString(KEY_WAKE_WINDOW, value.trim()).apply()

    var sleepWindow: String
        get() = prefs.getString(KEY_SLEEP_WINDOW, "23:00") ?: "23:00"
        set(value) = prefs.edit().putString(KEY_SLEEP_WINDOW, value.trim()).apply()

    // Official Mobilerun Portal local pairing settings (127.0.0.1 only, zero cloud)
    var portalHttpPort: Int
        get() = prefs.getInt(KEY_PORTAL_HTTP_PORT, 8080)
        set(value) = prefs.edit().putInt(KEY_PORTAL_HTTP_PORT, value).apply()

    var portalWsPort: Int
        get() = prefs.getInt(KEY_PORTAL_WS_PORT, 8081)
        set(value) = prefs.edit().putInt(KEY_PORTAL_WS_PORT, value).apply()

    var portalAuthToken: String
        get() = prefs.getString(KEY_PORTAL_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PORTAL_TOKEN, value.trim()).apply()

    val isPortalConfigured: Boolean
        get() = portalAuthToken.isNotBlank()

    val expressiveTtsEnabled: Boolean
        get() = customExpressiveTtsModel.isNotBlank() && sarvamApiKey.isNotBlank()

    fun resolveSpeaker(langCode: String = defaultLang): String {
        val allowed = VerifiedSpeakers.ALL_BY_LANG[langCode].orEmpty()
        return if (langCode == defaultLang && defaultSpeaker in allowed) {
            defaultSpeaker
        } else {
            VerifiedSpeakers.speakerFor(langCode)
        }
    }

    private fun createSecurePrefs(ctx: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            ctx.getSharedPreferences(PREFS_NAME_FALLBACK, Context.MODE_PRIVATE)
        }
    }

    companion object {
        private const val PREFS_NAME = "aagna_secure_prefs"
        private const val PREFS_NAME_FALLBACK = "aagna_local_prefs"
        private const val KEY_API_KEY = "sarvam_api_key"
        private const val KEY_LANG = "default_lang"
        private const val KEY_SPEAKER = "default_speaker"
        private const val KEY_VOICE_PRESET = "voice_warmth_preset_v6"
        private const val KEY_EXPRESSIVE_MODEL = "custom_expressive_tts_model"
        private const val KEY_PERSONA = "persona_mode_v5"
        private const val KEY_HANDS_FREE = "hands_free_continuous_v5"
        private const val KEY_INCOGNITO = "incognito_mode_v6"
        private const val KEY_WAKE_WORD = "wake_word_enabled_v7"
        private const val KEY_POCKET_GUARD = "pocket_mode_guard_v7"
        private const val KEY_ONBOARDING_V6 = "onboarding_completed_v6"
        private const val KEY_USER_NAME = "user_display_name_v5"
        private const val KEY_WAKE_WINDOW = "wake_window_v6"
        private const val KEY_SLEEP_WINDOW = "sleep_window_v6"
        private const val KEY_PORTAL_HTTP_PORT = "mobilerun_portal_http_port"
        private const val KEY_PORTAL_WS_PORT = "mobilerun_portal_ws_port"
        private const val KEY_PORTAL_TOKEN = "mobilerun_portal_auth_token"
    }
}
