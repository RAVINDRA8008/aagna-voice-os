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

object VerifiedSpeakers {
    val DEFAULT_BY_LANG: Map<String, String> = mapOf(
        "en-IN" to "aparna_en_companion",
        "hi-IN" to "roopa_hi_companion",
        "te-IN" to "kavitha_te_narration",
        "ta-IN" to "gokul_ta_narration"
    )

    val ALL_BY_LANG: Map<String, List<String>> = mapOf(
        "en-IN" to listOf("aparna_en_companion"),
        "hi-IN" to listOf("roopa_hi_companion", "shubh_enhi_companion"),
        "te-IN" to listOf("kavitha_te_narration", "tarun_te_narration"),
        "ta-IN" to listOf("gokul_ta_narration")
    )

    val EXPRESSIVE_SAFE_BY_LANG: Map<String, String> = mapOf(
        "en-IN" to "aparna_en_companion",
        "hi-IN" to "roopa_hi_companion",
        "te-IN" to "kavitha_te_narration",
        "ta-IN" to "gokul_ta_narration"
    )

    val INDIC_LANGS: Set<String> = setOf("hi-IN", "te-IN", "ta-IN")

    val DEFAULT_KEYTERMS: List<String> = listOf(
        "Swiggy", "Zomato", "Blinkit", "Zepto", "Uber", "Ola",
        "WhatsApp", "PhonePe", "Paytm", "GPay", "UPI", "Aadhaar", "Amma", "Secunderabad"
    )

    fun speakerFor(langCode: String): String =
        DEFAULT_BY_LANG[langCode] ?: DEFAULT_BY_LANG.getValue("en-IN")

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
        get() = prefs.getString(KEY_LANG, "te-IN") ?: "te-IN"
        set(value) = prefs.edit().putString(KEY_LANG, value).apply()

    var defaultSpeaker: String
        get() = prefs.getString(KEY_SPEAKER, VerifiedSpeakers.speakerFor(defaultLang))
            ?: VerifiedSpeakers.speakerFor(defaultLang)
        set(value) = prefs.edit().putString(KEY_SPEAKER, value).apply()

    /** Optional NDA-safe custom model ID for Sarvam's latest TTS model (empty on public builds). */
    var customExpressiveTtsModel: String
        get() {
            val saved = prefs.getString(KEY_EXPRESSIVE_MODEL, "") ?: ""
            return saved.ifBlank { BuildConfig.DEFAULT_EXPRESSIVE_MODEL }
        }
        set(value) = prefs.edit().putString(KEY_EXPRESSIVE_MODEL, value.trim()).apply()

    /** v5.0 Persona mode: COMPANION | CHIEF_OF_STAFF | COACH */
    var personaMode: String
        get() = prefs.getString(KEY_PERSONA, "COMPANION") ?: "COMPANION"
        set(value) = prefs.edit().putString(KEY_PERSONA, value).apply()

    /** v5.0 Hands-Free Continuous Conversation: auto-reopens mic after conversational replies. */
    var handsFreeContinuous: Boolean
        get() = prefs.getBoolean(KEY_HANDS_FREE, true)
        set(value) = prefs.edit().putBoolean(KEY_HANDS_FREE, value).apply()

    /** v5.0 Optional preferred name so Aagna greets and addresses you personally. */
    var userDisplayName: String
        get() = prefs.getString(KEY_USER_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_USER_NAME, value.trim()).apply()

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
        private const val KEY_EXPRESSIVE_MODEL = "custom_expressive_tts_model"
        private const val KEY_PERSONA = "persona_mode_v5"
        private const val KEY_HANDS_FREE = "hands_free_continuous_v5"
        private const val KEY_USER_NAME = "user_display_name_v5"
    }
}
