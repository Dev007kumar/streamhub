package com.example

import com.example.data.network.RetryInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

class RetryInterceptorTest {

    private fun buildClient(handler: (Int, Request) -> Response): Pair<OkHttpClient, AtomicInteger> {
        val attempts = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor(RetryInterceptor(maxRetries = 2, baseDelayMs = 1L))
            .addInterceptor { chain ->
                val attempt = attempts.incrementAndGet()
                handler(attempt, chain.request())
            }
            .build()
        return client to attempts
    }

    private fun fakeResponse(request: Request, code: Int, body: String = "ok"): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "ERR")
            .body(body.toResponseBody("text/plain".toMediaType()))
            .build()

    @Test
    fun getRetriesTransient503AndSucceeds() {
        val (client, attempts) = buildClient { attempt, req ->
            if (attempt < 3) fakeResponse(req, 503, "busy") else fakeResponse(req, 200, "done")
        }

        val request = Request.Builder().url("https://example.com/data").get().build()
        client.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("done", response.body?.string())
        }
        assertEquals(3, attempts.get())
    }

    @Test
    fun getRetriesSocketTimeoutAndSucceeds() {
        val (client, attempts) = buildClient { attempt, req ->
            if (attempt == 1) throw SocketTimeoutException("timeout")
            fakeResponse(req, 200, "recovered")
        }

        val request = Request.Builder().url("https://example.com/timeout").get().build()
        client.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun getDoesNotRetry404() {
        val (client, attempts) = buildClient { _, req ->
            fakeResponse(req, 404, "missing")
        }

        val request = Request.Builder().url("https://example.com/missing").get().build()
        client.newCall(request).execute().use { response ->
            assertEquals(404, response.code)
        }
        assertEquals(1, attempts.get())
    }

    @Test
    fun postDoesNotRetry503() {
        val (client, attempts) = buildClient { _, req ->
            fakeResponse(req, 503, "busy")
        }

        val request = Request.Builder()
            .url("https://example.com/submit")
            .post("payload".toRequestBody("text/plain".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            assertEquals(503, response.code)
        }
        assertEquals(1, attempts.get())
    }

    @Test(expected = IOException::class)
    fun getStopsAfterMaxRetriesOnPersistentTimeout() {
        val (client, attempts) = buildClient { _, _ ->
            throw SocketTimeoutException("persistent timeout")
        }

        val request = Request.Builder().url("https://example.com/fail").get().build()
        try {
            client.newCall(request).execute()
        } finally {
            assertEquals(3, attempts.get())
        }
    }
}
