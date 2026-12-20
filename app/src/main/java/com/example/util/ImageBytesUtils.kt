package com.example.util

/**
 * Pure-Kotlin helpers for inspecting image byte payloads and extracting embedded PNG icons
 * from multi-frame `.ico` containers (which Android's BitmapFactory sometimes fails to decode).
 */
object ImageBytesUtils {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val PNG_IEND_TRAILER = byteArrayOf(
        0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
    )

    /**
     * Checks whether [bytes] starts with a known raster image magic header
     * (PNG, JPEG, GIF, WebP, BMP, or ICO).
     */
    fun looksLikeRasterImage(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        // PNG
        if (startsWith(bytes, PNG_SIGNATURE)) return true
        // JPEG
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return true
        // GIF
        if (bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()) return true
        // BMP
        if (bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) return true
        // WebP (RIFF....WEBP)
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return true
        // ICO (00 00 01 00)
        if (bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x01.toByte() && bytes[3] == 0x00.toByte()
        ) return true
        return false
    }

    /**
     * If [bytes] is an ICO container containing one or more embedded PNG frames,
     * extracts and returns the largest PNG frame. Returns null otherwise.
     */
    fun extractLargestPngFromIco(bytes: ByteArray): ByteArray? {
        if (bytes.size < 22) return null
        val isIco = bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x01.toByte() && bytes[3] == 0x00.toByte()
        if (!isIco) return null

        val count = readUInt16LE(bytes, 4)
        if (count <= 0 || count > 64) return null

        var bestPng: ByteArray? = null
        var bestArea = -1

        for (i in 0 until count) {
            val entryOffset = 6 + i * 16
            if (entryOffset + 16 > bytes.size) break

            val rawWidth = bytes[entryOffset].toInt() and 0xFF
            val rawHeight = bytes[entryOffset + 1].toInt() and 0xFF
            val width = if (rawWidth == 0) 256 else rawWidth
            val height = if (rawHeight == 0) 256 else rawHeight
            val size = readInt32LE(bytes, entryOffset + 8)
            val offset = readInt32LE(bytes, entryOffset + 12)

            if (size <= 0 || offset < 0 || offset + size > bytes.size) continue
            if (startsWith(bytes, PNG_SIGNATURE, offset)) {
                val area = width * height
                if (area > bestArea) {
                    bestArea = area
                    bestPng = bytes.copyOfRange(offset, offset + size)
                }
            }
        }

        if (bestPng != null) return bestPng

        // Fallback scan for an embedded PNG signature if directory sizes were malformed
        val start = indexOf(bytes, PNG_SIGNATURE, 6)
        if (start >= 0) {
            val end = indexOf(bytes, PNG_IEND_TRAILER, start + PNG_SIGNATURE.size)
            if (end > start) {
                return bytes.copyOfRange(start, end + PNG_IEND_TRAILER.size)
            }
        }
        return null
    }

    private fun startsWith(haystack: ByteArray, prefix: ByteArray, offset: Int = 0): Boolean {
        if (offset < 0 || offset + prefix.size > haystack.size) return false
        for (i in prefix.indices) {
            if (haystack[offset + i] != prefix[i]) return false
        }
        return true
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        val maxStart = haystack.size - needle.size
        for (i in fromIndex..maxStart) {
            if (startsWith(haystack, needle, i)) return i
        }
        return -1
    }

    private fun readUInt16LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readInt32LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }
}
