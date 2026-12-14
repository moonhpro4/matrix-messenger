package com.moonlight.matrixmessenger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

import kotlin.math.sin

// The moving white waveform shown inside the orange circle while an audio file plays.
class AudioPulseView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.3f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()
    private var seed = 0
    private var running = false
    private var startedAt = 0L

    fun start(key: String) {
        seed = key.hashCode()
        if (!running) {
            running = true
            startedAt = System.currentTimeMillis()
            postInvalidateOnAnimation()
        }
    }

    fun stop() {
        running = false
        invalidate()
    }

    // A repeatable "random" level between 0 and 1 for sample i at a moment in time.
    private fun level(i: Int, t: Int): Float {
        var h = (seed xor (i * 73856093) xor (t * 19349663)).toLong()
        h = (h * 6364136223846793005L + 1442695040888963407L) ushr 33
        return (h % 1000) / 1000f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cy = h / 2
        val samples = 46
        val step = w / (samples - 1)
        val now = if (running) System.currentTimeMillis() - startedAt else 0L
        val frame = (now / 60).toInt()
        val blend = (now % 60) / 60f
        path.reset()
        for (i in 0 until samples) {
            // Quieter at the edges, louder in the middle, like a voice.
            val edge = sin(Math.PI * i / (samples - 1)).toFloat()
            val a = level(i - frame, 0) * (1 - blend) + level(i - frame - 1, 0) * blend
            val amp = if (running) (0.15f + 0.85f * a) * edge else 0.08f * edge
            val y = cy + (if (i % 2 == 0) -1 else 1) * amp * (h / 2) * 0.95f
            val x = i * step
            if (i == 0) path.moveTo(x, cy) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
        if (running) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        running = false
    }

}
