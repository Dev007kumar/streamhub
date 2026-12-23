package com.example.ui.downloads

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.example.R
import com.example.downloader.model.DownloadChunk

/**
 * Compact multi-segment progress bar displaying real parallel byte-range progress per chunk,
 * inspired by IDM/1DM thread visualizers.
 */
class ChunkProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var chunks: List<DownloadChunk> = emptyList()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.surface_elevated)
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_cyan)
    }
    private val donePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.status_success)
    }
    private val rect = RectF()

    fun submitChunks(newChunks: List<DownloadChunk>) {
        chunks = newChunks
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || chunks.isEmpty()) return

        val gap = resources.displayMetrics.density * 2f
        val radius = h * 0.5f
        val segWidth = ((w - gap * (chunks.size - 1)) / chunks.size).coerceAtLeast(2f)

        chunks.forEachIndexed { idx, chunk ->
            val left = idx * (segWidth + gap)
            val right = (left + segWidth).coerceAtMost(w)
            rect.set(left, 0f, right, h)
            canvas.drawRoundRect(rect, radius, radius, trackPaint)

            val frac = chunk.progressFraction
            if (frac > 0f) {
                rect.set(left, 0f, left + (right - left) * frac, h)
                canvas.drawRoundRect(rect, radius, radius, if (chunk.completed) donePaint else activePaint)
            }
        }
    }
}
