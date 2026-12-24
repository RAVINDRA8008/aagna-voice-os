package com.aagna.os.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay

/** In-process Android AccessibilityService (<20 ms UI read, zero USB/server latency). */
class AagnaAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand reads keep CPU and battery usage minimal.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    fun readPrunedScreen(): PrunedScreen {
        val dm = resources.displayMetrics
        val rootInfo = rootInActiveWindow
        val pkg = rootInfo?.packageName?.toString() ?: ""
        val imeOpen = try {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Exception) {
            false
        }
        val imeTop = if (imeOpen) {
            val rect = Rect()
            windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?.getBoundsInScreen(rect)
            rect.top
        } else 0

        val rawRoot = rootInfo?.let { convertNode(it) }
        return UiTreePruner.prune(
            root = rawRoot,
            packageName = pkg,
            activityName = "",
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
            imeOpen = imeOpen,
            imeTop = imeTop
        )
    }

    private fun convertNode(info: AccessibilityNodeInfo, depth: Int = 0): RawUiNode {
        val rect = Rect()
        info.getBoundsInScreen(rect)
        val children = if (depth < 18) {
            val list = ArrayList<RawUiNode>(info.childCount)
            for (i in 0 until info.childCount) {
                val ch = info.getChild(i) ?: continue
                list.add(convertNode(ch, depth + 1))
            }
            list
        } else {
            emptyList()
        }
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            info.hintText?.toString() ?: ""
        } else ""

        return RawUiNode(
            className = info.className?.toString() ?: "",
            resourceId = info.viewIdResourceName ?: "",
            text = info.text?.toString() ?: "",
            contentDescription = info.contentDescription?.toString() ?: "",
            hint = hint,
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            clickable = info.isClickable,
            editable = info.isEditable,
            scrollable = info.isScrollable,
            focused = info.isFocused,
            checkable = info.isCheckable,
            checked = info.isChecked,
            selected = info.isSelected,
            enabled = info.isEnabled,
            visible = info.isVisibleToUser,
            isPassword = info.isPassword,
            children = children
        )
    }

    fun startApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun tapXY(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun tapText(text: String, nodeId: Int? = null, screen: PrunedScreen? = null): Boolean {
        if (WorkflowGuards.isAutoTapDenied(text)) return false
        val root = rootInActiveWindow
        if (root != null) {
            val matches = root.findAccessibilityNodeInfosByText(text)
            for (m in matches) {
                var curr: AccessibilityNodeInfo? = m
                while (curr != null) {
                    if (curr.isClickable) {
                        if (curr.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                        break
                    }
                    curr = curr.parent
                }
            }
        }
        val fallbackNode = if (nodeId != null) screen?.nodeById(nodeId) else null
        return if (fallbackNode != null) tapXY(fallbackNode.centerX, fallbackNode.centerY) else false
    }

    fun typeText(text: String, nodeId: Int? = null, screen: PrunedScreen? = null, submit: Boolean = false): Boolean {
        val prunedTarget = if (nodeId != null) screen?.nodeById(nodeId) else null
        val target = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditableNode(prunedTarget)
            ?: findEditableNode(null)
            ?: return false

        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && submit) {
            var submitted = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            if (!submitted) {
                // Fallback: try tapping the soft keyboard's Search/Enter/Go key in IME window
                try {
                    val imeWin = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    val imeRoot = imeWin?.root
                    if (imeRoot != null) {
                        for (lbl in listOf("Search", "Enter", "Go", "Done", "Send")) {
                            val keys = imeRoot.findAccessibilityNodeInfosByText(lbl)
                            if (keys.isNotEmpty()) {
                                if (keys.first().performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                    submitted = true
                                    break
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        return ok
    }

    private fun findEditableNode(pruned: PrunedNode?): AccessibilityNodeInfo? {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        try {
            windows.forEach { w ->
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    w.root?.let { roots.add(it) }
                }
            }
        } catch (_: Exception) {}

        val rect = Rect()
        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.addLast(root)
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                val cls = n.className?.toString() ?: ""
                val isInput = n.isEditable || cls.contains("EditText", ignoreCase = true)
                if (isInput) {
                    if (pruned == null) return n
                    n.getBoundsInScreen(rect)
                    if (kotlin.math.abs(rect.centerX() - pruned.centerX) < 120 &&
                        kotlin.math.abs(rect.centerY() - pruned.centerY) < 120
                    ) {
                        return n
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.addLast(it) }
                }
            }
        }
        return null
    }

    fun scroll(direction: String): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val topY = dm.heightPixels * 0.25f
        val botY = dm.heightPixels * 0.78f
        val path = Path().apply {
            if (direction == "down") {
                moveTo(cx, botY)
                lineTo(cx, topY)
            } else {
                moveTo(cx, topY)
                lineTo(cx, botY)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun keyBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun keyHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** Tree stability polling: wait 650 ms, then poll every 120 ms (max 800 ms) for 2 matching hashes. */
    suspend fun waitForStableScreen(): PrunedScreen {
        delay(650L)
        var prev = readPrunedScreen()
        var elapsed = 0L
        while (elapsed < 800L) {
            delay(120L)
            elapsed += 120L
            val curr = readPrunedScreen()
            if (curr.screenHash == prev.screenHash) return curr
            prev = curr
        }
        return prev
    }

    companion object {
        @Volatile
        var instance: AagnaAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance != null
    }
}
