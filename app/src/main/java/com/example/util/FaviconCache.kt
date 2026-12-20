package com.example.util

import android.content.Context
import android.util.LruCache
import java.io.File
import java.security.MessageDigest

/**
 * Two-tier favicon cache combining an in-memory byte [LruCache] with a bounded, TTL-aware
 * disk cache under the app's cache directory. Avoids redundant network fetches when scrolling
 * or reopening the Site Manager and Hub lists.
 */
class FaviconCache(
    private val cacheDir: File,
    private val maxMemoryBytes: Int = DEFAULT_MAX_MEMORY_BYTES,
    private val maxDiskBytes: Long = DEFAULT_MAX_DISK_BYTES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val nowMs: () -> Long = System::currentTimeMillis
) {

    private val diskLock = Any()

    private val memoryCache = object : LruCache<String, ByteArray>(maxMemoryBytes.coerceAtLeast(1024)) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }

    init {
        synchronized(diskLock) {
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
        }
    }

    /**
     * Checks only the in-memory L1 tier so callers on the main thread never block on disk I/O.
     */
    fun getMemoryOnly(key: String): ByteArray? = memoryCache.get(key)

    /**
     * Retrieves cached favicon bytes from L1 memory, falling back to L2 disk if present and
     * not expired. Promotes disk hits back into memory and refreshes last-modified for LRU.
     */
    fun get(key: String): ByteArray? {
        memoryCache.get(key)?.let { return it }

        val bytes = synchronized(diskLock) {
            val file = fileForKey(key)
            if (!file.exists() || !file.isFile) return@synchronized null

            val ageMs = nowMs() - file.lastModified()
            if (ageMs > ttlMs) {
                file.delete()
                return@synchronized null
            }

            val payload = runCatching { file.readBytes() }.getOrNull()
            if (payload == null || payload.isEmpty() || !ImageBytesUtils.looksLikeRasterImage(payload)) {
                file.delete()
                return@synchronized null
            }
            runCatching { file.setLastModified(nowMs()) }
            payload
        } ?: return null

        memoryCache.put(key, bytes)
        return bytes
    }

    /**
     * Stores validated raster image bytes in both memory and disk tiers, writing atomically
     * via a temp file and enforcing the disk byte budget via oldest-first eviction.
     */
    fun put(key: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > maxDiskBytes || !ImageBytesUtils.looksLikeRasterImage(bytes)) {
            return
        }
        memoryCache.put(key, bytes)

        synchronized(diskLock) {
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val target = fileForKey(key)
            val temp = File(cacheDir, "${target.name}.${Thread.currentThread().id}.tmp")
            val written = runCatching {
                temp.writeBytes(bytes)
                if (target.exists()) {
                    target.delete()
                }
                val moved = temp.renameTo(target)
                if (!moved) {
                    // Fallback copy when rename across edge filesystems fails
                    target.writeBytes(bytes)
                    temp.delete()
                }
                target.setLastModified(nowMs())
                true
            }.getOrElse {
                runCatching { temp.delete() }
                false
            }
            if (written) {
                evictIfNeededLocked()
            }
        }
    }

    /**
     * Removes a single key from both memory and disk tiers.
     */
    fun remove(key: String) {
        memoryCache.remove(key)
        synchronized(diskLock) {
            runCatching { fileForKey(key).delete() }
        }
    }

    /**
     * Removes cached favicon entries associated with [siteUrl] and optional [faviconUrl].
     */
    fun invalidateSite(siteUrl: String, faviconUrl: String? = null) {
        remove(siteKey(siteUrl))
        val resolved = UrlUtils.resolveIconUrl(siteUrl, faviconUrl)
        if (resolved != null && !resolved.startsWith("data:", ignoreCase = true)) {
            remove(iconUrlKey(resolved))
        }
        if (!faviconUrl.isNullOrBlank() && !faviconUrl.startsWith("data:", ignoreCase = true)) {
            remove(iconUrlKey(faviconUrl))
        }
    }

    /**
     * Clears all entries from both memory and disk caches.
     */
    fun clear() {
        memoryCache.evictAll()
        synchronized(diskLock) {
            cacheDir.listFiles()?.forEach { file ->
                runCatching { file.delete() }
            }
        }
    }

    /**
     * Returns the current disk usage in bytes across cached favicon files.
     */
    fun diskSizeBytes(): Long = synchronized(diskLock) {
        cacheDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.sumOf { it.length() }
            ?: 0L
    }

    private fun evictIfNeededLocked() {
        val files = cacheDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.toMutableList()
            ?: return

        val now = nowMs()
        // First purge expired files
        val iterator = files.iterator()
        while (iterator.hasNext()) {
            val file = iterator.next()
            if (now - file.lastModified() > ttlMs) {
                runCatching { file.delete() }
                iterator.remove()
            }
        }

        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= maxDiskBytes) return

        val targetBytes = (maxDiskBytes * EVICT_TARGET_RATIO).toLong()
        files.sortBy { it.lastModified() }
        for (file in files) {
            if (totalBytes <= targetBytes) break
            val length = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                totalBytes -= length
            }
        }
    }

    private fun fileForKey(key: String): File = File(cacheDir, "${sha256Hex(key)}.img")

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    companion object {
        private const val CACHE_DIR_NAME = "favicons"
        private const val DEFAULT_MAX_MEMORY_BYTES = 4 * 1024 * 1024 // 4 MB
        private const val DEFAULT_MAX_DISK_BYTES = 16L * 1024 * 1024 // 16 MB
        private const val DEFAULT_TTL_MS = 7L * 24 * 60 * 60 * 1000 // 7 days
        private const val EVICT_TARGET_RATIO = 0.80

        fun create(context: Context): FaviconCache {
            return FaviconCache(File(context.cacheDir, CACHE_DIR_NAME))
        }

        fun siteKey(siteUrl: String): String = "site:${UrlUtils.canonicalKey(siteUrl)}"

        fun iconUrlKey(iconUrl: String): String = "icon:${iconUrl.trim()}"
    }
}
