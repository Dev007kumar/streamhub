package com.example

import com.example.util.ImageBytesUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ImageBytesUtilsTest {

    private val pngHeader = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val pngTrailer = byteArrayOf(
        0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
    )

    @Test
    fun looksLikeRasterImage_detectsValidHeadersAndRejectsHtml() {
        assertTrue(ImageBytesUtils.looksLikeRasterImage(pngHeader + byteArrayOf(1, 2, 3, 4)))
        assertTrue(ImageBytesUtils.looksLikeRasterImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertTrue(ImageBytesUtils.looksLikeRasterImage("RIFF0000WEBP".toByteArray()))
        assertFalse(ImageBytesUtils.looksLikeRasterImage("<!DOCTYPE html>".toByteArray()))
        assertFalse(ImageBytesUtils.looksLikeRasterImage("{\"error\":true}".toByteArray()))
    }

    @Test
    fun extractLargestPngFromIco_picksLargestEmbeddedPngFrame() {
        val smallPng = pngHeader + byteArrayOf(1, 2) + pngTrailer
        val largePng = pngHeader + byteArrayOf(3, 4, 5, 6) + pngTrailer

        val headerSize = 6 + 2 * 16
        val smallOffset = headerSize
        val largeOffset = headerSize + smallPng.size

        val out = ByteArrayOutputStream()
        // ICONDIR
        out.write(byteArrayOf(0, 0, 1, 0, 2, 0))
        // Entry 1: 16x16
        out.write(byteArrayOf(16, 16, 0, 0, 1, 0, 32, 0))
        out.write(intLE(smallPng.size))
        out.write(intLE(smallOffset))
        // Entry 2: 64x64
        out.write(byteArrayOf(64, 64, 0, 0, 1, 0, 32, 0))
        out.write(intLE(largePng.size))
        out.write(intLE(largeOffset))
        // Payloads
        out.write(smallPng)
        out.write(largePng)

        val extracted = ImageBytesUtils.extractLargestPngFromIco(out.toByteArray())
        assertNotNull(extracted)
        assertArrayEquals(largePng, extracted)
    }

    @Test
    fun extractLargestPngFromIco_returnsNullForNonIco() {
        assertNull(ImageBytesUtils.extractLargestPngFromIco("not an icon".toByteArray()))
    }

    private fun intLE(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte()
    )
}
