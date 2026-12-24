package com.aagna.os.agent

import com.aagna.os.config.SarvamEndpoints
import com.aagna.os.voice.DuplexVoiceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.atomic.AtomicBoolean

/** Parallel cute companion voice track using sarvam-105b-conversations with 350 ms speak-gate. */
class SarvamBuddyClient(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    private val langRules = mapOf(
        "te-IN" to "Reply in warm natural Telugu (native Telugu script; numbers as spoken words).",
        "hi-IN" to "Reply in warm Hindi/Hinglish (Indic words in Devanagari; numbers as spoken words).",
        "ta-IN" to "Reply in warm natural Tamil (native Tamil script; numbers as spoken words).",
        "en-IN" to "Reply in warm, concise Indian English (numbers as spoken words)."
    )

    suspend fun generateAndMaybeSpeak(
        apiKey: String,
        userGoal: String,
        currentApp: String,
        langCode: String,
        turnId: Long,
        isCurrentTurn: (Long) -> Boolean,
        cancelled: AtomicBoolean,
        onSpeak: suspend (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || cancelled.get()) return@withContext
        val langRule = langRules[langCode] ?: langRules.getValue("en-IN")

        val body = buildJsonObject {
            put("model", "sarvam-105b-conversations")
            put("temperature", 0.6)
            put("max_tokens", 55)
            put("stream", true)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put(
                        "content",
                        "You are Aagna, a cute friendly companion on an Android phone. " +
                            "Speak EXACTLY 1 short sentence (<=14 words) stating only what you are checking now. " +
                            "Zero SSML tags, zero markdown, never claim done. $langRule"
                    )
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "App: ${currentApp.ifEmpty { "Android" }}. Goal: $userGoal")
                })
            })
        }.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Api-Subscription-Key", apiKey)
            .post(body)
            .build()

        val sb = StringBuilder()
        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext
                val reader = resp.body?.charStream()?.buffered() ?: return@withContext
                while (true) {
                    if (cancelled.get() || !isCurrentTurn(turnId)) return@withContext
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val raw = line.substring(5).trim()
                    if (raw == "[DONE]") break
                    try {
                        val delta = json.parseToJsonElement(raw).jsonObject["choices"]
                            ?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("delta")?.jsonObject
                            ?.get("content")?.jsonPrimitive?.content ?: ""
                        if (delta.isNotEmpty()) sb.append(delta)
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            return@withContext
        }

        val line = DuplexVoiceManager.stripTtsTags(sb.toString(), stripBrackets = true)
        if (line.isEmpty()) return@withContext

        // 350 ms speak-gate: cancel silently if Planner completes a safe action first
        delay(350L)
        if (cancelled.get() || !isCurrentTurn(turnId)) return@withContext
        onSpeak(line)
    }
}
