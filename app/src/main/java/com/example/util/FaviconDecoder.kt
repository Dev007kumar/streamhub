package com.example.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.Base64
import android.util.LruCache
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

object FaviconDecoder {

    private const val MAX_DECODED_DIM = 256
    private const val MAX_BITMAP_CACHE_BYTES = 8 * 1024 * 1024 // 8 MB
    private const val MAX_DOWNLOAD_BYTES = 512 * 1024
    private const val FAILURE_COOLDOWN_MS = 60_000L

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    private class PendingTarget(
        val imageViewRef: WeakReference<ImageView>,
        val fallbackBadgeRef: WeakReference<TextView>,
        val requestTag: String
    )

    private val bitmapCache = object : LruCache<String, Bitmap>(MAX_BITMAP_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(1)
    }
    private val failedUrlTimestamps = ConcurrentHashMap<String, Long>()
    private val inFlightTargets = ConcurrentHashMap<String, CopyOnWriteArrayList<PendingTarget>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var httpClient: OkHttpClient? = null

    @Volatile
    private var faviconCache: FaviconCache? = null

    fun configure(client: OkHttpClient, cache: FaviconCache? = null) {
        httpClient = client
        if (cache != null) {
            faviconCache = cache
        }
    }

    /**
     * Evicts memory and disk cache entries for [siteUrl] and optional [faviconUrl], and clears
     * any negative failure cooldown so the next load fetches fresh bytes from the network.
     */
    fun invalidate(siteUrl: String, faviconUrl: String? = null) {
        val siteCacheKey = "url:${UrlUtils.canonicalKey(siteUrl)}"
        bitmapCache.remove(siteCacheKey)
        failedUrlTimestamps.remove(siteCacheKey)
        val resolved = UrlUtils.resolveIconUrl(siteUrl, faviconUrl)
        if (resolved != null && !resolved.startsWith("data:", ignoreCase = true)) {
            bitmapCache.remove("icon:$resolved")
        }
        if (!faviconUrl.isNullOrBlank() && !faviconUrl.startsWith("data:", ignoreCase = true)) {
            bitmapCache.remove("icon:$faviconUrl")
        }
        faviconCache?.invalidateSite(siteUrl, faviconUrl)
    }

    /**
     * Clears all in-memory bitmaps, negative cooldowns, and disk-cached favicons.
     */
    fun clearAllCache() {
        bitmapCache.evictAll()
        failedUrlTimestamps.clear()
        faviconCache?.clear()
    }

    fun decode(bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        val key = "bytes:${bytes.size}:${bytes.contentHashCode()}"
        bitmapCache.get(key)?.let { cached ->
            if (!cached.isRecycled) return cached
        }
        val decoded = decodeRaw(bytes)
            ?: ImageBytesUtils.extractLargestPngFromIco(bytes)?.let { decodeRaw(it) }
        if (decoded != null) {
            bitmapCache.put(key, decoded)
        }
        return decoded
    }

