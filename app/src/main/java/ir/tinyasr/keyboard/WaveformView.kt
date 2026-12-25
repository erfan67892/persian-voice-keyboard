package ir.tinyasr.keyboard

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Canvas
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight theme-aware animated level-bar visualizer for active voice recording.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 16
    private val levels = FloatArray(barCount) { 0.1f }
    private var active = false
    private var activeColor: Int = Color.parseColor("#D93025")
    private var idleColor: Int = Color.parseColor("#94A3B8")

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = idleColor
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    fun setColors(activeColor: Int, idleColor: Int) {
        this.activeColor = activeColor
        this.idleColor = idleColor
        paint.color = if (active) activeColor else idleColor
        invalidate()
    }

    fun setActive(isActive: Boolean) {
        active = isActive
        paint.color = if (isActive) activeColor else idleColor
        if (!isActive) {
            for (i in levels.indices) levels[i] = 0.1f
        }
        invalidate()
    }

    fun pushLevel(rms: Float) {
        val normalized = min(1f, max(0.1f, rms * 5.2f))
        System.arraycopy(levels, 1, levels, 0, barCount - 1)
        levels[barCount - 1] = normalized
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slot = w / barCount
        val barWidth = max(3f, min(slot * 0.52f, h * 0.25f))
        val radius = barWidth / 2f
        val centerY = h / 2f

        for (i in 0 until barCount) {
            val amplitude = if (active) levels[i] else 0.15f
            val barHeight = max(barWidth, amplitude * (h * 0.85f))
            val left = i * slot + (slot - barWidth) / 2f
            val top = centerY - barHeight / 2f
            rect.set(left, top, left + barWidth, top + barHeight)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
