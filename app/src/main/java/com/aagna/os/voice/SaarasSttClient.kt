package com.aagna.os.voice

import android.util.Log
import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.config.VerifiedSpeakers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.net.URLEncoder

/**
 * Direct Kotlin OkHttp Realtime WS client for saaras:v4.
 * Verified live protocol:
 * - Sends RAW BINARY linear16 16 kHz mono PCM frames (100 ms = 3,200 bytes)
 * - Reads `event: "transcript.partial" | "transcript.final"` with `text` and `language`
 */
class SaarasSttClient(
    private val httpClient: OkHttpClient,
    private val wsStagger: WsOpenStagger,
    private val onSpeechStart: () -> Unit,
    private val onTranscript: (text: String, isFinal: Boolean, langCode: String) -> Unit,
    private val onSessionEnd: (audioDurationS: Double, latencyMs: Double) -> Unit = { _, _ -> },
    private val onError: (String) -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var ws: WebSocket? = null
    private var pingJob: Job? = null
    @Volatile private var endSentNs: Long = 0L

    fun buildUrl(keyterms: List<String> = VerifiedSpeakers.DEFAULT_KEYTERMS): String {
        val ktJson = json.encodeToString(keyterms)
        val encodedKt = URLEncoder.encode(ktJson, "UTF-8")
        return "${SarvamEndpoints.STT_WS_URL}?" +
            "model=saaras:v4&language_code=auto&mode=codemix&stream_type=fast" +
            "&endpointing=vad&silence_duration_ms=700&prefix_padding_ms=300" +
            "&min_speech_duration_ms=250&threshold=0.3&encoding=linear16" +
            "&sample_rate=16000&keyterms=$encodedKt"
    }

    suspend fun connect(apiKey: String, scope: CoroutineScope) {
        close()
        wsStagger.acquireSlot()
        val req = Request.Builder()
            .url(buildUrl())
            .header("Api-Subscription-Key", apiKey)
            .build()

        ws = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "saaras:v4 WS connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = json.parseToJsonElement(text).jsonObject
                    val ev = obj["event"]?.jsonPrimitive?.content
                        ?: obj["type"]?.jsonPrimitive?.content
                        ?: ""
                    when (ev) {
                        "vad.speech_start" -> {
                            Log.d(TAG, "vad.speech_start")
                            onSpeechStart()
                        }
                        "transcript.partial", "transcript.final" -> {
                            val transcript = (
                                obj["text"]?.jsonPrimitive?.content
                                    ?: obj["transcript"]?.jsonPrimitive?.content
                                    ?: ""
                                ).trim()
                            val lang = obj["language"]?.jsonPrimitive?.content
                                ?: obj["language_code"]?.jsonPrimitive?.content
                                ?: "auto"
                            val isFinal = ev == "transcript.final"
                            if (transcript.isNotEmpty()) {
                                Log.i(TAG, "$ev [$lang]: $transcript")
                                onTranscript(transcript, isFinal, lang)
                            }
                        }
                        "session.end" -> {
                            val dur = obj["audio_duration_s"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                            val latMs = if (endSentNs > 0L) (System.nanoTime() - endSentNs) / 1_000_000.0 else 0.0
                            Log.i(TAG, "session.end audio=${dur}s")
                            onSessionEnd(dur, latMs)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "saaras parse error: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = "saaras:v4 failed (${response?.code ?: "net"}): ${t.message}"
                Log.e(TAG, msg, t)
                pingJob?.cancel()
                onError(msg)
            }
        })

        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && ws != null) {
                delay(25_000L)
                ws?.send("""{"event":"ping"}""")
            }
        }
    }

    /** Send raw binary linear16 16 kHz mono PCM frame (verified live against saaras:v4). */
    fun sendPcmChunk(pcmBytes: ByteArray) {
        val active = ws ?: return
        if (pcmBytes.isEmpty()) return
        active.send(pcmBytes.toByteString(0, pcmBytes.size))
    }

    fun finishUtterance() {
        endSentNs = System.nanoTime()
        ws?.send("""{"event":"end"}""")
    }

    fun close() {
        pingJob?.cancel()
        pingJob = null
        ws?.close(1000, "done")
        ws = null
    }

    companion object {
        private const val TAG = "SaarasSttClient"
    }
}