    private fun decodeDataUri(dataUri: String?): ByteArray? {
        if (dataUri.isNullOrBlank() || !dataUri.startsWith("data:image/", ignoreCase = true)) {
            return null
        }
        return try {
            val comma = dataUri.indexOf(',')
            if (comma < 0) return null
            val header = dataUri.substring(0, comma).lowercase()
            if (!header.contains(";base64") || header.contains("svg")) return null
            Base64.decode(dataUri.substring(comma + 1), Base64.DEFAULT).takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeRaw(bytes: ByteArray): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth < 2 || bounds.outHeight < 2) return null
            var sampleSize = 1
            while (bounds.outWidth / sampleSize > MAX_DECODED_DIM || bounds.outHeight / sampleSize > MAX_DECODED_DIM) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Binds a site favicon into [imageView] with immediate fallback to a colored initial badge in
     * [fallbackBadge]. Checks:
     * 1) Decoded [bytes] (including `.ico` embedded PNG extraction)
     * 2) Inline `data:image/...;base64,...` [faviconUrl]
     * 3) In-memory URL cache
     * 4) Async download across properly resolved fallback URLs (`faviconUrl` →
     *    `/apple-touch-icon.png` → `/favicon.ico` → Google S2 → DuckDuckGo), guarded by view tag
     *    so recycled ViewHolders never flash stale icons.
     */
    fun bindFaviconOrInitial(
        imageView: ImageView,
        fallbackBadge: TextView,
        bytes: ByteArray?,
        siteName: String,
        url: String,
        faviconUrl: String? = null,
        onBytesResolved: ((ByteArray) -> Unit)? = null,
        onFaviconResolved: ((resolvedUrl: String?, bytes: ByteArray) -> Unit)? = null
    ) {
        val siteCacheKey = "url:${UrlUtils.canonicalKey(url)}"
        val diskSiteKey = FaviconCache.siteKey(url)
        val requestTag = "$siteCacheKey|${faviconUrl.orEmpty()}"
        imageView.tag = requestTag

        // 1. Raw persisted bytes from Room
        val fromBytes = decode(bytes)
        if (fromBytes != null && bytes != null) {
            bitmapCache.put(siteCacheKey, fromBytes)
            warmDiskCacheAsync(diskSiteKey, bytes)
            showBitmap(imageView, fallbackBadge, fromBytes)
            return
        }

        // 2. Inline data:image URI in faviconUrl
        val resolvedIconUrl = UrlUtils.resolveIconUrl(url, faviconUrl)
        if (resolvedIconUrl != null && resolvedIconUrl.startsWith("data:image/", ignoreCase = true)) {
            val inlineBytes = decodeDataUri(resolvedIconUrl)
            val inlineBitmap = decode(inlineBytes)
            if (inlineBitmap != null && inlineBytes != null) {
                bitmapCache.put(siteCacheKey, inlineBitmap)
                warmDiskCacheAsync(diskSiteKey, inlineBytes)
                showBitmap(imageView, fallbackBadge, inlineBitmap)
                onFaviconResolved?.invoke(null, inlineBytes)
                onBytesResolved?.invoke(inlineBytes)
                return
            }
        }

        // 3. Cached decoded bitmap in memory
        bitmapCache.get(siteCacheKey)?.let { cached ->
            if (!cached.isRecycled) {
                showBitmap(imageView, fallbackBadge, cached)
                return
            }
        }
        if (resolvedIconUrl != null) {
            bitmapCache.get("icon:$resolvedIconUrl")?.let { cached ->
                if (!cached.isRecycled) {
                    bitmapCache.put(siteCacheKey, cached)
                    showBitmap(imageView, fallbackBadge, cached)
                    return
                }
            }
        }

        // 4. Cached raw bytes in FaviconCache L1 memory (zero disk I/O, zero network)
        val cache = faviconCache
        if (cache != null) {
            val memBytes = cache.getMemoryOnly(diskSiteKey)
                ?: resolvedIconUrl?.let { cache.getMemoryOnly(FaviconCache.iconUrlKey(it)) }
            val memBitmap = decode(memBytes)
            if (memBitmap != null && memBytes != null) {
                bitmapCache.put(siteCacheKey, memBitmap)
                if (resolvedIconUrl != null) {
                    bitmapCache.put("icon:$resolvedIconUrl", memBitmap)
                }
                showBitmap(imageView, fallbackBadge, memBitmap)
                onFaviconResolved?.invoke(resolvedIconUrl, memBytes)
                onBytesResolved?.invoke(memBytes)
                return
            }
        }

        // 5. Immediately render colored initial badge while async disk-cache / network lookup runs
        showFallbackBadge(imageView, fallbackBadge, siteName, url)

        val candidates = UrlUtils.faviconFallbackUrls(url, faviconUrl)
        val client = httpClient
        if (client == null && cache == null) return

        val lastFail = failedUrlTimestamps[siteCacheKey]
        val skipNetwork = client == null ||
            (lastFail != null && System.currentTimeMillis() - lastFail < FAILURE_COOLDOWN_MS)
        if (skipNetwork && cache == null) return

        val target = PendingTarget(
            imageViewRef = WeakReference(imageView),
            fallbackBadgeRef = WeakReference(fallbackBadge),
            requestTag = requestTag
        )
        val existingQueue = inFlightTargets[siteCacheKey]
        if (existingQueue != null) {
            existingQueue.add(target)
            return
        }
        val newQueue = CopyOnWriteArrayList<PendingTarget>().apply { add(target) }
        val raceWinner = inFlightTargets.putIfAbsent(siteCacheKey, newQueue)
        if (raceWinner != null) {
            raceWinner.add(target)
            return
        }

        scope.launch {
            try {
                // 5a. Check disk cache before making any network request
                val diskHit = readFromDiskCache(cache, diskSiteKey, candidates, url)
                val resolvedResult = diskHit ?: if (!skipNetwork && client != null) {
                    fetchFirstValidBitmap(client, candidates, refererUrl = url)?.also { (matchedUrl, _, pngBytes) ->
                        val storedUrl = matchedUrl
                            .takeUnless { it.startsWith("data:", ignoreCase = true) }
                            ?.let { UrlUtils.resolveIconUrl(url, it) ?: it }
                        cache?.put(diskSiteKey, pngBytes)
                        if (!matchedUrl.startsWith("data:", ignoreCase = true)) {
                            cache?.put(FaviconCache.iconUrlKey(matchedUrl), pngBytes)
                        }
                        if (storedUrl != null && storedUrl != matchedUrl) {
                            cache?.put(FaviconCache.iconUrlKey(storedUrl), pngBytes)
                        }
                    }
                } else {
                    null
                }

                if (resolvedResult != null) {
                    val (matchedUrl, bitmap, pngBytes) = resolvedResult
                    val storedUrl = matchedUrl
                        .takeUnless { it.startsWith("data:", ignoreCase = true) }
                        ?.let { UrlUtils.resolveIconUrl(url, it) ?: it }
                    bitmapCache.put(siteCacheKey, bitmap)
                    if (matchedUrl.isNotEmpty()) {
                        bitmapCache.put("icon:$matchedUrl", bitmap)
                    }
                    if (storedUrl != null) {
                        bitmapCache.put("icon:$storedUrl", bitmap)
                    }
                    failedUrlTimestamps.remove(siteCacheKey)
                    onFaviconResolved?.invoke(storedUrl, pngBytes)
                    onBytesResolved?.invoke(pngBytes)

                    val targetsToNotify = inFlightTargets.remove(siteCacheKey).orEmpty()
                    withContext(Dispatchers.Main) {
                        if (!bitmap.isRecycled) {
                            targetsToNotify.forEach { pending ->
                                val iv = pending.imageViewRef.get()
                                val badge = pending.fallbackBadgeRef.get()
                                if (iv != null && badge != null && iv.tag == pending.requestTag) {
                                    showBitmap(iv, badge, bitmap)
                                }
                            }
                        }
                    }
                } else {
                    if (!skipNetwork) {
                        failedUrlTimestamps[siteCacheKey] = System.currentTimeMillis()
                    }
                    inFlightTargets.remove(siteCacheKey)
                }
            } finally {
                inFlightTargets.remove(siteCacheKey)
            }
        }
    }

    private fun readFromDiskCache(
        cache: FaviconCache?,
        diskSiteKey: String,
        candidates: List<String>,
        siteUrl: String
    ): Triple<String, Bitmap, ByteArray>? {
        if (cache == null) return null
        val siteBytes = cache.get(diskSiteKey)
        if (siteBytes != null) {
            val bmp = decode(siteBytes)
            if (bmp != null) {
                val bestUrl = candidates.firstOrNull { !it.startsWith("data:", ignoreCase = true) }
                    ?.let { UrlUtils.resolveIconUrl(siteUrl, it) ?: it }
                    .orEmpty()
                return Triple(bestUrl, bmp, siteBytes)
            } else {
                cache.remove(diskSiteKey)
            }
        }

        for (candidate in candidates) {
            if (candidate.startsWith("data:", ignoreCase = true)) continue
            val key = FaviconCache.iconUrlKey(candidate)
            val cachedBytes = cache.get(key) ?: continue
            val bmp = decode(cachedBytes)
            if (bmp != null) {
                cache.put(diskSiteKey, cachedBytes)
                return Triple(candidate, bmp, cachedBytes)
            } else {
                cache.remove(key)
            }
        }
        return null
    }

    private fun warmDiskCacheAsync(diskSiteKey: String, bytes: ByteArray) {
        val cache = faviconCache ?: return
        if (cache.getMemoryOnly(diskSiteKey) != null) return
        scope.launch {
            cache.put(diskSiteKey, bytes)
        }
    }

    /**
     * Produces a crisp bitmap drawable suitable for BottomNavigationView / tab menu icons.
     * Checks persisted [bytes], cached [faviconUrl], and uses aspect-preserving center-crop
     * so non-square posters/icons never stretch or distort.
     */
    fun createNavIconDrawable(
        context: Context,
        bytes: ByteArray?,
        siteName: String,
        url: String,
        sizeDp: Int = 24,
        faviconUrl: String? = null
    ): Drawable {
        val sizePx = (sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(24)
        val siteCacheKey = "url:${UrlUtils.canonicalKey(url)}"
        val resolvedIconUrl = UrlUtils.resolveIconUrl(url, faviconUrl)
        val cache = faviconCache
        val decoded = decode(bytes)
            ?: decode(decodeDataUri(resolvedIconUrl))
            ?: bitmapCache.get(siteCacheKey)?.takeUnless { it.isRecycled }
            ?: resolvedIconUrl?.let { bitmapCache.get("icon:$it")?.takeUnless { bmp -> bmp.isRecycled } }
            ?: cache?.let { c ->
                decode(c.getMemoryOnly(FaviconCache.siteKey(url)))
                    ?: resolvedIconUrl?.let { decode(c.getMemoryOnly(FaviconCache.iconUrlKey(it))) }
            }

        val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val radius = sizePx * 0.24f
        val rect = RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat())

        if (decoded != null && decoded.width > 0 && decoded.height > 0) {
            val clipPath = Path().apply {
                addRoundRect(rect, radius, radius, Path.Direction.CW)
            }
            val srcRect = centerCropSrcRect(decoded.width, decoded.height)
            val dstRect = Rect(0, 0, sizePx, sizePx)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawBitmap(decoded, srcRect, dstRect, paint)
            canvas.restore()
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

    private fun fetchFirstValidBitmap(
        client: OkHttpClient,
        candidates: List<String>,
        refererUrl: String
    ): Triple<String, Bitmap, ByteArray>? {
        for (candidate in candidates) {
            if (candidate.startsWith("data:image/", ignoreCase = true)) {
                val raw = decodeDataUri(candidate) ?: continue
                val bmp = decode(raw) ?: continue
                return Triple(candidate, bmp, raw)
            }
            val rawBytes = downloadBytes(client, candidate, refererUrl) ?: continue
            val candidatePayload = if (decodeRaw(rawBytes) != null) {
                rawBytes
            } else {
                ImageBytesUtils.extractLargestPngFromIco(rawBytes) ?: continue
            }
            val bitmap = decodeRaw(candidatePayload) ?: continue
            val normalizedBytes = normalizeToPngIfNeeded(candidatePayload, bitmap)
            return Triple(candidate, bitmap, normalizedBytes)
        }
        return null
    }

    private fun downloadBytes(client: OkHttpClient, url: String, refererUrl: String): ByteArray? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", refererUrl)
                .header("Accept", "image/png,image/webp,image/jpeg,image/x-icon,image/*;q=0.8,*/*;q=0.5")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val contentType = response.body?.contentType()?.type.orEmpty().lowercase()
                val subtype = response.body?.contentType()?.subtype.orEmpty().lowercase()
                if (contentType == "text" || subtype.contains("svg") || subtype.contains("html") || subtype.contains("json")) {
                    return null
                }
                val bytes = response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(8 * 1024)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_DOWNLOAD_BYTES) return null
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
                bytes?.takeIf { it.isNotEmpty() && ImageBytesUtils.looksLikeRasterImage(it) }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeToPngIfNeeded(raw: ByteArray, bitmap: Bitmap): ByteArray {
        if (raw.size <= 160 * 1024 && bitmap.width <= MAX_DECODED_DIM && bitmap.height <= MAX_DECODED_DIM) {
            return raw
        }
        return try {
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                out.toByteArray().takeIf { it.isNotEmpty() } ?: raw
            }
        } catch (_: Throwable) {
            raw
        }
    }

    private fun showBitmap(imageView: ImageView, fallbackBadge: TextView, bitmap: Bitmap) {
        imageView.setImageBitmap(bitmap)
        imageView.isVisible = true
        fallbackBadge.isVisible = false
    }

    private fun showFallbackBadge(
        imageView: ImageView,
        fallbackBadge: TextView,
        siteName: String,
        url: String
    ) {
        imageView.setImageDrawable(null)
        imageView.isVisible = false
        fallbackBadge.isVisible = true
        fallbackBadge.text = initialFor(siteName, url)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * imageView.resources.displayMetrics.density
            setColor(colorFor(url))
        }
        fallbackBadge.background = bg
    }

    private fun centerCropSrcRect(width: Int, height: Int): Rect {
        return if (width > height) {
            val left = (width - height) / 2
            Rect(left, 0, left + height, height)
        } else if (height > width) {
            val top = (height - width) / 2
            Rect(0, top, width, top + width)
        } else {
            Rect(0, 0, width, height)
        }
    }

    private fun initialFor(siteName: String, url: String): String {
        return siteName.trim().firstOrNull()?.uppercaseChar()?.toString()
            ?: UrlUtils.displayHost(url).firstOrNull()?.uppercaseChar()?.toString()
            ?: "S"
    }

    private fun colorFor(url: String): Int = avatarColors[abs(url.hashCode()) % avatarColors.size]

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
}
