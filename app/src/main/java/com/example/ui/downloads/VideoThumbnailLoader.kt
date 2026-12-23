package com.example.ui.downloads

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import androidx.core.view.isVisible
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Lightweight, memory-cached thumbnail loader for the Detected Videos collection panel.
 * Gracefully falls back to the category icon placeholder if a thumbnail cannot be loaded.
 */
object VideoThumbnailLoader {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile
    private var client: OkHttpClient? = null

    fun configure(okHttpClient: OkHttpClient) {
        client = okHttpClient
    }

    fun load(url: String?, imageView: ImageView, fallbackIcon: ImageView) {
        val clean = url?.trim().orEmpty()
        imageView.tag = clean
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) {
            imageView.setImageDrawable(null)
            imageView.isVisible = false
            fallbackIcon.isVisible = true
            return
        }

        cache.get(clean)?.let { cached ->
            imageView.setImageBitmap(cached)
            imageView.isVisible = true
            fallbackIcon.isVisible = false
            return
        }

        imageView.setImageDrawable(null)
        imageView.isVisible = false
        fallbackIcon.isVisible = true

        val http = client ?: return
        scope.launch {
            val bitmap = runCatching {
                val req = Request.Builder().url(clean).get().build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 320 || bounds.outHeight / sample > 240) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                }
            }.getOrNull()

            if (bitmap != null) {
                cache.put(clean, bitmap)
                withContext(Dispatchers.Main) {
                    if (imageView.tag == clean) {
                        imageView.setImageBitmap(bitmap)
                        imageView.isVisible = true
                        fallbackIcon.isVisible = false
                    }
                }
            }
        }
    }
}
