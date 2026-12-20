package io.nekohasekai.sagernet.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Semi-transparent overlay with a large square cutout for QR scanning.
 * The square is nearly screen-width for maximum camera utilization.
 */
class ScanOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val overlayPaint = Paint().apply {
        color = Color.argb(120, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val clearPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        isAntiAlias = true
    }

    private val borderPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
        isAntiAlias = true
    }

    private val cornerPaint = Paint().apply {
        color = Color.argb(220, 130, 130, 255)
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
        isAntiAlias = true
    }

    private val cutout = RectF()
    private val cornerLen = 48f

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        // Square side = screen width - 48dp margins
        val margin = 24f * resources.displayMetrics.density
        val side = min(w, h) - margin * 2
        val left = (w - side) / 2f
        val top = (h - side) / 2f
        cutout.set(left, top, left + side, top + side)

        // Draw on offscreen layer for clear xfermode
        val sc = canvas.saveLayer(0f, 0f, w, h, null)

        // Fill overlay
        canvas.drawRect(0f, 0f, w, h, overlayPaint)

        // Cut out the scanning area
        canvas.drawRoundRect(cutout, 16f, 16f, clearPaint)

        canvas.restoreToCount(sc)

        // Border
        canvas.drawRoundRect(cutout, 16f, 16f, borderPaint)

        // Corner accents
        val l = cutout.left
        val t = cutout.top
        val r = cutout.right
        val b = cutout.bottom
        val cl = cornerLen * resources.displayMetrics.density / 2f

        // Top-left
        canvas.drawLine(l, t + cl, l, t, cornerPaint)
        canvas.drawLine(l, t, l + cl, t, cornerPaint)
        // Top-right
        canvas.drawLine(r - cl, t, r, t, cornerPaint)
        canvas.drawLine(r, t, r, t + cl, cornerPaint)
        // Bottom-left
        canvas.drawLine(l, b - cl, l, b, cornerPaint)
        canvas.drawLine(l, b, l + cl, b, cornerPaint)
        // Bottom-right
        canvas.drawLine(r - cl, b, r, b, cornerPaint)
        canvas.drawLine(r, b - cl, r, b, cornerPaint)
    }
}
