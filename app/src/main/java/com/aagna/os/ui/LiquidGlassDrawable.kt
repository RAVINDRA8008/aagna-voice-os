package com.aagna.os.ui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.WindowManager

/**
 * Apple HIG + Warm Liquid Glass surface system for Aagna v6.0.
 * Warm companion palette (Soft Peach / Lavender / Gentle Cyan / Warm Obsidian)
 * replacing harsh neon colors for calm, approachable everyday use.
 */
object LiquidGlassTokens {
    const val SURFACE_BG = 0xFF121118.toInt()
    const val CARD_ELEVATED = 0xCC1E1C28.toInt()
    const val GLASS_FILL_BLUR_ON = 0x8F1A1824.toInt()
    const val GLASS_FILL_FALLBACK = 0xD616141F.toInt()
    const val GLASS_FILL_PILL = 0xCC14121C.toInt()

    const val SPECULAR_TOP = 0x8CFFFFFF.toInt()
    const val SPECULAR_MID = 0x26FFFFFF.toInt()
    const val SPECULAR_BOTTOM = 0x12FFFFFF.toInt()

    const val TEXT_PRIMARY = 0xFFF5F2F7.toInt()
    const val TEXT_SECONDARY = 0xFFB8B2C2.toInt()
    const val TEXT_TELEMETRY = 0xFF918B9C.toInt()

    // v6.0 Warm Companion Glow Palette (Soft Peach / Lavender / Gentle Cyan / Cream)
    const val WARM_PEACH = 0xFFFFBEA3.toInt()
    const val WARM_LAVENDER = 0xFFC6B4FF.toInt()
    const val WARM_CYAN = 0xFF9CE3EB.toInt()
    const val WARM_CREAM = 0xFFFFF8F2.toInt()

    const val ACCENT_CORE = WARM_CYAN
    const val ACCENT_INDIGO = WARM_LAVENDER
    const val ACCENT_VIOLET = WARM_PEACH

    const val STATUS_OK = 0xFF5EEAD4.toInt()
    const val STATUS_WARN = 0xFFFBD38D.toInt()
    const val STATUS_DANGER = 0xFFF28B72.toInt()

    fun isCrossWindowBlurAvailable(wm: WindowManager): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled
    }

    fun applyCrossWindowBlur(
        wm: WindowManager,
        lp: WindowManager.LayoutParams,
        blurRadiusPx: Int
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled && blurRadiusPx > 0) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            lp.blurBehindRadius = blurRadiusPx
            return true
        }
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            lp.blurBehindRadius = 0
        }
        return false
    }
}

class LiquidGlassDrawable(
    private val cornerRadiusPx: Float,
    private val fillColor: Int = LiquidGlassTokens.GLASS_FILL_FALLBACK,
    private val tintRimColor: Int = LiquidGlassTokens.SPECULAR_TOP,
    private val strokeWidthPx: Float = 2f,
    private val enableNoiseGrain: Boolean = true
) : Drawable() {

    private val rect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val noisePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        alpha = 14
        shader = BitmapShader(sharedNoiseBitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val inset = strokeWidthPx * 0.5f
        rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)

        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        if (enableNoiseGrain) {
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, noisePaint)
        }
        sheenPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.top + rect.height() * 0.42f,
            0x22FFF8F2, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, sheenPaint)

        rimPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom,
            intArrayOf(tintRimColor, LiquidGlassTokens.SPECULAR_MID, LiquidGlassTokens.SPECULAR_BOTTOM),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, rimPaint)
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private val sharedNoiseBitmap: Bitmap by lazy {
            val size = 64
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(size * size)
            var seed = 0x4141474E
            for (i in pixels.indices) {
                seed = seed * 1664525 + 1013904223
                val lum = (seed ushr 24) and 0xFF
                pixels[i] = Color.argb(255, lum, lum, lum)
            }
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            bmp
        }
    }
}
