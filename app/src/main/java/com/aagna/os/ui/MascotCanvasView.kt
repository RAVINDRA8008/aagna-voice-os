package com.aagna.os.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.aagna.os.voice.DuplexState
import kotlin.math.cos
import kotlin.math.sin

/**
 * Cute, plump, expressive 60fps companion mascot (zero OS emojis).
 * Features: squash-and-stretch breathing bob, big glossy eyes with sparkling catchlights,
 * rosy blush cheeks, tiny cute leaf-tuft on top, cheerful curved smile, waving side flippers,
 * concentric listening pulse, sparkling thinking stars, joyful RMS speaking hop,
 * and protective golden shield badge during SAFETY_HOLD / HANDOFF.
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

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 255, 255, 255)
    }
    private val bellyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 255, 255, 255)
    }
    private val tuftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34C759")
    }
    private val tuftHighlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7CE897")
    }
    private val eyeWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#141923")
    }
    private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 255, 130, 150)
    }
    private val mouthStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#141923")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val mouthFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#141923")
    }
    private val tonguePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF6B81")
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
    }
    private val shieldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF9F0A")
        style = Paint.Style.FILL
    }
    private val shieldBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
    }
    private val wingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E9E89")
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 0, 0, 0)
    }

    private val rect = RectF()
    private val bodyPath = Path()
    private val mouthPath = Path()
    private val shieldPath = Path()
    private val starPath = Path()
    private val startMs = System.currentTimeMillis()
    private var lastW = 0
    private var lastH = 0

    private fun ensureShaders(cx: Float, cy: Float, r: Float) {
        val topColor = when (state) {
            DuplexState.SAFETY_HOLD, DuplexState.HANDOFF -> Color.parseColor("#FF9F0A")
            DuplexState.LISTENING -> Color.parseColor("#32D74B")
            DuplexState.THINKING -> Color.parseColor("#4ECDC4")
            else -> Color.parseColor("#38E5A2")
        }
        val botColor = when (state) {
            DuplexState.SAFETY_HOLD, DuplexState.HANDOFF -> Color.parseColor("#E07A00")
            DuplexState.LISTENING -> Color.parseColor("#18A87A")
            DuplexState.THINKING -> Color.parseColor("#1DA1B8")
            else -> Color.parseColor("#14B88A")
        }
        bodyPaint.shader = LinearGradient(
            cx, cy - r * 1.15f, cx, cy + r * 1.05f,
            topColor, botColor, Shader.TileMode.CLAMP
        )
        wingPaint.color = botColor
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val t = (System.currentTimeMillis() - startMs) / 1000f
        val cx = width / 2f
        val cy = height / 2f + height * 0.04f
        val r = minOf(width, height) * 0.34f

        ensureShaders(cx, cy, r)
        lastW = width
        lastH = height

        // Squash & stretch breathing animation
        val breath = sin(t * 2.8f)
        val hop = when (state) {
            DuplexState.SPEAKING -> -rmsLevel * r * 0.28f - kotlin.math.abs(sin(t * 9f)) * r * 0.08f
            DuplexState.BARGE_IN -> -r * 0.14f
            else -> breath * r * 0.045f
        }
        val sx = 1f + when (state) {
            DuplexState.SPEAKING -> rmsLevel * 0.07f
            else -> -breath * 0.025f
        }
        val sy = 1f / sx
        val my = cy + hop

        // Soft ground shadow
        val shadowScale = (1f + hop / (r * 2f)).coerceIn(0.65f, 1.1f)
        canvas.drawOval(
            cx - r * 0.62f * shadowScale,
            cy + r * 0.90f,
            cx + r * 0.62f * shadowScale,
            cy + r * 1.06f,
            shadowPaint
        )

        // State halos behind character
        when (state) {
            DuplexState.LISTENING -> {
                haloPaint.color = Color.parseColor("#32D74B")
                haloPaint.strokeWidth = r * 0.10f
                val pulse = 1.24f + rmsLevel * 0.30f + sin(t * 5.2f) * 0.07f
                haloPaint.alpha = (120 + (sin(t * 5.2f) * 60).toInt()).coerceIn(50, 190)
                canvas.drawCircle(cx, my, r * pulse, haloPaint)
            }
            DuplexState.BARGE_IN -> {
                haloPaint.color = Color.parseColor("#FFD60A")
                haloPaint.strokeWidth = r * 0.12f
                haloPaint.alpha = 210
                canvas.drawCircle(cx, my, r * 1.36f, haloPaint)
            }
            DuplexState.THINKING -> {
                for (i in 0 until 3) {
                    val a = t * 3.6f + i * 2.094f
                    val ox = cx + cos(a) * r * 1.25f
                    val oy = my - r * 0.15f + sin(a) * r * 0.95f
                    drawTinyStar(canvas, ox, oy, r * 0.14f, starPaint)
                }
            }
            else -> Unit
        }

        canvas.save()
        canvas.scale(sx, sy, cx, my + r * 0.45f)

        // Cute side waving arms/flippers
        val wave = if (state == DuplexState.SPEAKING) sin(t * 10f) * 0.28f else sin(t * 2.8f) * 0.08f
        canvas.save()
        canvas.rotate(-18f + Math.toDegrees(wave.toDouble()).toFloat(), cx - r * 0.86f, my + r * 0.12f)
        rect.set(cx - r * 1.12f, my - r * 0.05f, cx - r * 0.72f, my + r * 0.56f)
        canvas.drawRoundRect(rect, r * 0.25f, r * 0.25f, wingPaint)
        canvas.restore()

        canvas.save()
        canvas.rotate(18f - Math.toDegrees(wave.toDouble()).toFloat(), cx + r * 0.86f, my + r * 0.12f)
        rect.set(cx + r * 0.72f, my - r * 0.05f, cx + r * 1.12f, my + r * 0.56f)
        canvas.drawRoundRect(rect, r * 0.25f, r * 0.25f, wingPaint)
        canvas.restore()

        // Cute bouncy leaf-tuft on top of head
        val tuftSway = sin(t * 3.2f) * 5f
        canvas.save()
        canvas.rotate(tuftSway, cx, my - r * 0.86f)
        rect.set(cx - r * 0.18f, my - r * 1.24f, cx + r * 0.06f, my - r * 0.76f)
        canvas.drawRoundRect(rect, r * 0.16f, r * 0.16f, tuftPaint)
        rect.set(cx - r * 0.02f, my - r * 1.14f, cx + r * 0.20f, my - r * 0.78f)
        canvas.drawRoundRect(rect, r * 0.14f, r * 0.14f, tuftHighlight)
        canvas.restore()

        // Plump adorable bean/teardrop body
        bodyPath.reset()
        bodyPath.moveTo(cx, my - r * 0.94f)
        bodyPath.cubicTo(
            cx + r * 0.74f, my - r * 0.94f,
            cx + r * 0.98f, my - r * 0.22f,
            cx + r * 0.92f, my + r * 0.36f
        )
        bodyPath.cubicTo(
            cx + r * 0.86f, my + r * 0.86f,
            cx + r * 0.44f, my + r * 0.92f,
            cx, my + r * 0.92f
        )
        bodyPath.cubicTo(
            cx - r * 0.44f, my + r * 0.92f,
            cx - r * 0.86f, my + r * 0.86f,
            cx - r * 0.92f, my + r * 0.36f
        )
        bodyPath.cubicTo(
            cx - r * 0.98f, my - r * 0.22f,
            cx - r * 0.74f, my - r * 0.94f,
            cx, my - r * 0.94f
        )
        bodyPath.close()
        canvas.drawPath(bodyPath, bodyPaint)

        // Soft glossy forehead highlight
        rect.set(cx - r * 0.48f, my - r * 0.78f, cx + r * 0.16f, my - r * 0.44f)
        canvas.drawOval(rect, highlightPaint)

        // Warm creamy tummy oval
        rect.set(cx - r * 0.56f, my + r * 0.20f, cx + r * 0.56f, my + r * 0.84f)
        canvas.drawOval(rect, bellyPaint)

        // Big expressive Duolingo/Regain-style eyes
        val blinkPhase = t % 3.8f
        val blinkFactor = if (state == DuplexState.IDLE && blinkPhase > 3.62f) 0.12f else 1f
        val eyeXOff = r * 0.33f
        val eyeY = my - r * 0.10f
        val eyeW = r * 0.23f
        val eyeH = r * 0.27f * blinkFactor
        val lookX = if (state == DuplexState.THINKING) sin(t * 2.5f) * r * 0.05f else 0f
        val lookY = if (state == DuplexState.THINKING) -r * 0.04f else 0f

        for (sign in listOf(-1f, 1f)) {
            val ex = cx + sign * eyeXOff
            canvas.drawOval(ex - eyeW, eyeY - eyeH, ex + eyeW, eyeY + eyeH, eyeWhitePaint)
            if (blinkFactor > 0.35f) {
                val pW = eyeW * 0.62f
                val pH = eyeH * 0.66f
                val px = ex + lookX
                val py = eyeY + lookY + r * 0.01f
                canvas.drawOval(px - pW, py - pH, px + pW, py + pH, pupilPaint)
                // Big sparkling catchlight + tiny secondary sparkle
                canvas.drawCircle(px - pW * 0.36f, py - pH * 0.36f, pW * 0.34f, sparklePaint)
                canvas.drawCircle(px + pW * 0.35f, py + pH * 0.30f, pW * 0.16f, sparklePaint)
            }
        }

        // Rosy blush cheeks
        canvas.drawOval(
            cx - r * 0.68f, eyeY + r * 0.20f,
            cx - r * 0.38f, eyeY + r * 0.36f, blushPaint
        )
        canvas.drawOval(
            cx + r * 0.38f, eyeY + r * 0.20f,
            cx + r * 0.68f, eyeY + r * 0.36f, blushPaint
        )

        // Cute smile / talking mouth
        val mouthY = eyeY + r * 0.30f
        if (state == DuplexState.SPEAKING) {
            val openH = r * (0.10f + rmsLevel * 0.18f)
            rect.set(cx - r * 0.19f, mouthY - r * 0.04f, cx + r * 0.19f, mouthY + openH)
            canvas.drawOval(rect, mouthFill)
            rect.set(cx - r * 0.11f, mouthY + openH * 0.42f, cx + r * 0.11f, mouthY + openH * 0.96f)
            canvas.drawOval(rect, tonguePaint)
        } else {
            mouthStroke.strokeWidth = r * 0.065f
            mouthPath.reset()
            if (state == DuplexState.SAFETY_HOLD || state == DuplexState.HANDOFF) {
                // Cute concerned little 'o'
                canvas.drawCircle(cx, mouthY + r * 0.04f, r * 0.07f, mouthStroke)
            } else {
                mouthPath.moveTo(cx - r * 0.16f, mouthY)
                mouthPath.quadTo(cx, mouthY + r * 0.16f, cx + r * 0.16f, mouthY)
                canvas.drawPath(mouthPath, mouthStroke)
            }
        }

        canvas.restore()

        // Cute protective golden shield badge on SAFETY_HOLD / HANDOFF
        if (state == DuplexState.SAFETY_HOLD || state == DuplexState.HANDOFF) {
            val sx0 = cx + r * 0.72f
            val sy0 = my - r * 0.66f
            val sr = r * 0.34f
            shieldBorder.strokeWidth = r * 0.07f
            shieldPath.reset()
            shieldPath.moveTo(sx0, sy0 - sr)
            shieldPath.lineTo(sx0 + sr * 0.85f, sy0 - sr * 0.48f)
            shieldPath.lineTo(sx0 + sr * 0.68f, sy0 + sr * 0.38f)
            shieldPath.lineTo(sx0, sy0 + sr)
            shieldPath.lineTo(sx0 - sr * 0.68f, sy0 + sr * 0.38f)
            shieldPath.lineTo(sx0 - sr * 0.85f, sy0 - sr * 0.48f)
            shieldPath.close()
            canvas.drawPath(shieldPath, shieldPaint)
            canvas.drawPath(shieldPath, shieldBorder)
        }

        postInvalidateOnAnimation()
    }

    private fun drawTinyStar(canvas: Canvas, x: Float, y: Float, size: Float, paint: Paint) {
        starPath.reset()
        starPath.moveTo(x, y - size)
        starPath.lineTo(x + size * 0.30f, y - size * 0.30f)
        starPath.lineTo(x + size, y)
        starPath.lineTo(x + size * 0.30f, y + size * 0.30f)
        starPath.lineTo(x, y + size)
        starPath.lineTo(x - size * 0.30f, y + size * 0.30f)
        starPath.lineTo(x - size, y)
        starPath.lineTo(x - size * 0.30f, y - size * 0.30f)
        starPath.close()
        canvas.drawPath(starPath, paint)
    }
}
