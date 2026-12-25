package com.aagna.os.accessibility

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import androidx.core.util.AtomicFile
import com.aagna.os.config.SarvamEndpoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.concurrent.thread

// ============================================================================
// 1. PERSISTENT RECORDINGS, SUMMARIES & TASK HISTORY STORE (AtomicFile JSON)
// ============================================================================

@Serializable
data class SummaryEntry(
    val id: String = UUID.randomUUID().toString(),
    val kind: String, // "Recording" | "Call" | "Screen" | "Search" | "Task"
    val title: String,
    val body: String,
    val spokenSummary: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    val durationSec: Int = 0
)

class SummaryHistoryStore(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.filesDir, "aagna_summary_history_v1.json"))
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val lock = Any()

    fun list(limit: Int = 40): List<SummaryEntry> = synchronized(lock) {
        try {
            if (!file.baseFile.exists()) return emptyList()
            val raw = file.readFully().toString(Charsets.UTF_8)
            json.decodeFromString<List<SummaryEntry>>(raw).take(limit)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(entry: SummaryEntry) = synchronized(lock) {
        val updated = (listOf(entry) + list(MAX_ENTRIES - 1)).take(MAX_ENTRIES)
        saveAllLocked(updated)
    }

    fun clear() = synchronized(lock) {
        saveAllLocked(emptyList())
    }

    private fun saveAllLocked(entries: List<SummaryEntry>) {
        val stream = file.startWrite()
        try {
            stream.write(json.encodeToString(entries).toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (_: Exception) {
            file.failWrite(stream)
        }
    }

    companion object {
        private const val MAX_ENTRIES = 200
    }
}

// ============================================================================
// 2. 16 kHz PCM WAV RECORDER + CHUNKED SAARAS:V4 STT + SARVAM-105B SUMMARIZER
// ============================================================================

/**
 * Reliable 16 kHz mono 16-bit PCM WAV recorder for voice notes, lectures,
 * meetings, and speakerphone calls (works on every Android 8-15 device without root).
 */
class PcmWavRecorder(private val outputFile: File) {
    @Volatile private var recording = false
    @Volatile var isSilenced = false
        private set
    private var audioRecord: AudioRecord? = null
    private var recordThread: Thread? = null
    private var totalPcmBytes = 0L

    val isRecording: Boolean get() = recording

    @SuppressLint("MissingPermission")
    fun start(
        useVoiceRecognition: Boolean = true,
        onSilenceChanged: (Boolean) -> Unit = {}
    ): Boolean {
        if (recording) return true
        val source = if (useVoiceRecognition) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(BYTES_PER_SEC / 2)

        val ar = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .build()

        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ar.registerAudioRecordingCallback(
                { it.run() },
                object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                        val silenced = configs.firstOrNull()?.isClientSilenced == true
                        if (silenced != isSilenced) {
                            isSilenced = silenced
                            onSilenceChanged(silenced)
                        }
                    }
                }
            )
        }

        audioRecord = ar
        recording = true
        totalPcmBytes = 0L
        ar.startRecording()

        recordThread = thread(name = "AagnaWavRecorder") {
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { fos ->
                fos.write(ByteArray(44))
                val buf = ByteArray(minBuf)
                while (recording) {
                    val read = ar.read(buf, 0, buf.size)
                    if (read > 0) {
                        fos.write(buf, 0, read)
                        totalPcmBytes += read
                    }
                }
            }
            patchWavHeader(outputFile, totalPcmBytes)
        }
        return true
    }

    fun stop(): Int {
        recording = false
        recordThread?.join(2_000L)
        audioRecord?.run {
            try { stop() } catch (_: Exception) {}
            try { release() } catch (_: Exception) {}
        }
        audioRecord = null
        return (totalPcmBytes / BYTES_PER_SEC).toInt()
    }

    private fun patchWavHeader(file: File, pcmBytes: Long) {
        try {
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0)
                raf.write(buildWavHeader(pcmBytes))
            }
        } catch (_: Exception) {}
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val BITS_PER_SAMPLE = 16
        const val BYTES_PER_SEC = SAMPLE_RATE * CHANNELS * (BITS_PER_SAMPLE / 8) // 32,000 B/s

        fun buildWavHeader(pcmBytes: Long): ByteArray =
            ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray())
                putInt((pcmBytes + 36).toInt())
                put("WAVEfmt ".toByteArray())
                putInt(16)
                putShort(1)
                putShort(CHANNELS.toShort())
                putInt(SAMPLE_RATE)
                putInt(BYTES_PER_SEC)
                putShort((CHANNELS * BITS_PER_SAMPLE / 8).toShort())
                putShort(BITS_PER_SAMPLE.toShort())
                put("data".toByteArray())
                putInt(pcmBytes.toInt())
            }.array()

        /** Splits >30s WAV into 25s chunks with 0.5s overlap for sync saaras:v4 REST STT. */
        fun splitWavIntoChunks(wavFile: File, outDir: File, chunkSec: Int = 25): List<File> {
            outDir.mkdirs()
            val pcmLen = (wavFile.length() - 44L).coerceAtLeast(0L)
            if (pcmLen <= 0L) return emptyList()
            val chunkBytes = chunkSec * BYTES_PER_SEC
            val stepBytes = (chunkBytes - (BYTES_PER_SEC / 2)).let { it - (it % 2) }
            val chunks = mutableListOf<File>()

            RandomAccessFile(wavFile, "r").use { raf ->
                var offset = 0L
                var idx = 0
                while (offset < pcmLen) {
                    val readLen = minOf(chunkBytes.toLong(), pcmLen - offset).toInt()
                    val pcm = ByteArray(readLen)
                    raf.seek(44L + offset)
                    raf.readFully(pcm)
                    val out = File(outDir, "chunk_${idx.toString().padStart(3, '0')}.wav")
                    FileOutputStream(out).use { fos ->
                        fos.write(buildWavHeader(readLen.toLong()))
                        fos.write(pcm)
                    }
                    chunks.add(out)
                    if (offset + readLen >= pcmLen) break
                    offset += stepBytes
                    idx++
                }
            }
            return chunks
        }
    }
}

