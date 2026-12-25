package com.aagna.os.portal

import android.content.Context
import android.content.pm.PackageManager
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

data class PortalApp(
    val packageName: String,
    val label: String
)

data class PortalElement(
    val index: Int,
    val text: String,
    val className: String,
    val resourceId: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean = false,
    val editable: Boolean = false
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    fun toPromptLine(): String {
        val clean = text.replace("\n", " ").trim().take(72)
        val flags = buildString {
            if (clickable) append('C')
            if (editable) append('E')
        }.ifEmpty { "-" }
        val idShort = resourceId.substringAfterLast('/').take(24)
        return "[$index] $flags \"$clean\" #$idShort ($left,$top,$right,$bottom)"
    }
}

data class PortalUiState(
    val packageName: String,
    val activityName: String,
    val isKeyboardVisible: Boolean,
    val elements: List<PortalElement>,
    val stateHash: String,
    val rawError: String? = null
) {
    fun elementByIndex(index: Int): PortalElement? = elements.firstOrNull { it.index == index }
    fun toCompactPrompt(maxElements: Int = 45): String =
        elements.take(maxElements).joinToString("\n") { it.toPromptLine() }
}

/**
 * Official local client for `droidrun/mobilerun-portal` (`com.mobilerun.portal`).
 * Endpoints verified directly against `mobilerun-portal/docs/local-api.md`:
 * - HTTP: `http://127.0.0.1:<httpPort>` (default 8080, `Authorization: Bearer <token>`)
 * - WS:   `ws://127.0.0.1:<wsPort>/?token=<token>` (default 8081, JSON-RPC)
 */
