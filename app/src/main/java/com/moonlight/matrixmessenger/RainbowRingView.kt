package com.moonlight.matrixmessenger

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View

// Spinning rainbow ring drawn around the logo on the welcome screen.
class RainbowRingView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val colors = intArrayOf(
        Color.RED, Color.parseColor("#FF9800"), Color.YELLOW, Color.GREEN,
        Color.CYAN, Color.BLUE, Color.parseColor("#9C27B0"), Color.RED
    )
    private val density = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 16 * density
        maskFilter = BlurMaskFilter(14 * density, BlurMaskFilter.Blur.NORMAL)
        alpha = 170
    }
    private val rotate = Matrix()
    private var angle = 0f
    private var lastFrame = 0L

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null) // needed for the blur
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val shader = SweepGradient(w / 2f, h / 2f, colors, null)
        ring.shader = shader
        glow.shader = shader
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.nanoTime()
        if (lastFrame != 0L) angle = (angle + (now - lastFrame) / 1e9f * 120f) % 360f
        lastFrame = now

        rotate.setRotate(angle, width / 2f, height / 2f)
        ring.shader?.setLocalMatrix(rotate)
        glow.shader?.setLocalMatrix(rotate)

        val r = minOf(width, height) / 2f - 18 * density
        canvas.drawCircle(width / 2f, height / 2f, r, glow)
        canvas.drawCircle(width / 2f, height / 2f, r, ring)
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        lastFrame = 0L
    }
}
