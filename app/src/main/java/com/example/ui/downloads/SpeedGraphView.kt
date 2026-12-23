package com.example.ui.downloads

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.example.R
import com.example.downloader.model.SpeedSample
import com.example.downloader.util.DownloadFormatters

/**
 * Smooth gradient-filled real-time download speed graph rendered strictly from actual
 * byte-rate samples measured by [com.example.downloader.analytics.DownloadAnalytics].
 */
class SpeedGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var samples: List<SpeedSample> = emptyList()

    private val brandCyan = ContextCompat.getColor(context, R.color.brand_cyan)
    private val strokeSubtle = ContextCompat.getColor(context, R.color.divider_subtle)
    private val textMuted = ContextCompat.getColor(context, R.color.text_muted)

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = brandCyan
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = strokeSubtle
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textMuted
        textSize = sp(9.5f)
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = brandCyan
        style = Paint.Style.FILL
    }

    private val linePath = Path()
    private val fillPath = Path()

    fun submitSamples(newSamples: List<SpeedSample>) {
        samples = newSamples
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0) {
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                (brandCyan and 0x00FFFFFF) or 0x4D000000,
                (brandCyan and 0x00FFFFFF) or 0x03000000,
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val topPad = dp(10f)
        val bottomPad = dp(6f)
        val chartH = (h - topPad - bottomPad).coerceAtLeast(1f)

        // Draw subtle horizontal grid lines
        for (i in 0..2) {
            val y = topPad + (chartH * i / 2f)
            canvas.drawLine(0f, y, w, y, gridPaint)
        }

        val maxVal = samples.maxOfOrNull { it.bytesPerSec }?.coerceAtLeast(16 * 1024L) ?: (64 * 1024L)
        canvas.drawText(DownloadFormatters.formatSpeed(maxVal), dp(4f), topPad + dp(9f), labelPaint)

        if (samples.size < 2) {
            val baseY = topPad + chartH
            canvas.drawLine(0f, baseY, w, baseY, linePaint)
            return
        }

        linePath.reset()
        fillPath.reset()

        val count = samples.size
        val stepX = w / (count - 1).coerceAtLeast(1)

        var lastX = 0f
        var lastY = topPad + chartH
        for (i in 0 until count) {
            val x = i * stepX
            val ratio = (samples[i].bytesPerSec.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
            val y = topPad + chartH * (1f - ratio)
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, topPad + chartH)
                fillPath.lineTo(x, y)
            } else {
                val midX = (lastX + x) * 0.5f
                linePath.cubicTo(midX, lastY, midX, y, x, y)
                fillPath.cubicTo(midX, lastY, midX, y, x, y)
            }
            lastX = x
            lastY = y
        }

        fillPath.lineTo(lastX, topPad + chartH)
        fillPath.close()

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
        canvas.drawCircle(lastX, lastY, dp(3.5f), dotPaint)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity
}