class SarvamRecordingSummarizer(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun transcribeWav(apiKey: String, wavFile: File, cacheDir: File): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || !wavFile.exists()) return@withContext ""
        val chunkDir = File(cacheDir, "wav_chunks_${System.currentTimeMillis()}")
        val chunks = PcmWavRecorder.splitWavIntoChunks(wavFile, chunkDir)
        val parts = mutableListOf<String>()
        try {
            for (chunk in chunks) {
                val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("file", chunk.name, chunk.asRequestBody("audio/wav".toMediaType()))
                    .addFormDataPart("model", "saaras:v4")
                    .addFormDataPart("mode", "codemix")
                    .build()
                val req = Request.Builder()
                    .url("https://api.sarvam.ai/speech-to-text")
                    .header("api-subscription-key", apiKey)
                    .post(form)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val tr = json.parseToJsonElement(body).jsonObject["transcript"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        if (tr.isNotEmpty()) parts.add(tr)
                    }
                }
            }
        } finally {
            chunkDir.deleteRecursively()
        }
        parts.joinToString(" ").trim()
    }

    suspend fun summarizeText(
        apiKey: String,
        content: String,
        userQuestion: String,
        langCode: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || content.isBlank()) {
            return@withContext ("Nothing to summarize." to "Nothing to summarize.")
        }
        val langName = when (langCode) {
            "te-IN" -> "Telugu"
            "hi-IN" -> "Hindi"
            "ta-IN" -> "Tamil"
            else -> "English"
        }
        val sys = """
            You are Aagna, a brilliant personal mobile AI assistant.
            Respond strictly in $langName. Return ONLY valid JSON:
            {"spoken":"2-3 crisp natural spoken sentences for TTS (no markdown)","detailed":"Structured notes with TL;DR, Key Points, Action Items, and exact Dates/Numbers/Prices."}
            Never invent facts missing from the source text.
        """.trimIndent()

        val payload = buildJsonObject {
            put("model", "sarvam-105b")
            put("temperature", 0.3)
            put("max_tokens", 1600)
            put("reasoning_effort", JsonNull)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", sys) })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Request: $userQuestion\n\nContent:\n${content.take(14_000)}")
                })
            })
        }.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Authorization", "Bearer $apiKey")
            .post(payload)
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext ("Summary failed (HTTP ${resp.code})." to raw.take(200))
                val msg = json.parseToJsonElement(raw).jsonObject["choices"]
                    ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                    ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val cleaned = msg.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                return@withContext try {
                    val obj = json.parseToJsonElement(cleaned).jsonObject
                    val spoken = obj["spoken"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { cleaned.take(220) }
                    val detailed = obj["detailed"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { cleaned }
                    spoken to detailed
                } catch (_: Exception) {
                    cleaned.take(240) to cleaned
                }
            }
        } catch (e: Exception) {
            "Summary error: ${e.message}" to "Summary error: ${e.message}"
        }
    }
}

// ============================================================================
// 3. KEYLESS LIVE WEB SEARCH & ARTICLE EXTRACTION (DuckDuckGo HTML + Wikipedia)
// ============================================================================

data class WebSearchResult(val title: String, val url: String, val snippet: String)

