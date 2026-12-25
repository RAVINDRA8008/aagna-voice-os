package com.aagna.os.voice

import android.util.Log
import com.aagna.os.config.AagnaConfig
import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.config.VerifiedSpeakers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Optional NDA-safe REST/stream adapter for Sarvam's latest TTS model.
 * Active ONLY when the user configures a custom model ID in Settings.
 * Used strictly for async sign-offs and "Read screen aloud".
 * Sanitizes to only the 12 supported emotion/sound tags and logs `x-tts-warnings`.
 * Auto-falls back to bulbul:v4-flash on any error.
 */
class ExpressiveTtsClient(
    baseClient: OkHttpClient,
    private val fallbackTts: BulbulTtsClient
) {
    private val streamClient = baseClient.newBuilder()
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    fun sanitizeExpressiveTags(text: String): String {
        // Keep only the 12 supported tags; strip all other <...> / [...] / markdown
        val cleaned = RE_ANY_ANGLE.replace(text) { m ->
            if (m.value.lowercase() in ALLOWED_EMOTION_TAGS) m.value.lowercase() else ""
        }
        val cleaned2 = RE_ANY_BRACKET.replace(cleaned) { m ->
            if (m.value.uppercase() in ALLOWED_SOUND_TAGS) m.value.uppercase() else ""
        }
        return RE_MARKDOWN.replace(cleaned2, "").replace(RE_WS, " ").trim()
    }

    fun splitChunks(text: String, maxChars: Int = 500): List<String> {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return emptyList()
        val sentences = cleaned.split(Regex("(?<=[.!?।])\\s+"))
        val out = mutableListOf<String>()
        var current = ""
        for (s in sentences) {
            val trimmed = s.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.length > maxChars) {
                if (current.isNotEmpty()) { out.add(current); current = "" }
                var i = 0
                while (i < trimmed.length) {
                    out.add(trimmed.substring(i, (i + maxChars).coerceAtMost(trimmed.length)))
                    i += maxChars
                }
                continue
            }
            if (current.length + trimmed.length + 1 <= maxChars) {
                current = if (current.isEmpty()) trimmed else "$current $trimmed"
            } else {
                if (current.isNotEmpty()) out.add(current)
                current = trimmed
            }
        }
        if (current.isNotEmpty()) out.add(current)
        return out
    }

    suspend fun synthesizeAsync(
        config: AagnaConfig,
        text: String,
        langCode: String,
        turnId: Long,
        isCurrentTurn: (Long) -> Boolean,
        onAudioChunk: (ByteArray) -> Unit,
        onCaption: (String) -> Unit = {}
    ): String {
        val speaker = config.resolveSpeaker(langCode)
        val preset = config.voiceWarmthPreset
        val captionText = DuplexVoiceManager.stripTtsTags(text, stripBrackets = true)
        if (!config.expressiveTtsEnabled) {
            fallbackTts.synthesizeStream(
                apiKey = config.sarvamApiKey,
                text = captionText,
                langCode = langCode,
                speaker = speaker,
                turnId = turnId,
                isCurrentTurn = isCurrentTurn,
                onAudioChunk = onAudioChunk,
                onCaption = onCaption,
                preset = preset
            )
            return "bulbul_fallback"
        }

        // Strictly strip ALL <...> and [...] tags so zero instructions or tag names are ever spoken aloud
        val cleanText = DuplexVoiceManager.stripTtsTags(text, stripBrackets = true)
        val ok = withContext(Dispatchers.IO) {
            try {
                onCaption(cleanText)
                for (chunk in splitChunks(cleanText, maxChars = 500)) {
                    if (!isCurrentTurn(turnId)) return@withContext true
                    val body = buildJsonObject {
                        put("model", config.customExpressiveTtsModel)
                        put("text", chunk)
                        put("speaker", speaker)
                        put("language_code", langCode)
                        put("pace", preset.pace)
                        put("pitch", preset.pitch)
                        put("loudness", preset.loudness)
                        put("output_audio_codec", "linear16")
                        put("speech_sample_rate", BulbulTtsClient.PLAYBACK_SAMPLE_RATE)
                    }.toString().toRequestBody("application/json".toMediaType())

                    val req = Request.Builder()
                        .url(SarvamEndpoints.TTS_STREAM_URL)
                        .header("Api-Subscription-Key", config.sarvamApiKey)
                        .post(body)
                        .build()

                    streamClient.newCall(req).execute().use { resp ->
                        resp.header("x-tts-warnings")?.let { warnings ->
                            Log.w(TAG, "TTS warnings: $warnings")
                        }
                        if (!resp.isSuccessful) {
                            Log.w(TAG, "Expressive TTS HTTP ${resp.code}, falling back to bulbul:v4-flash")
                            return@withContext false
                        }
                        val stream = resp.body?.byteStream() ?: return@withContext false
                        val buf = ByteArray(4096)
                        while (isCurrentTurn(turnId)) {
                            val n = stream.read(buf)
                            if (n <= 0) break
                            onAudioChunk(if (n == buf.size) buf.copyOf() else buf.copyOf(n))
                        }
                    }
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "Expressive TTS failed: ${e.javaClass.simpleName}, falling back")
                false
            }
        }

        if (!ok) {
            fallbackTts.synthesizeStream(
                apiKey = config.sarvamApiKey,
                text = captionText,
                langCode = langCode,
                speaker = speaker,
                turnId = turnId,
                isCurrentTurn = isCurrentTurn,
                onAudioChunk = onAudioChunk,
                onCaption = onCaption,
                preset = preset
            )
            return "bulbul_fallback"
        }
        return "expressive"
    }

    companion object {
        private const val TAG = "ExpressiveTtsClient"
        private val RE_ANY_ANGLE = Regex("<[^>]+>")
        private val RE_ANY_BRACKET = Regex("\\[[^\\]]+\\]")
        private val RE_MARKDOWN = Regex("[*_`#~]+")
        private val RE_WS = Regex("\\s+")

        private val ALLOWED_EMOTION_TAGS = setOf(
            "<happy>", "</happy>", "<sad>", "</sad>", "<angry>", "</angry>",
            "<fear>", "</fear>", "<confused>", "</confused>", "<lust>", "</lust>",
            "<whisper>", "</whisper>", "<shout>", "</shout>"
        )
        private val ALLOWED_SOUND_TAGS = setOf("[LAUGH]", "[CRY]", "[SIGH]", "[COUGH]")
    }
}
