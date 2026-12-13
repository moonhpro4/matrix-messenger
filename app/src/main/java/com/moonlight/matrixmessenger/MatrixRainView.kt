package com.moonlight.matrixmessenger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.random.Random

/** Falling green characters behind the welcome screen. */
class MatrixRainView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val glyphs = "アイウエオカキクケコサシスセソタチツテトナニヌネノ0123456789MATRIX@.".toCharArray()
    private val density = resources.displayMetrics.density
    private val textSize = 16 * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        this.textSize = this@MatrixRainView.textSize
    }

    private var drops = FloatArray(0)
    private var speeds = FloatArray(0)
    private var trail = Array(0) { CharArray(0) }
    private val trailLength = 14
    private var lastFrame = 0L

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val columns = (w / textSize).toInt() + 1
        drops = FloatArray(columns) { -Random.nextFloat() * h }
        speeds = FloatArray(columns) { (90 + Random.nextFloat() * 220) * density }
        trail = Array(columns) { CharArray(trailLength) { glyphs.random() } }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.nanoTime()
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(0.05f)
        lastFrame = now

        for (c in drops.indices) {
            drops[c] += speeds[c] * dt
            if (drops[c] - trailLength * textSize > height) {
                drops[c] = -Random.nextFloat() * height * 0.5f
                speeds[c] = (90 + Random.nextFloat() * 220) * density
            }
            if (Random.nextInt(12) == 0) trail[c][Random.nextInt(trailLength)] = glyphs.random()
            val x = c * textSize
            for (i in 0 until trailLength) {
                val y = drops[c] - i * textSize
                if (y < -textSize || y > height + textSize) continue
                val fade = 1f - i.toFloat() / trailLength
                paint.color = if (i == 0) Color.argb(235, 200, 255, 210)
                else Color.argb((fade * 170).toInt(), 37, 211, 102)
                canvas.drawText(trail[c][i].toString(), x, y, paint)
            }
        }
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        lastFrame = 0L
    }
}
