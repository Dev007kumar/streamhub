package com.example

import com.example.downloader.engine.MultiConnectionEngine
import com.example.downloader.network.HttpDownloadEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiConnectionEngineTest {

    @Test
    fun planChunksCoversFullFileWithoutGapsOrOverlaps() {
        val total = 10L * 1024L * 1024L + 777L // uneven size
        val chunks = MultiConnectionEngine.planChunks(downloadId = 1L, totalBytes = total, requestedConnections = 6)
        assertEquals(6, chunks.size)
        assertTrue(MultiConnectionEngine.isChunkPlanValid(chunks, total))
        assertEquals(0L, chunks.first().startByte)
        assertEquals(total - 1L, chunks.last().endByte)
        assertEquals(total, chunks.sumOf { it.totalBytes })
    }

    @Test
    fun planChunksCapsConnectionsForSmallFiles() {
        val total = 300L * 1024L
        val chunks = MultiConnectionEngine.planChunks(downloadId = 2L, totalBytes = total, requestedConnections = 8)
        assertEquals(1, chunks.size)
        assertTrue(MultiConnectionEngine.isChunkPlanValid(chunks, total))
    }

    @Test
    fun isChunkPlanValidRejectsOverlapAndGap() {
        val valid = MultiConnectionEngine.planChunks(3L, 4L * 1024L * 1024L, 4)
        assertTrue(MultiConnectionEngine.isChunkPlanValid(valid, 4L * 1024L * 1024L))

        val gapped = valid.toMutableList().apply {
            this[1] = this[1].copy(startByte = this[1].startByte + 1L)
        }
        assertFalse(MultiConnectionEngine.isChunkPlanValid(gapped, 4L * 1024L * 1024L))

        val overlapped = valid.toMutableList().apply {
            this[2] = this[2].copy(startByte = this[2].startByte - 1L)
        }
        assertFalse(MultiConnectionEngine.isChunkPlanValid(overlapped, 4L * 1024L * 1024L))
    }

    @Test
    fun contentRangeAndDispositionParsingWorks() {
        assertEquals(123456L, HttpDownloadEngine.parseTotalLengthFromContentRange("bytes 0-99/123456"))
        assertEquals(-1L, HttpDownloadEngine.parseTotalLengthFromContentRange("bytes 0-99/*"))

        assertEquals(
            "video_clip.mp4",
            HttpDownloadEngine.parseContentDispositionFilename("attachment; filename=\"video_clip.mp4\"")
        )
        assertEquals(
            "my movie.mkv",
            HttpDownloadEngine.parseContentDispositionFilename("attachment; filename*=UTF-8''my%20movie.mkv")
        )
    }

    @Test
    fun remoteIdentityDetectsETagAndLastModifiedChanges() {
        assertTrue(HttpDownloadEngine.isRemoteIdentityChanged("\"v1\"", null, "\"v2\"", null))
        assertFalse(HttpDownloadEngine.isRemoteIdentityChanged("\"v1\"", null, "\"v1\"", null))
        assertTrue(HttpDownloadEngine.isRemoteIdentityChanged(null, "Mon, 01 Jan 2024", null, "Tue, 02 Jan 2024"))
        assertFalse(HttpDownloadEngine.isRemoteIdentityChanged(null, null, "\"v2\"", "Tue, 02 Jan 2024"))
    }
}
