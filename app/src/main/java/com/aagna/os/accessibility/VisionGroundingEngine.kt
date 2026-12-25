package com.aagna.os.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.util.Base64
import android.view.Display
import androidx.annotation.RequiresApi
import com.aagna.os.config.SarvamEndpoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

data class CapturedFrame(
    val jpegBase64: String,
    val rawWidth: Int,
    val rawHeight: Int,
    val dHash: Long,
    val isSecureOrBlack: Boolean = false
)

data class VisionTapTarget(
    val xNorm: Int,   // 0..1000
    val yNorm: Int,   // 0..1000
    val label: String,
    val modelUsed: String,
    val latencyMs: Double
)

/**
 * Pillar 1 (Aagna v4.0 Beast Mode) — On-Demand Vision Fallback & Visual Grounding:
 * - Captures current screen via API 30+ AccessibilityService.takeScreenshot()
 * - Enforces AOSP 333ms rate limit (360ms cooldown mutex + 1 retry on ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
 * - Safely copies HardwareBuffer -> ARGB_8888, closes HardwareBuffer + recycles bitmaps in finally
 * - Detects FLAG_SECURE / masked black frames (>98% near-black sampled pixels)
 * - Computes 64-bit dHash for post-tap visual change verification (hammingDistance > 4)
 * - Grounds custom WebViews, Flutter, Canvas, and unlabelled buttons via Sarvam Vision
 *   (primary: deepseekv4.1-flash-1214 with reasoning_effort="none"; escalation: glm5.3-flash)
 */
class VisionGroundingEngine(private val httpClient: OkHttpClient) {

    private val json = Json { ignoreUnknownKeys = true }
    private val captureMutex = Mutex()
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var lastCaptureMs = 0L

