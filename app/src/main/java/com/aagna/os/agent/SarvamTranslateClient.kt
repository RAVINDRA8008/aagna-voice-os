package com.aagna.os.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Real Sarvam Translate (Mayura) client + all-surface same-language system copy. */
class SarvamTranslateClient(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun translate(
        apiKey: String,
        text: String,
        targetLang: String,
        sourceLang: String = "auto"
    ): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || text.isBlank()) return@withContext text
        val body = buildJsonObject {
            put("input", text.take(1000))
            put("source_language_code", sourceLang)
            put("target_language_code", targetLang)
            put("mode", "modern-colloquial")
            put("model", "mayura:v1")
        }.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("https://api.sarvam.ai/translate")
            .header("Api-Subscription-Key", apiKey)
            .post(body)
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext text
                val raw = resp.body?.string().orEmpty()
                json.parseToJsonElement(raw).jsonObject["translated_text"]?.jsonPrimitive?.content ?: text
            }
        } catch (_: Exception) {
            text
        }
    }
}

object LocalizedCopy {
    fun safetyHold(lang: String, target: String): String = when (lang) {
        "te-IN" -> "భద్రతా తనిఖీ. $target చేయమంటారా?"
        "hi-IN" -> "सुरक्षा जांच। क्या मैं $target कर दूँ?"
        "ta-IN" -> "பாதுகாப்பு சோதனை. $target செய்யவா?"
        else -> "Safety hold. Should I execute $target?"
    }

    fun cancelled(lang: String): String = when (lang) {
        "te-IN" -> "రద్దు చేశాను."
        "hi-IN" -> "रद्द कर दिया।"
        "ta-IN" -> "ரத்து செய்துவிட்டேன்."
        else -> "Action cancelled."
    }

    fun handoff(lang: String): String = when (lang) {
        "te-IN" -> "దయచేసి మీ పిన్ లేదా ఓటీపీ మీ ఫోన్‌లో పూర్తి చేయండి."
        "hi-IN" -> "कृपया अपना पिन या ओटीपी अपने फ़ोन पर पूरा करें।"
        "ta-IN" -> "தயவுசெய்து உங்கள் பின் அல்லது ஓடிபியை போனில் முடிக்கவும்."
        else -> "Please complete this sensitive step directly on your phone."
    }

    fun couldNotComplete(lang: String): String = when (lang) {
        "te-IN" -> "క్షమించండి, ఈ స్క్రీన్‌పై అది చేయలేకపోయాను. మళ్ళీ చెప్పండి."
        "hi-IN" -> "माफ़ कीजिए, इस स्क्रीन पर यह नहीं हो पाया। फिर से बोलिए।"
        "ta-IN" -> "மன்னிக்கவும், இந்தத் திரையில் அதைச் செய்ய முடியவில்லை. மீண்டும் சொல்லுங்கள்."
        else -> "I couldn't complete that step on this screen. Try asking once more."
    }

    fun greeting(lang: String): String = when (lang) {
        "te-IN" -> "నమస్కారం! నేను ఆజ్ఞ. మీ ఫోన్‌లో ఏ సహాయం కావాలి?"
        "hi-IN" -> "नमस्ते! मैं आज्ञा हूँ। आज आपके फ़ोन पर क्या करूँ?"
        "ta-IN" -> "வணக்கம்! நான் ஆக்ஞா. உங்கள் போனில் என்ன உதவி வேண்டும்?"
        else -> "Hey! I am Aagna, ready to help on your phone."
    }

    fun done(lang: String): String = when (lang) {
        "te-IN" -> "అయిపోయింది."
        "hi-IN" -> "हो गया।"
        "ta-IN" -> "முடிந்தது."
        else -> "Done."
    }

    fun confirmPrompt(lang: String, target: String): String = safetyHold(lang, target)

    fun langDisplayName(lang: String): String = when (lang) {
        "te-IN" -> "Telugu"
        "hi-IN" -> "Hindi"
        "ta-IN" -> "Tamil"
        else -> "English"
    }
}
