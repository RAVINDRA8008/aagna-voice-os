package com.aagna.os.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.aagna.os.voice.DuplexState
import kotlin.math.cos
import kotlin.math.sin

/**
 * 60fps custom Canvas cute vector mascot (zero OS emojis).
 * Expressions: IDLE blink, LISTENING concentric halo, THINKING warm amber orbit,
 * SPEAKING joyful RMS bounce, BARGE_IN ripple, SAFETY_HOLD protective shield badge.
 */
class MascotCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var state: DuplexState = DuplexState.IDLE
        set(value) {
            field = value
            invalidate()
        }

    var rmsLevel: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5F5F7")
    }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1C1C1E")
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0A84FF")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val amberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF9F0A")
    }
    private val shieldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF453A")
        style = Paint.Style.FILL
    }
    private val shieldStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val rect = RectF()
    private val shieldPath = Path()
    private var startMs = System.currentTimeMillis()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val elapsed = (System.currentTimeMillis() - startMs) / 1000f
        val cx = width / 2f
        val cy = height / 2f
        val baseR = minOf(width, height) * 0.32f

        val bounce = when (state) {
            DuplexState.SPEAKING -> -rmsLevel * baseR * 0.25f + sin(elapsed * 8f) * 2.5f
            DuplexState.IDLE -> sin(elapsed * 2.2f) * 2.0f
            else -> 0f
        }
        val my = cy + bounce

        // State halos (Functional layer feedback)
        when (state) {
            DuplexState.LISTENING -> {
                accentPaint.color = Color.parseColor("#30D158")
                accentPaint.alpha = (110 + (sin(elapsed * 5f) * 60).toInt()).coerceIn(40, 200)
                val pulseR = baseR * (1.28f + rmsLevel * 0.35f + sin(elapsed * 4f) * 0.06f)
                canvas.drawCircle(cx, my, pulseR, accentPaint)
            }
            DuplexState.BARGE_IN -> {
                accentPaint.color = Color.parseColor("#FF9F0A")
                accentPaint.alpha = 200
                canvas.drawCircle(cx, my, baseR * 1.38f, accentPaint)
            }
            DuplexState.THINKING -> {
                val orbitR = baseR * 1.28f
                val angle = elapsed * 3.8f
                for (i in 0 until 3) {
                    val a = angle + i * 2.094f
                    val ox = cx + cos(a) * orbitR
                    val oy = my + sin(a) * orbitR
                    amberPaint.alpha = 180 + i * 25
                    canvas.drawCircle(ox, oy, baseR * 0.12f, amberPaint)
                }
            }
            else -> Unit
        }

        // Cute rounded squircle body
        rect.set(cx - baseR, my - baseR * 0.92f, cx + baseR, my + baseR * 0.92f)
        canvas.drawRoundRect(rect, baseR * 0.72f, baseR * 0.72f, bodyPaint)

        // Inner dark visor face
        val vw = baseR * 0.72f
        val vh = baseR * 0.44f
        rect.set(cx - vw, my - vh * 0.75f, cx + vw, my + vh * 0.85f)
        canvas.drawRoundRect(rect, vh * 0.65f, vh * 0.65f, facePaint)

        // Eyes with gentle blink in IDLE
        val blinkPhase = elapsed % 4.2f
        val eyeOpen = if (state == DuplexState.IDLE && blinkPhase > 4.02f) 0.18f else 1f
        val eyeR = baseR * 0.13f
        val eyeY = my + baseR * 0.04f
        val eyeOffsetX = baseR * 0.30f

        eyePaint.color = when (state) {
            DuplexState.LISTENING -> Color.parseColor("#30D158")
            DuplexState.THINKING -> Color.parseColor("#FF9F0A")
            DuplexState.SAFETY_HOLD, DuplexState.HANDOFF -> Color.parseColor("#FF453A")
            else -> Color.WHITE
        }

        canvas.drawOval(
            cx - eyeOffsetX - eyeR, eyeY - eyeR * eyeOpen,
            cx - eyeOffsetX + eyeR, eyeY + eyeR * eyeOpen, eyePaint
        )
        canvas.drawOval(
            cx + eyeOffsetX - eyeR, eyeY - eyeR * eyeOpen,
            cx + eyeOffsetX + eyeR, eyeY + eyeR * eyeOpen, eyePaint
        )

        // Tiny mouth when speaking
        if (state == DuplexState.SPEAKING) {
            val mh = (baseR * 0.06f + rmsLevel * baseR * 0.10f)
            canvas.drawRoundRect(
                cx - baseR * 0.14f, my + baseR * 0.24f,
                cx + baseR * 0.14f, my + baseR * 0.24f + mh,
                mh / 2f, mh / 2f, eyePaint
            )
        }

        // Protective shield badge for SAFETY_HOLD / HANDOFF
        if (state == DuplexState.SAFETY_HOLD || state == DuplexState.HANDOFF) {
            val sx = cx + baseR * 0.72f
            val sy = my - baseR * 0.66f
            val sr = baseR * 0.34f
            shieldPath.reset()
            shieldPath.moveTo(sx, sy - sr)
            shieldPath.lineTo(sx + sr * 0.85f, sy - sr * 0.5f)
            shieldPath.lineTo(sx + sr * 0.7f, sy + sr * 0.35f)
            shieldPath.lineTo(sx, sy + sr)
            shieldPath.lineTo(sx - sr * 0.7f, sy + sr * 0.35f)
            shieldPath.lineTo(sx - sr * 0.85f, sy - sr * 0.5f)
            shieldPath.close()
            canvas.drawPath(shieldPath, shieldPaint)
            canvas.drawPath(shieldPath, shieldStroke)
        }

        postInvalidateOnAnimation()
    }
}
