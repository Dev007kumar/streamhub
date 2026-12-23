package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.downloader.engine.MultiConnectionEngine
import com.example.downloader.engine.SpeedLimiter
import com.example.downloader.model.DownloadChunk
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.ProxyConfig
import com.example.downloader.network.HttpDownloadEngine
import com.example.downloader.storage.DownloadStorageManager
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class MultiConnectionEngineIntegrationTest {

    private lateinit var context: Context
    private lateinit var storage: DownloadStorageManager
    private lateinit var engine: MultiConnectionEngine
    private lateinit var server: ServerSocket
    private lateinit var payload: ByteArray
    private val running = AtomicBoolean(true)
    private var serverThread: Thread? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        storage = DownloadStorageManager(context)
        val http = HttpDownloadEngine(OkHttpClient())
        engine = MultiConnectionEngine(http, storage, SpeedLimiter(0L))

        // Deterministic 1.2 MB test payload
        payload = ByteArray(1_200_000) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }

        server = ServerSocket(0)
        serverThread = thread(isDaemon = true) {
            while (running.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handleClient(client) }
            }
        }
    }

    @After
    fun tearDown() {
        running.set(false)
        runCatching { server.close() }
        serverThread?.join(1000)
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val path = parts.getOrNull(1) ?: "/"

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            val out = s.getOutputStream()
            val supportsRange = !path.contains("no-range")
            val bodyBytes = if (path.contains("small")) payload.copyOfRange(0, 16_384) else payload
            val rangeHeader = if (supportsRange) headers["range"] else null

            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").split("-")
                val start = spec.getOrNull(0)?.toIntOrNull() ?: 0
                val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(bodyBytes.size - 1) ?: (bodyBytes.size - 1)
                val len = (end - start + 1).coerceAtLeast(0)
                val respHeaders = "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "ETag: \"test-v1\"\r\n" +
                    "Content-Range: bytes $start-$end/${bodyBytes.size}\r\n" +
                    "Content-Length: $len\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(respHeaders.toByteArray())
                if (method != "HEAD") out.write(bodyBytes, start, len)
            } else {
                val respHeaders = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    (if (supportsRange) "Accept-Ranges: bytes\r\n" else "Accept-Ranges: none\r\n") +
                    "ETag: \"test-v1\"\r\n" +
                    "Content-Length: ${bodyBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(respHeaders.toByteArray())
                if (method != "HEAD") out.write(bodyBytes)
            }
            out.flush()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun multiConnectionDownloadReassemblesExactBytesAndSha256(): Unit = runBlocking {
        val url = "http://127.0.0.1:${server.localPort}/large.bin"
        val outFile = File(context.cacheDir, "test_multi_out.bin")
        var initializedChunks = 0
        val task = DownloadTask(
            id = 101L,
            url = url,
            finalUrl = url,
            fileName = outFile.name,
            filePath = outFile.absolutePath,
            totalBytes = payload.size.toLong(),
            supportsRanges = true,
            connectionsConfigured = 4,
            eTag = "\"test-v1\""
        )

        val size = engine.download(
            task = task,
            targetFile = outFile,
            headers = emptyMap(),
            proxyConfig = ProxyConfig(),
            existingChunks = emptyList(),
            callback = object : MultiConnectionEngine.ProgressCallback {
                override suspend fun onChunksInitialized(chunks: List<DownloadChunk>) {
                    initializedChunks = chunks.size
                }
                override suspend fun onChunkProgress(chunkIndex: Int, downloadedBytes: Long, completed: Boolean) = Unit
                override suspend fun onProgress(downloadedBytes: Long, totalBytes: Long, activeConnections: Int) = Unit
                override suspend fun onMerging() = Unit
            }
        )

        assertEquals(4, initializedChunks)
        assertEquals(payload.size.toLong(), size)
        assertEquals(sha256(payload), storage.computeSha256(outFile))
        outFile.delete()
    }

    @Test
    fun fallbackToSingleConnectionWhenServerLacksRangeSupport(): Unit = runBlocking {
        val url = "http://127.0.0.1:${server.localPort}/no-range.bin"
        val http = HttpDownloadEngine(OkHttpClient())
        val meta = http.probe(url).getOrThrow()
        assertFalse(meta.supportsRanges)

        val outFile = File(context.cacheDir, "test_single_out.bin")
        val task = DownloadTask(
            id = 102L,
            url = url,
            finalUrl = url,
            fileName = outFile.name,
            filePath = outFile.absolutePath,
            totalBytes = meta.contentLength,
            supportsRanges = meta.supportsRanges,
            connectionsConfigured = 4
        )

        val size = engine.download(
            task = task,
            targetFile = outFile,
            headers = emptyMap(),
            proxyConfig = ProxyConfig(),
            existingChunks = emptyList(),
            callback = object : MultiConnectionEngine.ProgressCallback {
                override suspend fun onChunksInitialized(chunks: List<DownloadChunk>) = Unit
                override suspend fun onChunkProgress(chunkIndex: Int, downloadedBytes: Long, completed: Boolean) = Unit
                override suspend fun onProgress(downloadedBytes: Long, totalBytes: Long, activeConnections: Int) = Unit
                override suspend fun onMerging() = Unit
            }
        )

        assertEquals(payload.size.toLong(), size)
        assertArrayEquals(payload, outFile.readBytes())
        outFile.delete()
    }

    @Test
    fun resumeUsesExistingPartialChunkFilesAccurately(): Unit = runBlocking {
        val url = "http://127.0.0.1:${server.localPort}/resumable.bin"
        val taskId = 103L
        val chunks = MultiConnectionEngine.planChunks(taskId, payload.size.toLong(), 4)
        // Pre-seed chunk 0 completely and half of chunk 1 to simulate interrupted download
        storage.partialPartFile(taskId, 0).writeBytes(
            payload.copyOfRange(chunks[0].startByte.toInt(), chunks[0].endByte.toInt() + 1)
        )
        val halfEnd = (chunks[1].startByte + chunks[1].totalBytes / 2).toInt()
        storage.partialPartFile(taskId, 1).writeBytes(
            payload.copyOfRange(chunks[1].startByte.toInt(), halfEnd)
        )

        val outFile = File(context.cacheDir, "test_resume_out.bin")
        val task = DownloadTask(
            id = taskId,
            url = url,
            finalUrl = url,
            fileName = outFile.name,
            filePath = outFile.absolutePath,
            totalBytes = payload.size.toLong(),
            supportsRanges = true,
            connectionsConfigured = 4,
            eTag = "\"test-v1\""
        )

        val size = engine.download(
            task = task,
            targetFile = outFile,
            headers = emptyMap(),
            proxyConfig = ProxyConfig(),
            existingChunks = chunks,
            callback = object : MultiConnectionEngine.ProgressCallback {
                override suspend fun onChunksInitialized(chunks: List<DownloadChunk>) = Unit
                override suspend fun onChunkProgress(chunkIndex: Int, downloadedBytes: Long, completed: Boolean) = Unit
                override suspend fun onProgress(downloadedBytes: Long, totalBytes: Long, activeConnections: Int) = Unit
                override suspend fun onMerging() = Unit
            }
        )

        assertEquals(payload.size.toLong(), size)
        assertEquals(sha256(payload), storage.computeSha256(outFile))
        assertTrue(outFile.exists())
        outFile.delete()
    }
}
