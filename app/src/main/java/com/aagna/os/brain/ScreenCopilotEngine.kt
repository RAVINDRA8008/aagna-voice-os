package com.aagna.os.brain

import com.aagna.os.config.SarvamEndpoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class SmartReplyOption(
    val tone: String, // e.g. "Warm", "Direct", "Short"
    val text: String
)

data class CopilotAdvice(
    val spokenAnswer: String,
    val detailedNotes: String,
    val replies: List<SmartReplyOption> = emptyList()
)

/**
 * v5.0 Ambient Screen Copilot Engine:
 * - Reads the active chat/product/article/email screen and gives instant human-grade advice
 * - Generates 3 contextual 1-tap reply chips matching the user's language & tone
 *   (ready to paste/type into the open chat or send via RemoteInput after Safety Confirmation)
 */
class ScreenCopilotEngine(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun adviseOrDraftReplies(
        apiKey: String,
        screenCorpus: String,
        userQuestion: String,
        langCode: String,
        persona: AssistantPersona,
        personalContext: String
    ): CopilotAdvice = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext CopilotAdvice("Add your Sarvam API key in Aagna first.", "")
        }

        val sysPrompt = """
            ${persona.styleDirective}
            You are acting as an ambient Screen Copilot looking at the text currently on the user's Android screen.
            Return ONLY strict JSON with no markdown fences:
            {
              "spoken": "2-3 crisp spoken sentences answering the user's question in $langCode",
              "notes": "Short structured takeaway or reality check (<= 300 chars)",
              "replies": [
                {"tone": "Warm", "text": "optional natural reply if screen is a chat/email"},
                {"tone": "Direct", "text": "optional direct reply"},
                {"tone": "Short", "text": "optional 3-6 word quick reply"}
              ]
            }
            If the screen is NOT a chat, message, or email, set "replies" to [].
            Match the conversation's language (English / Telugu / Hindi / Tamil / Hinglish / Tenglish) for suggested replies.
        """.trimIndent()

        val userPrompt = buildString {
            append("USER REQUEST: ").append(userQuestion).append('\n')
            if (personalContext.isNotBlank()) append("USER CONTEXT: ").append(personalContext.take(300)).append('\n')
            append("SCREEN CONTENT:\n").append(screenCorpus.take(3200))
        }

        val payload = buildJsonObject {
            put("model", "sarvam-105b")
            put("temperature", 0.35)
            put("max_tokens", 420)
            put("reasoning_effort", JsonNull)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
            })
        }

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext CopilotAdvice("Couldn't analyze the screen right now.", "")
                }
                val raw = resp.body?.string().orEmpty()
                val content = json.parseToJsonElement(raw).jsonObject["choices"]
                    ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                    ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()

                val start = content.indexOf('{')
                val end = content.lastIndexOf('}')
                if (start < 0 || end <= start) {
                    val clean = content.replace(Regex("[*_#`]+"), "").trim().take(240)
                    return@withContext CopilotAdvice(clean.ifBlank { "I read the screen." }, clean)
                }
                val obj = json.parseToJsonElement(content.substring(start, end + 1)).jsonObject
                val spoken = obj["spoken"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Here's what I see on screen." }
                val notes = obj["notes"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { spoken }
                val replies = obj["replies"]?.jsonArray?.mapNotNull { el ->
                    val ro = el.jsonObject
                    val tone = ro["tone"]?.jsonPrimitive?.contentOrNull.orEmpty().take(16)
                    val txt = ro["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().take(160)
                    if (tone.isNotBlank() && txt.isNotBlank()) SmartReplyOption(tone, txt) else null
                }?.take(3).orEmpty()
                CopilotAdvice(spoken, notes, replies)
            }
        } catch (_: Exception) {
            CopilotAdvice("Couldn't analyze this screen right now.", "")
        }
    }
}
