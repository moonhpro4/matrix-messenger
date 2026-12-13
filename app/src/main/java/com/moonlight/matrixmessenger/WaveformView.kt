package com.moonlight.matrixmessenger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat

/**
 * WhatsApp-style voice waveform: rounded bars, the played part coloured,
 * a dot at the current position, and tap/drag to seek.
 *
 * In [liveMode] it shows the last bars of a recording as they come in.
 */
class WaveformView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bars: ByteArray = ByteArray(0)
    private val liveLevels = ArrayList<Float>()

    /** 0..1 of the message played so far. */
    var progress: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    var showThumb: Boolean = true
    var liveMode: Boolean = false

    var playedColor = ContextCompat.getColor(context, R.color.wa_wave_played)
    var unplayedColor = ContextCompat.getColor(context, R.color.wa_wave_unplayed)

    /** Called with the new position (0..1) while the person drags or taps. */
    var onSeek: ((Float) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val density = resources.displayMetrics.density

    fun setBars(data: ByteArray) {
        bars = data
        invalidate()
    }

    fun addLiveLevel(level: Float) {
        liveLevels.add(level)
        if (liveLevels.size > 400) liveLevels.subList(0, liveLevels.size - 400).clear()
        invalidate()
    }

    fun clearLive() {
        liveLevels.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val barW = 2.5f * density
        val gap = 2f * density
        val h = height.toFloat()
        val minH = 3f * density
        val count = ((width + gap) / (barW + gap)).toInt().coerceAtLeast(1)

        val levels: FloatArray = if (liveMode) {
            // Newest on the right, scrolling left as the recording grows.
            FloatArray(count) { i ->
                val idx = liveLevels.size - count + i
                if (idx >= 0) Math.sqrt(liveLevels[idx].toDouble()).toFloat() else 0f
            }
        } else {
            val src = if (bars.isEmpty()) ByteArray(MessageContent.WAVEFORM_BARS) { 30 } else bars
            FloatArray(count) { i ->
                val v = src[(i * src.size / count).coerceAtMost(src.size - 1)].toInt() and 0xFF
                v / 255f
            }
        }

        val playedUpTo = progress * count
        for (i in 0 until count) {
            val bh = maxOf(minH, levels[i] * h)
            val x = i * (barW + gap)
            rect.set(x, (h - bh) / 2, x + barW, (h + bh) / 2)
            paint.color = if (!liveMode && i < playedUpTo) playedColor else unplayedColor
            canvas.drawRoundRect(rect, barW / 2, barW / 2, paint)
        }

        if (showThumb && !liveMode) {
            val cx = (progress * (width - 12 * density)) + 6 * density
            paint.color = playedColor
            canvas.drawCircle(cx, h / 2, 6 * density, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val seek = onSeek ?: return super.onTouchEvent(event)
        if (liveMode) return false
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                progress = (event.x / width).coerceIn(0f, 1f)
                return true
            }
            MotionEvent.ACTION_UP -> {
                progress = (event.x / width).coerceIn(0f, 1f)
                seek(progress)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
