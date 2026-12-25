package com.aagna.os.voice

import android.util.Base64
import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.config.VerifiedSpeakers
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
 * Direct Kotlin OkHttp WS client for bulbul:v4-flash (<250 ms TTFA).
 * - model and send_completion_event are URL query params to avoid silent fallback to v3.
 * - Raw WebSocket config uses "language_code" (per Sarvam WS schema); REST uses "target_language_code".
 * - Strips 44-byte RIFF/WAV header if present before feeding PCM16 bytes to AudioTrack.
 * - Enforces 2.5 s TTFA watchdog -> REST fallback and 8 s completion watchdog so TTS never hangs.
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
        onCaption: (String) -> Unit = {}
    ): Double {
        val clean = DuplexVoiceManager.stripTtsTags(text, stripBrackets = true)
        if (clean.isEmpty()) return 0.0
        onCaption(clean)
        if (apiKey.isBlank()) return 0.0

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
                        put("speech_sample_rate", 16000)
                        put("pace", 1.02)
                        put("pitch", 0.06)
                        put("min_buffer_size", 30)
                        put("max_chunk_length", 150)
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

        // 2.5 s TTFA watchdog -> REST fallback
        val gotFirst = withTimeoutOrNull(2500L) { firstAudio.await() }
        if (gotFirst == null || firstAudioNs == 0L) {
            closeActive()
            return restFallback(apiKey, clean, langCode, speaker, turnId, isCurrentTurn, onAudioChunk)
        }

        // 8 s final-event watchdog so a dropped completion event never freezes playback state
        withTimeoutOrNull(8_000L) { done.await() }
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
        onAudioChunk: (ByteArray) -> Unit
    ): Double = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("model", "bulbul:v4-flash")
            put("text", cleanText)
            put("speaker", speaker)
            put("target_language_code", langCode)
            put("output_audio_codec", "linear16")
            put("speech_sample_rate", 16000)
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
