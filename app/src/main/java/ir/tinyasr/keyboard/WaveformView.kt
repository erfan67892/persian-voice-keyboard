package ir.tinyasr.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight animated level-bar visualizer for active voice recording.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 24
    private val levels = FloatArray(barCount) { 0.08f }
    private var active = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_primary)
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    fun setActive(isActive: Boolean) {
        active = isActive
        paint.color = ContextCompat.getColor(
            context,
            if (isActive) R.color.mic_recording else R.color.bar_idle
        )
        if (!isActive) {
            for (i in levels.indices) levels[i] = 0.08f
        }
        invalidate()
    }

    fun pushLevel(rms: Float) {
        // Amplify conversational speech RMS (~0.01 - 0.25) to fill [0.1, 1.0]
        val normalized = min(1f, max(0.08f, rms * 5.2f))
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
        val barWidth = max(4f, slot * 0.54f)
        val radius = barWidth / 2f
        val centerY = h / 2f

        for (i in 0 until barCount) {
            val amplitude = if (active) levels[i] else 0.12f
            val barHeight = max(barWidth, amplitude * (h * 0.85f))
            val left = i * slot + (slot - barWidth) / 2f
            val top = centerY - barHeight / 2f
            rect.set(left, top, left + barWidth, top + barHeight)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
