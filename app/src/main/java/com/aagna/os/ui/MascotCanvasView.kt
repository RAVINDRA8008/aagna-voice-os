package com.aagna.os.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import com.aagna.os.voice.DuplexState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 60 fps Apple Liquid Glass Squircle Orb-Buddy ("Aagna"):
 * - Soft luminous squircle body with cyan -> indigo -> violet gradient + specular dome highlight
 * - Cute tapered ear-fins that bob gently with breathing physics
 * - Deep obsidian glass visor with expressive blinking, gaze-tracking glowing eyes
 * - 3-layer voice aura synced to live mic/TTS RMS
 * - 3D orbital thinking ring during Sarvam planner reasoning
 * - Barge-in shockwave ripple & Crimson/Amber Safety Gate shield halo
 */
class MascotCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile var state: DuplexState = DuplexState.IDLE
        set(value) {
            if (field != value) {
                if (value == DuplexState.BARGE_IN) {
                    shockwavePhase = 0.01f
                }
                field = value
            }
        }

    @Volatile var rmsLevel: Float = 0f

    private var smoothRms = 0f
    private var phase = 0f
    private var blinkTimer = 0f
    private var nextBlinkAt = 2.8f
    private var blinkAmount = 0f // 0 = open, 1 = closed
    private var shockwavePhase = 0f // 0 = inactive, 0..1 expanding ring
    private var lastFrameNs = 0L
    private var running = false

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val earPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEE070B14.toInt()
    }
    private val visorRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x55FFFFFF
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val orbitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val shockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val bodyRect = RectF()
    private val visorRect = RectF()
    private val mouthRect = RectF()
    private val orbitRect = RectF()
    private val earPath = Path()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastFrameNs == 0L) 0.016f
            else ((frameTimeNanos - lastFrameNs) / 1_000_000_000f).coerceIn(0.004f, 0.05f)
            lastFrameNs = frameTimeNanos

            // Smooth RMS with fast attack, gentle release
            val targetRms = rmsLevel.coerceIn(0f, 1f)
            val alpha = if (targetRms > smoothRms) 0.35f else 0.12f
            smoothRms += (targetRms - smoothRms) * alpha

            val speed = when (state) {
                DuplexState.THINKING -> 4.2f
                DuplexState.LISTENING -> 2.8f
                DuplexState.SPEAKING -> 3.4f
                DuplexState.SAFETY_HOLD -> 2.4f
                DuplexState.BARGE_IN -> 5.0f
                else -> 1.6f
            }
            phase = (phase + dt * speed) % (2f * PI.toFloat() * 100f)

            // Natural blink cycle
            blinkTimer += dt
            if (blinkTimer >= nextBlinkAt) {
                val intoBlink = blinkTimer - nextBlinkAt
                val blinkDur = 0.16f
                if (intoBlink < blinkDur) {
                    blinkAmount = sin((intoBlink / blinkDur) * PI.toFloat())
                } else {
                    blinkAmount = 0f
                    blinkTimer = 0f
                    nextBlinkAt = 2.6f + ((phase * 13.7f) % 2.2f)
                }
            }

            if (shockwavePhase > 0f) {
                shockwavePhase += dt * 2.6f
                if (shockwavePhase >= 1f) shockwavePhase = 0f
            }

            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.52f
        val baseR = min(w, h) * 0.33f

        val (primaryCol, secondaryCol, eyeCol) = paletteForState(state)

        // 1. 3-Layer Dynamic Voice Aura
        val rmsBoost = smoothRms * baseR * 0.45f
        val breath = sin(phase) * 0.035f
        for (layer in 3 downTo 1) {
            val layerR = baseR * (1.06f + layer * 0.14f + breath) + rmsBoost * (layer * 0.35f)
            val baseAlpha = when (state) {
                DuplexState.LISTENING, DuplexState.SPEAKING -> (54 - layer * 13) + (smoothRms * 55).toInt()
                DuplexState.SAFETY_HOLD -> (60 - layer * 14)
                DuplexState.THINKING -> (44 - layer * 10)
                else -> (28 - layer * 7)
            }.coerceIn(6, 120)
            auraPaint.shader = RadialGradient(
                cx, cy, layerR.coerceAtLeast(1f),
                Color.argb(baseAlpha, Color.red(primaryCol), Color.green(primaryCol), Color.blue(primaryCol)),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, layerR, auraPaint)
        }

        // 2. Barge-In Shockwave Ripple
        if (shockwavePhase > 0f) {
            val sr = baseR * (1.0f + shockwavePhase * 0.75f)
            shockPaint.strokeWidth = (1f - shockwavePhase) * (baseR * 0.14f)
            shockPaint.color = Color.argb(
                ((1f - shockwavePhase) * 210).toInt().coerceIn(0, 255),
                255, 214, 10
            )
            canvas.drawCircle(cx, cy, sr, shockPaint)
        }

        // Breathing squash-and-stretch + float bob
        val bobY = sin(phase) * (baseR * 0.07f)
        val scaleX = 1f + sin(phase + 0.5f) * 0.025f + smoothRms * 0.07f
        val scaleY = 1f - sin(phase + 0.5f) * 0.025f + smoothRms * 0.05f

        canvas.save()
        canvas.translate(cx, cy + bobY)
        canvas.scale(scaleX, scaleY)

        // 3. Cute Tapered Ear-Fins
        val earWiggle = sin(phase * 1.4f) * (baseR * 0.05f)
        earPaint.shader = LinearGradient(
            0f, -baseR * 1.15f, 0f, -baseR * 0.35f,
            primaryCol, secondaryCol, Shader.TileMode.CLAMP
        )
        drawEarFin(canvas, -1f, baseR, earWiggle)
        drawEarFin(canvas, 1f, baseR, -earWiggle)

        // 4. Squircle Orb Body
        val bw = baseR * 1.06f
        val bh = baseR * 0.96f
        val cornerR = baseR * 0.62f
        bodyRect.set(-bw, -bh, bw, bh)
        bodyPaint.shader = RadialGradient(
            -bw * 0.25f, -bh * 0.38f, baseR * 1.75f,
            intArrayOf(lighten(primaryCol, 0.28f), primaryCol, secondaryCol),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(bodyRect, cornerR, cornerR, bodyPaint)

        // Specular top-left glass dome highlight
        highlightPaint.shader = LinearGradient(
            0f, -bh, 0f, -bh * 0.15f,
            0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        val hiRect = RectF(-bw * 0.72f, -bh * 0.88f, bw * 0.72f, -bh * 0.18f)
        canvas.drawRoundRect(hiRect, bh * 0.45f, bh * 0.45f, highlightPaint)

        // 1px Specular Body Rim
        rimPaint.strokeWidth = (baseR * 0.055f).coerceAtLeast(1.5f)
        rimPaint.shader = LinearGradient(
            0f, -bh, 0f, bh,
            0x99FFFFFF.toInt(), 0x22FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(bodyRect, cornerR, cornerR, rimPaint)

        // 5. Deep Obsidian Glass Visor Pill
        val vw = bw * 0.74f
        val vh = bh * 0.44f
        val vy = bh * 0.06f
        visorRect.set(-vw, vy - vh, vw, vy + vh)
        canvas.drawRoundRect(visorRect, vh, vh, visorPaint)
        visorRimPaint.strokeWidth = (baseR * 0.035f).coerceAtLeast(1f)
        canvas.drawRoundRect(visorRect, vh, vh, visorRimPaint)

        // 6. Expressive Gaze-Tracking Eyes inside Visor
        val gazeX = when (state) {
            DuplexState.THINKING -> cos(phase * 1.6f) * (vw * 0.18f)
            DuplexState.LISTENING -> sin(phase * 0.7f) * (vw * 0.06f)
            else -> sin(phase * 0.45f) * (vw * 0.08f)
        }
        val gazeY = when (state) {
            DuplexState.THINKING -> -vh * 0.14f
            DuplexState.SAFETY_HOLD -> 0f
            else -> cos(phase * 0.45f) * (vh * 0.05f)
        }
        val eyeOffsetX = vw * 0.36f
        val eyeR = (vh * 0.34f).coerceAtLeast(2.2f)
        val eyeScaleY = (1f - blinkAmount * 0.88f).coerceAtLeast(0.12f)

        eyePaint.color = eyeCol
        drawEye(canvas, -eyeOffsetX + gazeX, vy - vh * 0.04f + gazeY, eyeR, eyeScaleY)
        drawEye(canvas, eyeOffsetX + gazeX, vy - vh * 0.04f + gazeY, eyeR, eyeScaleY)

        // 7. Tiny Friendly Smile / Speaking Waveform Arc
        mouthPaint.color = eyeCol
        mouthPaint.strokeWidth = (baseR * 0.065f).coerceAtLeast(1.8f)
        val mw = vw * 0.24f
        val my = vy + vh * 0.34f
        when (state) {
            DuplexState.SPEAKING -> {
                val openH = (vh * 0.22f + smoothRms * vh * 0.42f).coerceAtMost(vh * 0.48f)
                mouthRect.set(-mw, my - openH * 0.4f, mw, my + openH * 0.6f)
                canvas.drawArc(mouthRect, 10f, 160f, false, mouthPaint)
            }
            DuplexState.SAFETY_HOLD -> {
                // Steady attentive straight line
                canvas.drawLine(-mw * 0.8f, my, mw * 0.8f, my, mouthPaint)
            }
            DuplexState.THINKING -> {
                // Subtle curious dot
                canvas.drawCircle(gazeX * 0.4f, my, mouthPaint.strokeWidth * 0.6f, eyePaint)
            }
            else -> {
                mouthRect.set(-mw, my - vh * 0.18f, mw, my + vh * 0.22f)
                canvas.drawArc(mouthRect, 18f, 144f, false, mouthPaint)
            }
        }

        canvas.restore()

        // 8. 3D Orbital Thinking Ring (drawn around body during THINKING)
        if (state == DuplexState.THINKING) {
            canvas.save()
            canvas.translate(cx, cy + bobY)
            canvas.rotate(-18f)
            val rx = baseR * 1.42f
            val ry = baseR * 0.46f
            orbitRect.set(-rx, -ry, rx, ry)
            orbitPaint.strokeWidth = (baseR * 0.08f).coerceAtLeast(2.2f)
            orbitPaint.shader = LinearGradient(
                -rx, 0f, rx, 0f,
                intArrayOf(Color.TRANSPARENT, LiquidGlassTokens.ACCENT_CORE, LiquidGlassTokens.ACCENT_VIOLET, Color.TRANSPARENT),
                floatArrayOf(0f, 0.35f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
            val startDeg = ((phase * 58f) % 360f)
            canvas.drawArc(orbitRect, startDeg, 165f, false, orbitPaint)
            canvas.restore()
        }

        // 9. Safety Gate Shield Halo
        if (state == DuplexState.SAFETY_HOLD) {
            val pulse = 1.24f + sin(phase * 2.2f) * 0.07f
            shockPaint.strokeWidth = (baseR * 0.09f).coerceAtLeast(2.2f)
            shockPaint.color = LiquidGlassTokens.STATUS_DANGER
            canvas.drawCircle(cx, cy + bobY, baseR * pulse, shockPaint)
        }
    }

    private fun drawEarFin(canvas: Canvas, dir: Float, r: Float, wiggle: Float) {
        earPath.reset()
        earPath.moveTo(dir * r * 0.56f, -r * 0.76f)
        earPath.quadTo(
            dir * r * 1.06f, -r * 1.22f + wiggle,
            dir * r * 0.94f, -r * 0.44f
        )
        earPath.close()
        canvas.drawPath(earPath, earPaint)
    }

    private fun drawEye(canvas: Canvas, x: Float, y: Float, r: Float, scaleY: Float) {
        canvas.save()
        canvas.translate(x, y)
        canvas.scale(1f, scaleY)
        canvas.drawCircle(0f, 0f, r, eyePaint)
        // Tiny specular catchlight inside each eye
        val catchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
        canvas.drawCircle(-r * 0.28f, -r * 0.28f, r * 0.28f, catchPaint)
        canvas.restore()
    }

    private fun paletteForState(st: DuplexState): Triple<Int, Int, Int> = when (st) {
        DuplexState.LISTENING -> Triple(
            LiquidGlassTokens.STATUS_OK,
            0xFF0E9F6E.toInt(),
            0xFFA7F3D0.toInt()
        )
        DuplexState.THINKING -> Triple(
            LiquidGlassTokens.ACCENT_CORE,
            LiquidGlassTokens.ACCENT_INDIGO,
            0xFFE0F2FE.toInt()
        )
        DuplexState.SPEAKING -> Triple(
            LiquidGlassTokens.ACCENT_INDIGO,
            LiquidGlassTokens.ACCENT_VIOLET,
            0xFFF5F3FF.toInt()
        )
        DuplexState.BARGE_IN -> Triple(
            LiquidGlassTokens.STATUS_WARN,
            0xFFD97706.toInt(),
            0xFFFEF3C7.toInt()
        )
        DuplexState.SAFETY_HOLD -> Triple(
            LiquidGlassTokens.STATUS_DANGER,
            0xFFBE123C.toInt(),
            0xFFFFE4E6.toInt()
        )
        DuplexState.HANDOFF -> Triple(
            LiquidGlassTokens.STATUS_WARN,
            0xFFB45309.toInt(),
            0xFFFEF3C7.toInt()
        )
        DuplexState.IDLE -> Triple(
            LiquidGlassTokens.ACCENT_CORE,
            LiquidGlassTokens.ACCENT_INDIGO,
            0xFFE0F2FE.toInt()
        )
    }

    private fun lighten(color: Int, factor: Float): Int {
        val r = (Color.red(color) + ((255 - Color.red(color)) * factor)).toInt().coerceIn(0, 255)
        val g = (Color.green(color) + ((255 - Color.green(color)) * factor)).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) + ((255 - Color.blue(color)) * factor)).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
