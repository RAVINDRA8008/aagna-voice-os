package com.aagna.os.voice

import android.util.Base64
import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.config.VerifiedSpeakers
import com.aagna.os.config.VoiceWarmthPreset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * v6.0 Sweet Voice Prosody Shaper:
 * - Softens ALL-CAPS shouting, strips markdown/URLs/robotic punctuation,
 * - Limits exclamation marks to at most 1 per turn so Bulbul never sounds aggressive,
 * - Preserves native Indic scripts (Telugu/Hindi/Tamil) and Devanagari danda '।'.
 */
object WarmProsodyShaper {
    private val URL_RE = Regex("https?://\\S+")
    private val ALL_CAPS_WORD_RE = Regex("\\b([A-Z]{4,})\\b")
    private val MULTI_BANG_RE = Regex("!+")
    private val MULTI_SPACE_RE = Regex("\\s+")
    private val HARD_BOUNDARY_RE = Regex("[.?!।\\n]+")

    fun shapeForSweetVoice(raw: String): String {
        var text = DuplexVoiceManager.stripTtsTags(raw, stripBrackets = true)
        if (text.isEmpty()) return ""
        text = URL_RE.replace(text, "")
        text = text.replace("—", ", ").replace("...", ", ").replace(" | ", ", ").replace("/", " ")
        // Calm ALL-CAPS words (except short 2-3 letter acronyms like UPI/OTP/SMS/ATM)
        text = ALL_CAPS_WORD_RE.replace(text) { m ->
            m.value.lowercase().replaceFirstChar { it.uppercaseChar() }
        }
        // Cap exclamation marks to at most 1 gentle exclamation
        text = MULTI_BANG_RE.replace(text, "!")
        var seenBang = false
        text = buildString(text.length) {
            for (ch in text) {
                if (ch == '!') {
                    if (!seenBang) {
                        append('!')
                        seenBang = true
                    } else {
                        append('.')
                    }
                } else {
                    append(ch)
                }
            }
        }
        return MULTI_SPACE_RE.replace(text, " ").trim()
    }

    /** Finds earliest natural clause/sentence boundary for sub-second streaming TTS flush. */
    fun findStreamingFlushIndex(buffer: String, minChars: Int = 30): Int {
        if (buffer.length < minChars) return -1
        HARD_BOUNDARY_RE.find(buffer)?.let { match ->
            if (match.range.last + 1 >= 18) return match.range.last + 1
        }
        if (buffer.length >= 48) {
            val commaIdx = buffer.indexOf(',', startIndex = 24)
            if (commaIdx != -1) return commaIdx + 1
        }
        return -1
    }
}

/**
 * Direct Kotlin OkHttp WS client for bulbul:v4-flash (v6.0 Sweet Voice 24 kHz Wideband):
 * - Uses 24,000 Hz linear16 wideband audio (eliminates 16 kHz telephony harshness).
 * - Applies warm companion tuning: pace=0.92, pitch=0.0, loudness=0.90, temperature=0.45,
 *   enable_preprocessing=true (verified Sarvam bulbul:v4-flash parameters).
 * - Supports both single-utterance synthesis AND streaming sentence-by-sentence sessions
 *   so Aagna starts speaking the FIRST sentence in ~450 ms during LLM SSE streaming.
 * - Enforces 2.5 s TTFA watchdog -> 24 kHz REST fallback and 10 s completion watchdog.
 */
