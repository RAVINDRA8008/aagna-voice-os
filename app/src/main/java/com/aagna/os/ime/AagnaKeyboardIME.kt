package com.aagna.os.ime

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 100% original in-app InputMethodService owned by Aagna Voice OS.
 *
 * Gives the autonomous agent reliable Unicode text injection, field clearing,
 * and IME Search/Send/Enter submission across YouTube, Swiggy, Blinkit, WhatsApp,
 * WebViews, and Flutter apps — without any second APK, local HTTP/WS ports,
 * auth tokens, or AGPL dependencies.
 */
class AagnaKeyboardIME : InputMethodService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        lastEditorInfo = attribute
    }

    override fun onFinishInput() {
        super.onFinishInput()
        lastEditorInfo = null
    }

    override fun onCreateInputView(): View {
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (10 * density).toInt()

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF141312"))
                setStroke((1 * density).toInt(), Color.parseColor("#33FFFFFF"))
            }
        }

        val status = TextView(this).apply {
            text = "Aagna Keyboard Ready"
            setTextColor(Color.parseColor("#FFF4EFEA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val switchBtn = TextView(this).apply {
            text = "Switch Keyboard"
            setTextColor(Color.parseColor("#FFE8A849"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16 * density
                setColor(Color.parseColor("#22E8A849"))
            }
            setOnClickListener {
                try {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showInputMethodPicker()
                } catch (_: Exception) {}
            }
        }

        bar.addView(status)
        bar.addView(switchBtn)
        return bar
    }

    private fun performCommit(text: String, clearFirst: Boolean, submit: Boolean): Boolean {
        val ic: InputConnection = currentInputConnection ?: return false
        if (clearFirst) {
            clearInternal(ic)
        }
        val committed = if (text.isNotEmpty()) ic.commitText(text, 1) else true
        if (submit) {
            submitInternal(ic)
        }
        return committed
    }

    private fun clearInternal(ic: InputConnection): Boolean {
        return try {
            ic.performContextMenuAction(android.R.id.selectAll)
            ic.commitText("", 1)
            val before = ic.getTextBeforeCursor(1000, 0)?.length ?: 0
            val after = ic.getTextAfterCursor(1000, 0)?.length ?: 0
            if (before > 0 || after > 0) {
                ic.deleteSurroundingText(before, after)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun submitInternal(ic: InputConnection): Boolean {
        val actionId = lastEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_UNSPECIFIED
        val handled = when (actionId) {
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_NEXT -> ic.performEditorAction(actionId)
            else -> false
        }
        if (!handled) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        return true
    }

    companion object {
        @Volatile
        private var instance: AagnaKeyboardIME? = null

        @Volatile
        private var lastEditorInfo: EditorInfo? = null

        /** True when Aagna's built-in IME is currently active and attached. */
        val isActive: Boolean
            get() = instance?.currentInputConnection != null

        /** True when Aagna's IME service has been started (even if no text box is focused yet). */
        val isServiceAlive: Boolean
            get() = instance != null

        /**
         * Commits Unicode text (Telugu/Hindi/English) directly through InputConnection.
         * Must be safe to call from any coroutine dispatcher.
         */
        fun commitText(text: String, clearFirst: Boolean = false, submit: Boolean = false): Boolean {
            val svc = instance ?: return false
            if (svc.currentInputConnection == null) return false
            return if (Looper.myLooper() == Looper.getMainLooper()) {
                svc.performCommit(text, clearFirst, submit)
            } else {
                var result = false
                val lock = Object()
                synchronized(lock) {
                    var done = false
                    svc.mainHandler.post {
                        result = try {
                            svc.performCommit(text, clearFirst, submit)
                        } catch (_: Exception) {
                            false
                        }
                        synchronized(lock) {
                            done = true
                            lock.notifyAll()
                        }
                    }
                    val deadline = System.currentTimeMillis() + 1200L
                    while (!done) {
                        val rem = deadline - System.currentTimeMillis()
                        if (rem <= 0L) break
                        try {
                            lock.wait(rem)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                result
            }
        }

        fun clearField(): Boolean = commitText(text = "", clearFirst = true, submit = false)

        fun pressEnter(): Boolean {
            val svc = instance ?: return false
            val ic = svc.currentInputConnection ?: return false
            return try {
                svc.submitInternal(ic)
            } catch (_: Exception) {
                false
            }
        }
    }
}