class MobilerunPortalClient(
    private val httpPort: Int = DEFAULT_HTTP_PORT,
    private val wsPort: Int = DEFAULT_WS_PORT,
    private val tokenProvider: () -> String,
    baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()
) {
    private val client = baseClient
    private val json = Json { ignoreUnknownKeys = true }
    private val pendingRpc = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    @Volatile private var ws: WebSocket? = null
    @Volatile var isWsConnected: Boolean = false
        private set

    val httpBaseUrl: String get() = "http://127.0.0.1:$httpPort"
    val wsUrl: String get() = "ws://127.0.0.1:$wsPort/?token=${tokenProvider().trim()}"

    fun buildAuthHeader(): String = "Bearer ${tokenProvider().trim()}"

    private fun authedGet(path: String): Request = Request.Builder()
        .url("$httpBaseUrl$path")
        .header("Authorization", buildAuthHeader())
        .get()
        .build()

    private fun authedPost(path: String, body: JsonObject): Request = Request.Builder()
        .url("$httpBaseUrl$path")
        .header("Authorization", buildAuthHeader())
        .header("Content-Type", "application/json")
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()

    /** Health check: `GET /ping` (no auth required by mobilerun-portal). */
    suspend fun ping(): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("$httpBaseUrl/ping").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Portal HTTP ${resp.code} on /ping")
                }
                val raw = resp.body?.string().orEmpty()
                raw.contains("pong", ignoreCase = true) || raw.contains("success", ignoreCase = true)
            }
        }
    }

    /** Connect local WebSocket with simple exponential backoff. */
    suspend fun connectWebSocket(maxRetries: Int = 3): Boolean {
        val token = tokenProvider().trim()
        if (token.isEmpty()) return false
        var delayMs = 250L
        repeat(maxRetries) {
            val opened = CompletableDeferred<Boolean>()
            val req = Request.Builder()
                .url("ws://127.0.0.1:$wsPort/?token=$token")
                .header("Authorization", "Bearer $token")
                .build()
            ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    isWsConnected = true
                    if (!opened.isCompleted) opened.complete(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching {
                        val obj = json.parseToJsonElement(text).jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return
                        pendingRpc.remove(id)?.complete(obj)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isWsConnected = false
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isWsConnected = false
                    if (!opened.isCompleted) opened.complete(false)
                }
            })
            val ok = withTimeoutOrNull(2500L) { opened.await() } ?: false
            if (ok) return true
            delay(delayMs)
            delayMs = min(2000L, delayMs * 2)
        }
        return false
    }

    fun closeWebSocket() {
        ws?.close(1000, "closed")
        ws = null
        isWsConnected = false
        pendingRpc.values.forEach { it.cancel() }
        pendingRpc.clear()
    }

    private suspend fun callRpc(method: String, params: JsonObject = buildJsonObject {}): JsonObject? {
        val activeWs = ws ?: return null
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JsonObject>()
        pendingRpc[id] = deferred
        val frame = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
        }
        return if (activeWs.send(frame.toString())) {
            val res = withTimeoutOrNull(5000L) { deferred.await() }
            pendingRpc.remove(id)
            res
        } else {
            pendingRpc.remove(id)
            null
        }
    }

    /** Fetch UI state via `GET /state` and parse indexed interactive elements. */
    suspend fun getUiState(): PortalUiState = withContext(Dispatchers.IO) {
        try {
            client.newCall(authedGet("/state")).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext PortalUiState("", "", false, emptyList(), "", "Invalid Portal auth token (HTTP ${resp.code})")
                }
                if (!resp.isSuccessful) {
                    return@withContext PortalUiState("", "", false, emptyList(), "", "Portal /state HTTP ${resp.code}")
                }
                parseUiStateJson(raw)
            }
        } catch (e: Exception) {
            PortalUiState("", "", false, emptyList(), "", "Portal unreachable: ${e.message}")
        }
    }

    fun parseUiStateJson(raw: String): PortalUiState {
        val envelope = json.parseToJsonElement(raw).jsonObject
        val resultEl: JsonElement = envelope["result"] ?: envelope
        val resultObj = when (resultEl) {
            is JsonObject -> resultEl
            else -> runCatching { json.parseToJsonElement(resultEl.jsonPrimitive.content).jsonObject }
                .getOrElse { envelope }
        }

        val phoneState = resultObj["phone_state"]?.jsonObject ?: resultObj["phoneState"]?.jsonObject
        val pkg = phoneState?.get("packageName")?.jsonPrimitive?.contentOrNull
            ?: phoneState?.get("package_name")?.jsonPrimitive?.contentOrNull
            ?: resultObj["packageName"]?.jsonPrimitive?.contentOrNull
            ?: ""
        val act = phoneState?.get("activityName")?.jsonPrimitive?.contentOrNull
            ?: phoneState?.get("activity_name")?.jsonPrimitive?.contentOrNull
            ?: ""
        val kbVisible = phoneState?.get("keyboardVisible")?.jsonPrimitive?.booleanOrNull
            ?: phoneState?.get("isKeyboardVisible")?.jsonPrimitive?.booleanOrNull
            ?: false

        val treeEl = resultObj["a11y_tree"] ?: resultObj["elements"]
        val elements = mutableListOf<PortalElement>()
        parseElementsRecursively(treeEl, elements, maxCount = 60)
        val hash = computeStateHash(pkg, act, elements)
        return PortalUiState(pkg, act, kbVisible, elements, hash)
    }

    private fun parseElementsRecursively(
        el: JsonElement?,
        out: MutableList<PortalElement>,
        maxCount: Int
    ) {
        if (el == null || out.size >= maxCount) return
        when (el) {
            is JsonArray -> el.forEach { parseElementsRecursively(it, out, maxCount) }
            is JsonObject -> {
                val text = (el["text"]?.jsonPrimitive?.contentOrNull
                    ?: el["contentDescription"]?.jsonPrimitive?.contentOrNull
                    ?: el["content_desc"]?.jsonPrimitive?.contentOrNull
                    ?: "").trim()
                val resId = el["resourceId"]?.jsonPrimitive?.contentOrNull
                    ?: el["resource_id"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val cls = el["className"]?.jsonPrimitive?.contentOrNull
                    ?: el["class"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val clickable = el["clickable"]?.jsonPrimitive?.booleanOrNull
                    ?: el["isClickable"]?.jsonPrimitive?.booleanOrNull ?: false
                val editable = el["editable"]?.jsonPrimitive?.booleanOrNull
                    ?: el["isEditable"]?.jsonPrimitive?.booleanOrNull ?: false
                val bounds = el["boundsInScreen"]?.jsonObject ?: el["bounds"]?.jsonObject
                val l = bounds?.get("left")?.jsonPrimitive?.intOrNull ?: el["x1"]?.jsonPrimitive?.intOrNull ?: 0
                val t = bounds?.get("top")?.jsonPrimitive?.intOrNull ?: el["y1"]?.jsonPrimitive?.intOrNull ?: 0
                val r = bounds?.get("right")?.jsonPrimitive?.intOrNull ?: el["x2"]?.jsonPrimitive?.intOrNull ?: 0
                val b = bounds?.get("bottom")?.jsonPrimitive?.intOrNull ?: el["y2"]?.jsonPrimitive?.intOrNull ?: 0

                val isAd = AD_RE.containsMatchIn(text) && !text.contains("skip", ignoreCase = true)
                if (isAd) return

                val validBounds = r > l && b > t
                if (validBounds && (text.isNotEmpty() || clickable || editable)) {
                    val idx = el["index"]?.jsonPrimitive?.intOrNull ?: out.size
                    out.add(PortalElement(idx, text, cls, resId, l, t, r, b, clickable, editable))
                }
                parseElementsRecursively(el["children"], out, maxCount)
            }
            else -> Unit
        }
    }

    suspend fun getInstalledPackages(): List<PortalApp> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(authedGet("/packages")).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val env = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val arrEl = env["result"] ?: return@withContext emptyList()
                val arr = if (arrEl is JsonArray) arrEl
                else json.parseToJsonElement(arrEl.jsonPrimitive.content).jsonArray
                arr.mapNotNull { item ->
                    val o = item as? JsonObject ?: return@mapNotNull null
                    val pkg = o["packageName"]?.jsonPrimitive?.contentOrNull
                        ?: o["package"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val lbl = o["label"]?.jsonPrimitive?.contentOrNull
                        ?: o["appName"]?.jsonPrimitive?.contentOrNull ?: pkg
                    PortalApp(pkg, lbl)
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun tap(x: Int, y: Int): Boolean = postOk("/tap", buildJsonObject {
        put("x", x); put("y", y)
    })

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 320): Boolean =
        postOk("/swipe", buildJsonObject {
            put("startX", x1); put("startY", y1)
            put("endX", x2); put("endY", y2)
            put("duration", durationMs)
        })

    suspend fun launchApp(packageName: String, stopBeforeLaunch: Boolean = false): Boolean =
        postOk("/app", buildJsonObject {
            put("package", packageName)
            put("stopBeforeLaunch", stopBeforeLaunch)
        })

    suspend fun typeText(text: String, clearFirst: Boolean = true, pressEnter: Boolean = false): Boolean {
        val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val typed = postOk("/keyboard/input", buildJsonObject {
            put("base64_text", b64)
            put("clear", clearFirst)
        })
        if (typed && pressEnter) {
            return pressKey(KEY_ENTER)
        }
        return typed
    }

    suspend fun clearText(): Boolean = postOk("/keyboard/clear", buildJsonObject {})

    suspend fun pressKey(keyCode: Int): Boolean = postOk("/keyboard/key", buildJsonObject {
        put("key_code", keyCode)
    })

    suspend fun globalAction(action: Int): Boolean = postOk("/global", buildJsonObject {
        put("action", action)
    })

    suspend fun openDeepLink(uri: String, pkg: String? = null): Boolean =
        postOk("/app/deep-link", buildJsonObject {
            put("deepLink", uri)
            put("displayId", 0)
            if (!pkg.isNullOrBlank()) put("package", pkg)
        })

    suspend fun takeScreenshot(hideOverlay: Boolean = true): String? = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(authedGet("/screenshot?hideOverlay=$hideOverlay")).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val env = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                if (env["status"]?.jsonPrimitive?.contentOrNull == "success") {
                    env["result"]?.jsonPrimitive?.contentOrNull
                } else null
            }
        }.getOrNull()
    }

    private suspend fun postOk(path: String, body: JsonObject): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(authedPost(path, body)).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                val raw = resp.body?.string().orEmpty()
                !raw.contains("\"status\":\"error\"", ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    companion object {
        const val PORTAL_PACKAGE = "com.mobilerun.portal"
        const val PORTAL_RELEASES_URL = "https://github.com/droidrun/mobilerun-portal/releases/latest"
        const val DEFAULT_HTTP_PORT = 8080
        const val DEFAULT_WS_PORT = 8081
        const val KEY_HOME = 3
        const val KEY_BACK = 4
        const val KEY_ENTER = 66
        const val GLOBAL_BACK = 1
        const val GLOBAL_HOME = 2

        private val AD_RE = Regex(
            "(?i)(?:\\bsponsored\\b|\\bpromoted\\b|\\bvisit advertiser\\b|\\bvisit site\\b|\\badvertisement\\b|\\bad\\s*[·•])"
        )

        fun isPortalInstalled(context: Context): Boolean = try {
            context.packageManager.getPackageInfo(PORTAL_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

        fun computeStateHash(pkg: String, act: String, elements: List<PortalElement>): String {
            val parts = elements
                .filter { it.top > 80 }
                .map { "${it.text.take(20)}:${it.left / 16},${it.top / 16}" }
                .sorted()
            val payload = "$pkg|$act|" + parts.joinToString(";")
            return MessageDigest.getInstance("SHA-256")
                .digest(payload.toByteArray(Charsets.UTF_8))
                .take(4)
                .joinToString("") { "%02x".format(it) }
        }
    }
}