class BulbulTtsClient(
    private val httpClient: OkHttpClient,
    private val wsStagger: WsOpenStagger
) {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var activeWs: WebSocket? = null

    fun buildWsUrl(): String =
        "${SarvamEndpoints.TTS_WS_URL}?model=bulbul:v4-flash&send_completion_event=true"

    fun closeActive() {
        val ws = activeWs
        activeWs = null
        ws?.close(1000, "barge_in")
    }

    suspend fun synthesizeStream(
        apiKey: String,
        text: String,
        langCode: String,
        speaker: String = VerifiedSpeakers.speakerFor(langCode),
        turnId: Long,
        isCurrentTurn: (Long) -> Boolean,
        onAudioChunk: (ByteArray) -> Unit,
        onCaption: (String) -> Unit = {},
        preset: VoiceWarmthPreset = VoiceWarmthPreset.SWEET_WARM,
        paceOverride: Double? = null
    ): Double {
        val clean = WarmProsodyShaper.shapeForSweetVoice(text)
        if (clean.isEmpty()) return 0.0
        onCaption(clean)
        if (apiKey.isBlank()) return 0.0

        val effectivePace = (paceOverride ?: preset.pace).coerceIn(0.75, 1.15)
        val startNs = System.nanoTime()
        var firstAudioNs = 0L
        var strippedFirstChunkHeader = false
        val done = CompletableDeferred<Unit>()
        val firstAudio = CompletableDeferred<Unit>()

        wsStagger.acquireSlot()
        val req = Request.Builder()
            .url(buildWsUrl())
            .header("Api-Subscription-Key", apiKey)
            .build()

        val ws = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val cfg = buildJsonObject {
                    put("type", "config")
                    putJsonObject("data") {
                        put("speaker", speaker)
                        put("language_code", langCode)
                        put("output_audio_codec", "linear16")
                        put("speech_sample_rate", PLAYBACK_SAMPLE_RATE)
                        put("pace", effectivePace)
                        put("pitch", preset.pitch)
                        put("loudness", preset.loudness)
                        put("temperature", preset.temperature)
                        put("enable_preprocessing", true)
                        put("min_buffer_size", 30)
                        put("max_chunk_length", 140)
                    }
                }
                webSocket.send(cfg.toString())
                val txt = buildJsonObject {
                    put("type", "text")
                    putJsonObject("data") { put("text", clean) }
                }
                webSocket.send(txt.toString())
                webSocket.send("""{"type":"flush"}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentTurn(turnId)) {
                    closeActive()
                    done.complete(Unit)
                    return
                }
                try {
                    val obj = json.parseToJsonElement(text).jsonObject
                    val type = obj["type"]?.jsonPrimitive?.content
                    if (type == "audio") {
                        val b64 = obj["data"]?.jsonObject?.get("audio")?.jsonPrimitive?.content
                            ?: obj["audio"]?.jsonPrimitive?.content
                            ?: ""
                        if (b64.isNotEmpty()) {
                            var pcm = Base64.decode(b64, Base64.DEFAULT)
                            if (!strippedFirstChunkHeader) {
                                pcm = stripWavHeaderIfPresent(pcm)
                                strippedFirstChunkHeader = true
                            }
                            if (pcm.isNotEmpty()) {
                                if (firstAudioNs == 0L) {
                                    firstAudioNs = System.nanoTime()
                                    firstAudio.complete(Unit)
                                }
                                onAudioChunk(pcm)
                            }
                        }
                    } else if (type == "event") {
                        val evType = obj["data"]?.jsonObject?.get("event_type")?.jsonPrimitive?.content
                        if (evType == "final") done.complete(Unit)
                    } else if (type == "error") {
                        if (!firstAudio.isCompleted) firstAudio.complete(Unit)
                        done.complete(Unit)
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!firstAudio.isCompleted) firstAudio.complete(Unit)
                done.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!firstAudio.isCompleted) firstAudio.complete(Unit)
                done.complete(Unit)
            }
        })
        activeWs = ws

        val gotFirst = withTimeoutOrNull(2500L) { firstAudio.await() }
        if (gotFirst == null || firstAudioNs == 0L) {
            closeActive()
            return restFallback(
                apiKey, clean, langCode, speaker, turnId, isCurrentTurn, onAudioChunk, preset, effectivePace
            )
        }

        withTimeoutOrNull(10_000L) { done.await() }
        closeActive()
        return (firstAudioNs - startNs) / 1_000_000.0
    }

    private suspend fun restFallback(
        apiKey: String,
        cleanText: String,
        langCode: String,
        speaker: String,
        turnId: Long,
        isCurrentTurn: (Long) -> Boolean,
        onAudioChunk: (ByteArray) -> Unit,
        preset: VoiceWarmthPreset,
        effectivePace: Double
    ): Double = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("model", "bulbul:v4-flash")
            put("text", cleanText)
            put("speaker", speaker)
            put("target_language_code", langCode)
            put("output_audio_codec", "linear16")
            put("speech_sample_rate", PLAYBACK_SAMPLE_RATE)
            put("pace", effectivePace)
            put("pitch", preset.pitch)
            put("loudness", preset.loudness)
            put("temperature", preset.temperature)
            put("enable_preprocessing", true)
        }.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url(SarvamEndpoints.TTS_STREAM_URL)
            .header("Api-Subscription-Key", apiKey)
            .post(body)
            .build()

        val startNs = System.nanoTime()
        var ttfaMs = 0.0
        var strippedHeader = false
        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext 0.0
                val src = resp.body?.byteStream() ?: return@withContext 0.0
                val buf = ByteArray(4096)
                while (isCurrentTurn(turnId)) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    var chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    if (!strippedHeader) {
                        chunk = stripWavHeaderIfPresent(chunk)
                        strippedHeader = true
                    }
                    if (chunk.isNotEmpty()) {
                        if (ttfaMs == 0.0) ttfaMs = (System.nanoTime() - startNs) / 1_000_000.0
                        onAudioChunk(chunk)
                    }
                }
            }
        } catch (_: Exception) {}
        ttfaMs
    }

    companion object {
        const val PLAYBACK_SAMPLE_RATE = 24_000

        /**
         * Strips a standard 44-byte RIFF/WAVE header if the server returns WAV-wrapped linear16,
         * preventing audible pop/click artifacts on raw PCM16 AudioTrack playback.
         */
        fun stripWavHeaderIfPresent(bytes: ByteArray): ByteArray {
            if (bytes.size > 44 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() &&
                bytes[11] == 'E'.code.toByte()
            ) {
                return bytes.copyOfRange(44, bytes.size)
            }
            return bytes
        }
    }
}
