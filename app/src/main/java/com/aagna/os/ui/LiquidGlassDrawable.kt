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
 * Apple HIG + Liquid Glass surface system for Aagna v2.0.
 *
 * - On Android 12+ (API 31+) with cross-window blur enabled, configures real
 *   `WindowManager.LayoutParams.FLAG_BLUR_BEHIND` + `blurBehindRadius` so the app
 *   underneath blurs cleanly behind Aagna's floating capsules.
 * - On Android 8–11 (API 26–30) or devices with blur disabled, gracefully renders
 *   an obsidian frosted surface (#D10B101A) layered with a subtle 64x64 procedural
 *   monochrome grain + 1px specular top-to-bottom rim gradient.
 */
object LiquidGlassTokens {
    const val SURFACE_BG = 0xFF07090F.toInt()
    const val CARD_ELEVATED = 0xCC111725.toInt()
    const val GLASS_FILL_BLUR_ON = 0x8F0D121D.toInt()
    const val GLASS_FILL_FALLBACK = 0xD10B101A.toInt()
    const val GLASS_FILL_PILL = 0xC7090D16.toInt()

    const val SPECULAR_TOP = 0x8CFFFFFF.toInt()
    const val SPECULAR_MID = 0x26FFFFFF.toInt()
    const val SPECULAR_BOTTOM = 0x12FFFFFF.toInt()

    const val TEXT_PRIMARY = 0xFFF4F7FC.toInt()
    const val TEXT_SECONDARY = 0xFFB2BDD0.toInt()
    const val TEXT_TELEMETRY = 0xFF8FA0BA.toInt()

    const val ACCENT_CORE = 0xFF5AC8FA.toInt()
    const val ACCENT_INDIGO = 0xFF6E7BFF.toInt()
    const val ACCENT_VIOLET = 0xFFB488FF.toInt()

    const val STATUS_OK = 0xFF34D399.toInt()
    const val STATUS_WARN = 0xFFFBBF24.toInt()
    const val STATUS_DANGER = 0xFFFF5470.toInt()

    fun isCrossWindowBlurAvailable(wm: WindowManager): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled
    }

    /**
     * Enables or disables real hardware cross-window blur behind a floating overlay window.
     * Note: View.setRenderEffect only blurs the view's own content, NOT the app beneath it;
     * FLAG_BLUR_BEHIND + blurBehindRadius is the true Android 12+ cross-window blur API.
     */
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

        // 1. Translucent dark glass base
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)

        // 2. Subtle frosted monochrome grain for tactile depth (especially API 26-30)
        if (enableNoiseGrain) {
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, noisePaint)
        }

        // 3. Soft overhead specular sheen (top 38% of capsule)
        sheenPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.top + rect.height() * 0.42f,
            0x1EFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, sheenPaint)

        // 4. 1px specular rim gradient (bright top edge -> soft side -> subtle base)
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
        // Lightweight deterministic 64x64 monochrome frosted noise tile (~16 KB shared across all glass views)
        private val sharedNoiseBitmap: Bitmap by lazy {
            val size = 64
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(size * size)
            var seed = 0x4141474E // "AAGN"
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
