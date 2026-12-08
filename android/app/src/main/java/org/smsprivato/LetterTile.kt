package org.smsprivato

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable

/** Avatar circolare con iniziale, come la LetterTileDrawable di AOSP. */
class LetterTile(name: String?, private val key: String) : Drawable() {
    private val letter = name?.trim()?.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString()
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLORS[Math.floorMod(key.hashCode(), COLORS.size)] }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val bounds = Rect()

    override fun draw(canvas: Canvas) {
        val b = getBounds()
        val r = minOf(b.width(), b.height()) / 2f
        canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), r, circle)
        if (letter != null) {
            textPaint.textSize = r
            textPaint.getTextBounds(letter, 0, 1, bounds)
            canvas.drawText(letter, b.exactCenterX(), b.exactCenterY() + bounds.height() / 2f, textPaint)
        } else {
            // sagoma generica per numeri sconosciuti
            val cx = b.exactCenterX(); val cy = b.exactCenterY()
            canvas.drawCircle(cx, cy - r * 0.18f, r * 0.28f, textPaint)
            canvas.drawCircle(cx, cy + r * 0.62f, r * 0.5f, textPaint)
        }
    }

    override fun setAlpha(alpha: Int) { circle.alpha = alpha; textPaint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { circle.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private val COLORS = intArrayOf(
            0xFFDB4437.toInt(), 0xFFE91E63.toInt(), 0xFF9C27B0.toInt(), 0xFF673AB7.toInt(),
            0xFF3F51B5.toInt(), 0xFF4285F4.toInt(), 0xFF039BE5.toInt(), 0xFF0097A7.toInt(),
            0xFF009688.toInt(), 0xFF0F9D58.toInt(), 0xFF689F38.toInt(), 0xFFEF6C00.toInt(),
            0xFFFF5722.toInt(), 0xFF757575.toInt(),
        )
    }
}
