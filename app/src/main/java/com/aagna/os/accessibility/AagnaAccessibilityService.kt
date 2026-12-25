package com.aagna.os.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * In-process Android AccessibilityService for Aagna Voice OS v3.0:
 * - Filters out Aagna's own overlay & SystemUI via findTargetAppWindowRoot()
 * - Maintains an Indexed Set-of-Mark (SoM) node table for stable tap_node / long_press_node /
 *   type_into_node / scroll_node execution across ANY installed Android app
 * - Supports normalized swipe gestures & multi-screen auto-scroll corpus capture for summarization
 * - Preserves deterministic YouTube organic video tap & ClipboardManager + ACTION_PASTE fallback
 */
class AagnaAccessibilityService : AccessibilityService() {

    private val somNodes = ConcurrentHashMap<Int, PrunedNode>()
    @Volatile private var lastPkg: String = ""
    @Volatile private var paymentShieldActive: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == com.aagna.os.security.PaymentAppShield.ACTION_PAUSE_FOR_PAYMENT) {
            paymentShieldActive = true
            com.aagna.os.security.PaymentAppShield.showPausedForPaymentNotification(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                disableSelf()
            }
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString().orEmpty()
        val cls = event?.className?.toString().orEmpty()
        if (com.aagna.os.security.PaymentAppShield.isProtectedApp(pkg, cls)) {
            if (!paymentShieldActive || lastPkg != pkg) {
                paymentShieldActive = true
                lastPkg = pkg
                val pauseIntent = Intent(this, AagnaAccessibilityService::class.java).apply {
                    action = com.aagna.os.security.PaymentAppShield.ACTION_PAUSE_FOR_PAYMENT
                }
                com.aagna.os.security.PaymentAppShield.showShieldActiveNotification(this, pkg, pauseIntent)
            }
        } else if (paymentShieldActive && pkg.isNotEmpty() && pkg != packageName && pkg != "com.android.systemui") {
            paymentShieldActive = false
            lastPkg = pkg
            com.aagna.os.security.PaymentAppShield.clearActiveNotification(this)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    /**
     * Resolves the real foreground application window, explicitly skipping Aagna's own
     * floating overlay (`com.aagna.os`) and SystemUI windows.
     */
    fun findTargetAppWindowRoot(): AccessibilityNodeInfo? {
        try {
            val allWindows = windows
            if (!allWindows.isNullOrEmpty()) {
                val appWin = allWindows
                    .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                    .sortedByDescending { it.layer }
                    .firstOrNull { win ->
                        val pkg = win.root?.packageName?.toString().orEmpty()
                        pkg.isNotEmpty() && pkg != packageName && pkg != "com.android.systemui" &&
                            !com.aagna.os.security.PaymentAppShield.isProtectedApp(pkg)
                    }
                if (appWin?.root != null) return appWin.root
            }
        } catch (_: Exception) {}

        val active = rootInActiveWindow ?: return null
        val pkg = active.packageName?.toString().orEmpty()
        if (com.aagna.os.security.PaymentAppShield.isProtectedApp(pkg)) return null
        return if (pkg == packageName) null else active
    }

    /** Polls until target package renders non-empty UI tree (handles 1.5-3.5s cold starts). */
    suspend fun waitForPackageReady(
        expectedPackage: String,
        timeoutMs: Long = 4500L,
        minNodes: Int = 3
    ): PrunedScreen {
        val deadline = System.currentTimeMillis() + timeoutMs
        var latest = readPrunedScreen()
        while (System.currentTimeMillis() < deadline) {
            if (latest.packageName.equals(expectedPackage, ignoreCase = true) && latest.nodes.size >= minNodes) {
                return latest
            }
            delay(280L)
            latest = readPrunedScreen()
        }
        return latest
    }

    fun readPrunedScreen(): PrunedScreen {
        val root = findTargetAppWindowRoot()
        val pkg = root?.packageName?.toString().orEmpty()
        lastPkg = pkg
        val imeOpen = isImeVisible()
        val raw = root?.let { toRawNode(it, 0) }
        val pruned = UiTreePruner.prune(root = raw, packageName = pkg, activityName = "", imeOpen = imeOpen)
        somNodes.clear()
        pruned.nodes.forEach { somNodes[it.idx] = it }
        return pruned
    }

    fun getIndexedNode(nodeId: Int): PrunedNode? = somNodes[nodeId]

    private fun isImeVisible(): Boolean {
        return try {
            windows?.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun toRawNode(node: AccessibilityNodeInfo, depth: Int): RawUiNode {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val children = if (depth < 24) {
            (0 until node.childCount).mapNotNull { i ->
                node.getChild(i)?.let { toRawNode(it, depth + 1) }
            }
        } else {
            emptyList()
        }
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString().orEmpty()
        } else ""
        return RawUiNode(
            className = node.className?.toString().orEmpty(),
            resourceId = node.viewIdResourceName.orEmpty(),
            text = node.text?.toString().orEmpty(),
            contentDescription = node.contentDescription?.toString().orEmpty(),
            hint = hint,
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            clickable = node.isClickable,
            editable = node.isEditable,
            scrollable = node.isScrollable,
            isPassword = node.isPassword,
            visible = node.isVisibleToUser,
            children = children
        )
    }

    // =========================================================================
    // UNIVERSAL INDEXED SET-OF-MARK (SoM) UI PRIMITIVES
    // =========================================================================

    private fun findLiveNodeForPruned(target: PrunedNode): AccessibilityNodeInfo? {
        val root = findTargetAppWindowRoot() ?: return null
        val targetRect = Rect(target.left, target.top, target.right, target.bottom)
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1

        fun dfs(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 28) return
            val r = Rect()
            n.getBoundsInScreen(r)
            if (r == targetRect) {
                var score = 100
                val t = n.text?.toString().orEmpty()
                val d = n.contentDescription?.toString().orEmpty()
                if (target.text.isNotEmpty() && (t.contains(target.text, true) || d.contains(target.text, true))) {
                    score += 50
                }
                if (n.isClickable || n.isEditable || n.isScrollable) score += 20
                if (score > bestScore) {
                    bestScore = score
                    best = n
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { dfs(it, depth + 1) }
            }
        }
        dfs(root, 0)
        return best
    }

    suspend fun tapNodeById(nodeId: Int): Pair<Boolean, String> {
        val target = somNodes[nodeId] ?: return false to "Node #$nodeId not found on screen"
        val live = findLiveNodeForPruned(target)
        if (live != null) {
            var cur: AccessibilityNodeInfo? = live
            repeat(3) {
                if (cur?.isClickable == true) {
                    if (cur!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true to "Tapped #${target.idx} ${target.text.take(28)}"
                    }
                }
                cur = cur?.parent
            }
        }
        val ok = tapXy(target.centerX, target.centerY)
        return ok to "Tapped #${target.idx} (${target.centerX},${target.centerY})"
    }

    suspend fun longPressNodeById(nodeId: Int, durationMs: Long = 650L): Pair<Boolean, String> {
        val target = somNodes[nodeId] ?: return false to "Node #$nodeId not found on screen"
        val live = findLiveNodeForPruned(target)
        if (live != null && live.isLongClickable) {
            if (live.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                return true to "Long-pressed #${target.idx} ${target.text.take(24)}"
            }
        }
        val ok = tapXy(target.centerX, target.centerY, durationMs = durationMs)
        return ok to "Long-pressed #${target.idx}"
    }

    suspend fun typeIntoNodeById(nodeId: Int, text: String, submit: Boolean = false): Pair<Boolean, String> {
        val target = somNodes[nodeId]
        val live = target?.let { findLiveNodeForPruned(it) } ?: findEditableNode(findTargetAppWindowRoot())
        if (target != null && live == null) {
            tapXy(target.centerX, target.centerY)
            delay(200L)
        }
        val inputNode = live ?: findEditableNode(findTargetAppWindowRoot())
            ?: return false to "No editable field found for #$nodeId"

        inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        // 1. Prefer Aagna's built-in InputMethodService when active (100% reliable on YouTube/WebViews/Flutter)
        if (com.aagna.os.ime.AagnaKeyboardIME.isActive) {
            delay(80L)
            if (com.aagna.os.ime.AagnaKeyboardIME.commitText(text, clearFirst = false, submit = submit)) {
                return true to "Typed '${text.take(24)}' via Aagna Keyboard into #${target?.idx ?: -1}"
            }
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        if (!ok) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("aagna_input", text))
                ok = inputNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {}
        }

        if (ok && submit) {
            delay(120L)
            if (com.aagna.os.ime.AagnaKeyboardIME.isActive) {
                com.aagna.os.ime.AagnaKeyboardIME.pressEnter()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                inputNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
        }
        return ok to "Typed '${text.take(24)}' into #${target?.idx ?: -1}"
    }

    suspend fun scrollNodeById(nodeId: Int?, direction: String): Boolean {
        if (nodeId != null) {
            val target = somNodes[nodeId]
            val live = target?.let { findLiveNodeForPruned(it) }
            if (live != null && live.isScrollable) {
                val action = when (direction.lowercase()) {
                    "down", "forward", "right" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (live.performAction(action)) return true
            }
        }
        return scroll(direction)
    }

    suspend fun swipeNormalized(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 320L
    ): Boolean {
        val dm = resources.displayMetrics
        val x1 = (startX.coerceIn(0.02f, 0.98f) * dm.widthPixels)
        val y1 = (startY.coerceIn(0.02f, 0.98f) * dm.heightPixels)
        val x2 = (endX.coerceIn(0.02f, 0.98f) * dm.widthPixels)
        val y2 = (endY.coerceIn(0.02f, 0.98f) * dm.heightPixels)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 1200L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    // =========================================================================
    // UNIVERSAL MULTI-SCREEN CORPUS CAPTURE (Auto-Scroll + Overlap Dedup)
    // =========================================================================

    /**
     * Auto-scrolls up to `maxScreens` screens, deduplicating overlapping lines, to capture
     * long articles, WhatsApp chats, emails, PDFs, or product reviews for Sarvam summarization.
     */
    suspend fun captureMultiScreenCorpus(maxScreens: Int = 5, direction: String = "down"): String {
        val clamped = maxScreens.coerceIn(1, 10)
        val accumulated = mutableListOf<String>()
        val seen = HashSet<String>()

        fun extractLines(root: AccessibilityNodeInfo?): List<String> {
            if (root == null) return emptyList()
            val out = mutableListOf<String>()
            fun dfs(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || depth > 28 || !n.isVisibleToUser || n.isPassword) return
                val pkg = n.packageName?.toString().orEmpty()
                if (pkg == packageName || pkg == "com.android.systemui") return
                val t = n.text?.toString()?.trim()
                if (!t.isNullOrEmpty() && t.length > 1) {
                    t.lines().map { it.trim() }.filter { it.length > 1 }.forEach(out::add)
                } else if (n.childCount == 0) {
                    val d = n.contentDescription?.toString()?.trim()
                    if (!d.isNullOrEmpty() && d.length > 3) out.add(d)
                }
                for (i in 0 until n.childCount) dfs(n.getChild(i), depth + 1)
            }
            dfs(root, 0)
            return out
        }

        val norm = { s: String -> s.lowercase().replace(Regex("\\s+"), " ").trim() }

        for (page in 0 until clamped) {
            val lines = extractLines(findTargetAppWindowRoot())
            var added = 0
            for (line in lines) {
                val key = norm(line)
                if (key.length > 2 && seen.add(key)) {
                    accumulated.add(line)
                    added++
                }
            }
            if (page > 0 && added == 0) break // reached end of scrollable content
            if (page < clamped - 1) {
                scroll(direction)
                delay(700L)
            }
        }
        return accumulated.joinToString("\n")
    }

    // =========================================================================
    // LEGACY & DETERMINISTIC HELPERS (Preserved from v2.0)
    // =========================================================================

    fun launchApp(packageOrName: String): Boolean {
        val registry = AppRegistry(this)
        val (ok, _) = registry.launch(packageOrName)
        if (ok) return true
        val pkg = AppResolver.resolvePackage(packageOrName, this) ?: return false
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true
    }

    suspend fun tapText(query: String): Boolean {
        val root = findTargetAppWindowRoot() ?: return false
        val needle = query.trim()
        if (needle.isEmpty()) return false

        val matches = root.findAccessibilityNodeInfosByText(needle).orEmpty()
        for (node in matches) {
            if (!node.isVisibleToUser) continue
            var cur: AccessibilityNodeInfo? = node
            repeat(4) {
                if (cur?.isClickable == true) {
                    if (cur!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
                cur = cur?.parent
            }
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                return tapXy(r.centerX(), r.centerY())
            }
        }

        val descNode = findNodeByContentDesc(root, needle, 0)
        if (descNode != null) {
            var cur: AccessibilityNodeInfo? = descNode
            repeat(4) {
                if (cur?.isClickable == true && cur!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                cur = cur?.parent
            }
            val r = Rect()
            descNode.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) return tapXy(r.centerX(), r.centerY())
        }
        return false
    }

    private fun findNodeByContentDesc(node: AccessibilityNodeInfo, needle: String, depth: Int): AccessibilityNodeInfo? {
        if (depth > 22 || !node.isVisibleToUser) return null
        val desc = node.contentDescription?.toString().orEmpty()
        if (desc.contains(needle, ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findNodeByContentDesc(child, needle, depth + 1)?.let { return it }
        }
        return null
    }

    suspend fun tapFirstOrganicYouTubeVideo(queryHint: String): Pair<Boolean, String> {
        val dm = resources.displayMetrics
        val minY = (dm.heightPixels * 0.16f).toInt()
        val maxY = (dm.heightPixels * 0.85f).toInt()
        val keywords = queryHint.lowercase().split(Regex("\\s+")).filter { it.length >= 2 }

        val screen = readPrunedScreen()
        val candidates = screen.nodes.filter { n ->
            val blob = "${n.text} ${n.resIdShort}".lowercase()
            val height = n.bottom - n.top
            val width = n.right - n.left
            n.top >= minY && n.bottom <= maxY &&
                width >= dm.widthPixels * 0.35 && height >= 40 &&
                !blob.contains("sponsored") && !blob.contains("ad ·") &&
                !blob.contains("shorts") && !blob.contains("subscribe") &&
                !blob.contains("search youtube") && !blob.contains("filter") &&
                (n.clickable || n.text.length >= 8)
        }

        val best = candidates.maxByOrNull { n ->
            val low = n.text.lowercase()
            val kwHits = keywords.count { low.contains(it) } * 10
            val lengthBonus = if (n.text.length in 10..140) 5 else 0
            val topBonus = ((maxY - n.top) / 100)
            kwHits + lengthBonus + topBonus
        }

        if (best != null) {
            val ok = tapXy(best.centerX, best.centerY)
            return ok to best.text.take(40).ifBlank { "first search result" }
        }
        val ok = tapXy(dm.widthPixels / 2, (dm.heightPixels * 0.36f).toInt())
        return ok to "first search result"
    }

    suspend fun tapXy(x: Int, y: Int, durationMs: Long = 25L): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun typeText(text: String, submit: Boolean = false): Boolean {
        val root = findTargetAppWindowRoot() ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditableNode(root)
            ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("aagna_input", text))
                ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {}
        }
        if (ok && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            delay(120L)
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findEditableNode(node.getChild(i))?.let { return it }
        }
        return null
    }

    suspend fun scroll(direction: String): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val topY = dm.heightPixels * 0.25f
        val botY = dm.heightPixels * 0.78f
        val path = Path().apply {
            when (direction.lowercase()) {
                "up", "backward" -> { moveTo(cx, topY); lineTo(cx, botY) }
                "left" -> { moveTo(dm.widthPixels * 0.8f, dm.heightPixels / 2f); lineTo(dm.widthPixels * 0.2f, dm.heightPixels / 2f) }
                "right" -> { moveTo(dm.widthPixels * 0.2f, dm.heightPixels / 2f); lineTo(dm.widthPixels * 0.8f, dm.heightPixels / 2f) }
                else -> { moveTo(cx, botY); lineTo(cx, topY) }
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun keyBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun keyHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun keyRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) cont.resume(false)
        }

    companion object {
        @Volatile var instance: AagnaAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance != null
    }
}
