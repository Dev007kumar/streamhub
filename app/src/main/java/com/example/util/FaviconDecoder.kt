package com.example.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import kotlin.math.abs

object FaviconDecoder {

    private val bitmapCache = object : LruCache<Int, Bitmap>(32) {}

    private val avatarColors = intArrayOf(
        Color.parseColor("#0EA5E9"),
        Color.parseColor("#6366F1"),
        Color.parseColor("#8B5CF6"),
        Color.parseColor("#06B6D4"),
        Color.parseColor("#10B981"),
        Color.parseColor("#F59E0B"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#3B82F6")
    )

    fun decode(bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        val key = bytes.contentHashCode()
        bitmapCache.get(key)?.let { cached ->
            if (!cached.isRecycled) return cached
        }
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = 192
            var sampleSize = 1
            while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.also { bmp ->
                bitmapCache.put(key, bmp)
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun bindFaviconOrInitial(
        imageView: ImageView,
        fallbackBadge: TextView,
        bytes: ByteArray?,
        siteName: String,
        url: String
    ) {
        val bitmap = decode(bytes)
        if (bitmap != null) {
            imageView.setImageBitmap(bitmap)
            imageView.isVisible = true
            fallbackBadge.isVisible = false
        } else {
            imageView.setImageDrawable(null)
            imageView.isVisible = false
            fallbackBadge.isVisible = true
            fallbackBadge.text = initialFor(siteName, url)
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * imageView.resources.displayMetrics.density
                setColor(colorFor(url))
            }
            fallbackBadge.background = bg
        }
    }

    /**
     * Produces a crisp bitmap drawable suitable for BottomNavigationView menu icons
     * (either the decoded favicon or a rounded colored initial badge).
     */
    fun createNavIconDrawable(
        context: Context,
        bytes: ByteArray?,
        siteName: String,
        url: String,
        sizeDp: Int = 24
    ): Drawable {
        val sizePx = (sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(24)
        val decoded = decode(bytes)
        val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val radius = sizePx * 0.24f
        val rect = RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat())

        if (decoded != null) {
            val scaled = Bitmap.createScaledBitmap(decoded, sizePx, sizePx, true)
            val clipPath = android.graphics.Path().apply {
                addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawBitmap(scaled, 0f, 0f, null)
            canvas.restore()
            if (scaled !== decoded) scaled.recycle()
        } else {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = colorFor(url)
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(rect, radius, radius, bgPaint)

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = sizePx * 0.56f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val fm = textPaint.fontMetrics
            val baseline = sizePx / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(initialFor(siteName, url), sizePx / 2f, baseline, textPaint)
        }
        return BitmapDrawable(context.resources, output)
    }

    private fun initialFor(siteName: String, url: String): String {
        return siteName.trim().firstOrNull()?.uppercaseChar()?.toString()
            ?: UrlUtils.displayHost(url).firstOrNull()?.uppercaseChar()?.toString()
            ?: "S"
    }

    private fun colorFor(url: String): Int = avatarColors[abs(url.hashCode()) % avatarColors.size]
}
