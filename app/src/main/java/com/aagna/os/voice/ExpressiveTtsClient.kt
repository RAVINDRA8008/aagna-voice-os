package com.aagna.os.voice

import com.aagna.os.config.AagnaConfig
import com.aagna.os.config.SarvamEndpoints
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
 * Used strictly for async sign-offs and "Read screen aloud". Falls back to bulbul:v4-flash on error.
 */
class ExpressiveTtsClient(
    private val baseClient: OkHttpClient,
    private val fallbackTts: BulbulTtsClient
) {
    private val streamClient = baseClient.newBuilder()
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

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
        if (!config.expressiveTtsEnabled) {
            val safe = DuplexVoiceManager.stripTtsTags(text, stripBrackets = true)
            fallbackTts.synthesizeStream(
                apiKey = config.sarvamApiKey,
                text = safe,
                langCode = langCode,
                speaker = speaker,
                turnId = turnId,
                isCurrentTurn = isCurrentTurn,
                onAudioChunk = onAudioChunk,
                onCaption = onCaption
            )
            return "bulbul_fallback"
        }

        val ok = withContext(Dispatchers.IO) {
            try {
                onCaption(DuplexVoiceManager.stripTtsTags(text, stripBrackets = true))
                for (chunk in splitChunks(text)) {
                    if (!isCurrentTurn(turnId)) return@withContext true
                    val body = buildJsonObject {
                        put("model", config.customExpressiveTtsModel)
                        put("text", chunk)
                        put("speaker", speaker)
                        put("target_language_code", langCode)
                        put("output_audio_codec", "linear16")
                        put("speech_sample_rate", 16000)
                    }.toString().toRequestBody("application/json".toMediaType())

                    val req = Request.Builder()
                        .url(SarvamEndpoints.TTS_STREAM_URL)
                        .header("Api-Subscription-Key", config.sarvamApiKey)
                        .post(body)
                        .build()

                    streamClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext false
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
            } catch (_: Exception) {
                false
            }
        }

        if (!ok) {
            val safe = DuplexVoiceManager.stripTtsTags(text, stripBrackets = true)
            fallbackTts.synthesizeStream(
                apiKey = config.sarvamApiKey,
                text = safe,
                langCode = langCode,
                speaker = speaker,
                turnId = turnId,
                isCurrentTurn = isCurrentTurn,
                onAudioChunk = onAudioChunk,
                onCaption = onCaption
            )
            return "bulbul_fallback"
        }
        return "expressive"
    }
}