class KeylessWebSearchTool(private val httpClient: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }
    private val ua = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    suspend fun search(query: String, maxResults: Int = 5): List<WebSearchResult> = withContext(Dispatchers.IO) {
        val ddg = searchDuckDuckGoHtml(query, maxResults)
        if (ddg.isNotEmpty()) return@withContext ddg
        searchWikipedia(query, maxResults)
    }

    private fun searchDuckDuckGoHtml(query: String, maxResults: Int): List<WebSearchResult> {
        return try {
            val form = FormBody.Builder()
                .add("q", query)
                .add("kl", "in-en")
                .build()
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/")
                .header("User-Agent", ua)
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful || resp.code == 202) return emptyList()
                val html = resp.body?.string().orEmpty()
                val linkRe = Regex("""<a[^>]*class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
                val snipRe = Regex("""<a[^>]*class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
                val links = linkRe.findAll(html).toList()
                val snips = snipRe.findAll(html).toList()
                links.take(maxResults).mapIndexed { idx, m ->
                    val rawUrl = m.groupValues[1]
                    val uddg = Regex("""[?&]uddg=([^&]+)""").find(rawUrl)?.groupValues?.get(1)
                    val cleanUrl = if (uddg != null) runCatching { URLDecoder.decode(uddg, "UTF-8") }.getOrDefault(rawUrl) else rawUrl
                    val title = stripHtml(m.groupValues[2])
                    val snippet = snips.getOrNull(idx)?.let { stripHtml(it.groupValues[1]) }.orEmpty()
                    WebSearchResult(title, cleanUrl, snippet)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun searchWikipedia(query: String, maxResults: Int): List<WebSearchResult> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://en.wikipedia.org/w/api.php?format=json&action=query&generator=search" +
                "&gsrnamespace=0&gsrlimit=$maxResults&gsrsearch=$encoded&prop=extracts&exintro&explaintext&exsentences=3&exlimit=max"
            val req = Request.Builder().url(url).header("User-Agent", ua).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val pages = root["query"]?.jsonObject?.get("pages")?.jsonObject ?: return emptyList()
                pages.values.mapNotNull { el ->
                    val p = el.jsonObject
                    val title = p["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val extract = p["extract"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val pageUrl = "https://en.wikipedia.org/wiki/${URLEncoder.encode(title.replace(' ', '_'), "UTF-8")}"
                    WebSearchResult(title, pageUrl, extract)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun stripHtml(s: String): String =
        s.replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#x27;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
}

// ============================================================================
// 4. UNIVERSAL OS INTENTS (Call/Dial, Email, SMS, Calendar, URLs, Share)
// ============================================================================

object UniversalIntents {

    fun dialOrCall(context: Context, contactOrPhone: String, directCall: Boolean, confirmedByUser: Boolean): Pair<Boolean, String> {
        val raw = contactOrPhone.trim()
        val digits = if (raw.any { it.isLetter() }) {
            SkillIntents.lookupContactPhone(context, raw)?.second ?: return false to "Contact '$raw' not found"
        } else {
            raw.replace(Regex("[^+0-9]"), "")
        }
        if (digits.length < 3) return false to "Invalid phone number: $raw"

        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val useCall = directCall && confirmedByUser && hasCallPerm
        val action = if (useCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:${Uri.encode(digits)}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivity(intent) }.isSuccess
        val label = if (useCall) "Calling $digits" else "Dialer ready for $digits"
        return ok to label
    }

    fun composeEmail(context: Context, to: String, subject: String, body: String): Boolean {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:")
            if (to.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(to.trim()))
            if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun composeSms(context: Context, contactOrPhone: String, body: String): Boolean {
        val raw = contactOrPhone.trim()
        val phone = if (raw.any { it.isLetter() }) {
            SkillIntents.lookupContactPhone(context, raw)?.second ?: raw
        } else raw
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun createCalendarEvent(
        context: Context,
        title: String,
        beginMs: Long,
        endMs: Long = beginMs + 3_600_000L,
        location: String = "",
        description: String = ""
    ): Boolean {
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            if (beginMs > 0L) putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
            if (endMs > beginMs) putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
            if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            if (description.isNotBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun openUrl(context: Context, url: String): Boolean {
        val clean = url.trim()
        // Hard block raw UPI payment deep links from autonomous navigation
        if (clean.startsWith("upi://", ignoreCase = true) ||
            clean.startsWith("phonepe://pay", ignoreCase = true) ||
            clean.startsWith("tez://upi/pay", ignoreCase = true)
        ) return false
        val normalized = if (clean.startsWith("http://") || clean.startsWith("https://") || clean.contains("://")) {
            clean
        } else {
            "https://$clean"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}