    suspend fun captureScreen(service: AccessibilityService): CapturedFrame? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return captureMutex.withLock {
            val wait = MIN_INTERVAL_MS - (System.currentTimeMillis() - lastCaptureMs)
            if (wait > 0L) delay(wait)

            val first = captureOnceApi30(service)
            lastCaptureMs = System.currentTimeMillis()
            if (first.second == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                delay(MIN_INTERVAL_MS)
                val retry = captureOnceApi30(service)
                lastCaptureMs = System.currentTimeMillis()
                return@withLock retry.first
            }
            first.first
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureOnceApi30(
        service: AccessibilityService
    ): Pair<CapturedFrame?, Int> = suspendCancellableCoroutine { cont ->
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        var hwBitmap: Bitmap? = null
                        var swBitmap: Bitmap? = null
                        var scaled: Bitmap? = null
                        try {
                            hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hwBitmap == null) {
                                if (cont.isActive) cont.resume(null to -1)
                                return
                            }
                            swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            val rawW = swBitmap.width
                            val rawH = swBitmap.height
                            val isBlack = isMostlyBlackFrame(swBitmap)
                            val dHash = computeDHash(swBitmap)

                            val targetW = TARGET_WIDTH_PX.coerceAtMost(rawW)
                            val targetH = ((rawH.toFloat() / rawW.toFloat()) * targetW).toInt().coerceAtLeast(1)
                            scaled = Bitmap.createScaledBitmap(swBitmap, targetW, targetH, true)

                            val baos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

                            val frame = CapturedFrame(
                                jpegBase64 = b64,
                                rawWidth = rawW,
                                rawHeight = rawH,
                                dHash = dHash,
                                isSecureOrBlack = isBlack
                            )
                            if (cont.isActive) cont.resume(frame to 0)
                        } catch (_: Exception) {
                            if (cont.isActive) cont.resume(null to -1)
                        } finally {
                            try { buffer.close() } catch (_: Exception) {}
                            try { hwBitmap?.recycle() } catch (_: Exception) {}
                            try { swBitmap?.recycle() } catch (_: Exception) {}
                            try { scaled?.recycle() } catch (_: Exception) {}
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null to errorCode)
                    }
                }
            )
        } catch (_: Exception) {
            if (cont.isActive) cont.resume(null to -1)
        }
    }

    /**
     * Asks Sarvam Vision to locate the exact UI element for the user's goal in normalized 0..1000
     * coordinates. Uses `deepseekv4.1-flash-1214` (reasoning_effort="none") first, and escalates
     * to `glm5.3-flash` if the first call cannot ground a valid coordinate.
     */
    suspend fun locateTarget(
        apiKey: String,
        frame: CapturedFrame,
        userGoal: String,
        recentSteps: List<String>
    ): VisionTapTarget? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || frame.isSecureOrBlack) return@withContext null

        val primary = queryVisionModel(
            apiKey = apiKey,
            model = PRIMARY_VISION_MODEL,
            reasoningEffort = "none",
            frame = frame,
            userGoal = userGoal,
            recentSteps = recentSteps
        )
        if (primary != null) return@withContext primary

        queryVisionModel(
            apiKey = apiKey,
            model = ESCALATION_VISION_MODEL,
            reasoningEffort = "low",
            frame = frame,
            userGoal = userGoal,
            recentSteps = recentSteps
        )
    }

    private fun queryVisionModel(
        apiKey: String,
        model: String,
        reasoningEffort: String,
        frame: CapturedFrame,
        userGoal: String,
        recentSteps: List<String>
    ): VisionTapTarget? {
        val sysPrompt = """
            You are a precise Android mobile visual grounder.
            Look at the screenshot and identify the single best UI element to tap next to advance the user's goal.
            Return ONLY strict JSON with no markdown fences:
            {"x": 0..1000, "y": 0..1000, "label": "short button/item name"}
            Where (0,0) is top-left and (1000,1000) is bottom-right of the screen.
            If no safe actionable target exists, return {"x": -1, "y": -1, "label": "none"}.
        """.trimIndent()

        val promptText = "GOAL: $userGoal\nRECENT STEPS: ${recentSteps.takeLast(4).joinToString(" -> ").ifEmpty { "none" }}"
        val dataUrl = "data:image/jpeg;base64,${frame.jpegBase64}"

        val payload = buildJsonObject {
            put("model", model)
            put("temperature", 0.1)
            put("max_tokens", 160)
            put("reasoning_effort", reasoningEffort)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "text"); put("text", promptText) })
                        add(buildJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") { put("url", dataUrl) }
                        })
                    })
                })
            })
        }

        val req = Request.Builder()
            .url(SarvamEndpoints.CHAT_URL)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val t0 = System.nanoTime()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                val latMs = (System.nanoTime() - t0) / 1_000_000.0
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string().orEmpty()
                val content = json.parseToJsonElement(raw).jsonObject["choices"]
                    ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                    ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()

                val jsonStart = content.indexOf('{')
                val jsonEnd = content.lastIndexOf('}')
                if (jsonStart < 0 || jsonEnd <= jsonStart) return null
                val obj = json.parseToJsonElement(content.substring(jsonStart, jsonEnd + 1)).jsonObject
                val x = obj["x"]?.jsonPrimitive?.intOrNull ?: -1
                val y = obj["y"]?.jsonPrimitive?.intOrNull ?: -1
                val label = obj["label"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "visual element" }
                if (x in 1..999 && y in 1..999) {
                    VisionTapTarget(x, y, label.take(40), model, latMs)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Executes a normalized 0..1000 visual tap and verifies via 64-bit dHash whether the screen
     * visually changed (hammingDistance > 4).
     */
    suspend fun tapXyNormWithVerification(
        service: AagnaAccessibilityService,
        beforeFrame: CapturedFrame,
        target: VisionTapTarget
    ): Pair<Boolean, Boolean> {
        val px = ((target.xNorm / 1000f) * beforeFrame.rawWidth).toInt().coerceIn(8, beforeFrame.rawWidth - 8)
        val py = ((target.yNorm / 1000f) * beforeFrame.rawHeight).toInt().coerceIn(8, beforeFrame.rawHeight - 8)
        val tapped = service.tapXy(px, py)
        if (!tapped) return false to false
        delay(550L)
        val after = captureScreen(service) ?: return true to true
        val changed = hammingDistance(beforeFrame.dHash, after.dHash) > DHASH_CHANGE_THRESHOLD
        return true to changed
    }

    companion object {
        const val PRIMARY_VISION_MODEL = "deepseekv4.1-flash-1214"
        const val ESCALATION_VISION_MODEL = "glm5.3-flash"
        private const val MIN_INTERVAL_MS = 360L
        private const val TARGET_WIDTH_PX = 720
        private const val JPEG_QUALITY = 75
        private const val DHASH_CHANGE_THRESHOLD = 4

        fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

        /** 64-bit difference hash (9x8 grayscale grid) for fast visual diffing. */
        fun computeDHash(bitmap: Bitmap): Long {
            val small = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
            return try {
                var hash = 0L
                var bit = 0
                for (y in 0 until 8) {
                    for (x in 0 until 8) {
                        val left = luma(small.getPixel(x, y))
                        val right = luma(small.getPixel(x + 1, y))
                        if (left > right) hash = hash or (1L shl bit)
                        bit++
                    }
                }
                hash
            } finally {
                small.recycle()
            }
        }

        private fun luma(pixel: Int): Int {
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            return (r * 299 + g * 587 + b * 114) / 1000
        }

        /** Catches Android FLAG_SECURE screenshots masked to solid black. */
        private fun isMostlyBlackFrame(bitmap: Bitmap): Boolean {
            val stepX = (bitmap.width / 16).coerceAtLeast(1)
            val stepY = (bitmap.height / 16).coerceAtLeast(1)
            var total = 0
            var nearBlack = 0
            var y = stepY / 2
            while (y < bitmap.height) {
                var x = stepX / 2
                while (x < bitmap.width) {
                    total++
                    if (luma(bitmap.getPixel(x, y)) < 8) nearBlack++
                    x += stepX
                }
                y += stepY
            }
            return total > 0 && (nearBlack.toFloat() / total.toFloat()) > 0.98f
        }
    }
}
