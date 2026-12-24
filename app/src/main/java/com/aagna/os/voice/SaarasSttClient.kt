package com.aagna.os.voice

import android.util.Base64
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder

/** Direct Kotlin OkHttp Realtime WS client for saaras:v4 (codemix, keyterms, 100 ms linear16). */
class SaarasSttClient(
    private val httpClient: OkHttpClient,
    private val wsStagger: WsOpenStagger,
    private val onSpeechStart: () -> Unit,
    private val onTranscript: (text: String, isFinal: Boolean, langCode: String) -> Unit,
    private val onSessionEnd: (audioDurationS: Double, latencyMs: Double) -> Unit = { _, _ -> }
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
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = json.parseToJsonElement(text).jsonObject
                    val ev = obj["event"]?.jsonPrimitive?.content
                        ?: obj["type"]?.jsonPrimitive?.content
                        ?: ""
                    when (ev) {
                        "vad.speech_start" -> onSpeechStart()
                        "transcript.partial", "transcript.final", "transcript", "data" -> {
                            val data = obj["data"]?.jsonObject ?: obj
                            val transcript = data["transcript"]?.jsonPrimitive?.content?.trim() ?: ""
                            val lang = data["language_code"]?.jsonPrimitive?.content ?: "auto"
                            val isFinal = ev == "transcript.final" ||
                                (data["is_final"]?.jsonPrimitive?.booleanOrNull == true)
                            if (transcript.isNotEmpty()) {
                                onTranscript(transcript, isFinal, lang)
                            }
                        }
                        "session.end" -> {
                            val data = obj["data"]?.jsonObject ?: obj
                            val dur = data["audio_duration_s"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                            val latMs = if (endSentNs > 0L) (System.nanoTime() - endSentNs) / 1_000_000.0 else 0.0
                            onSessionEnd(dur, latMs)
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                pingJob?.cancel()
            }
        })

        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && ws != null) {
                delay(25_000L)
                ws?.send("""{"event":"ping"}""")
            }
        }
    }

    fun sendPcmChunk(pcmBytes: ByteArray) {
        val active = ws ?: return
        val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        active.send("""{"event":"audio","audio":"$b64"}""")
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
}
