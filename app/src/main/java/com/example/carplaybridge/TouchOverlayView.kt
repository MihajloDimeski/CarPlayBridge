package com.example.carplaybridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Lightweight non-interactive overlay drawn atop CarDashboardPresentation
 * to show a crisp cyan touch ring wherever the user touches the 7090P screen.
 */
class TouchOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var touchX = -1f
    private var touchY = -1f
    private var touching = false
    private var fadeUntilMs = 0L

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 56, 189, 248)
        style = Paint.Style.FILL
    }

    private val clearRunnable = Runnable {
        touching = false
        invalidate()
    }

    fun showTouch(x: Float, y: Float, isDownOrMove: Boolean) {
        touchX = x
        touchY = y
        touching = isDownOrMove
        fadeUntilMs = System.currentTimeMillis() + if (isDownOrMove) 1_500L else 220L
        removeCallbacks(clearRunnable)
        if (!isDownOrMove) {
            postDelayed(clearRunnable, 220L)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        if (touchX < 0f || touchY < 0f) return
        if (!touching && now > fadeUntilMs) return
        val radius = if (touching) 18f else 24f
        canvas.drawCircle(touchX, touchY, radius, dotPaint)
        canvas.drawCircle(touchX, touchY, radius, ringPaint)
    }
}
