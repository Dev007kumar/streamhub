package com.example.data.network

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Retries transient network errors and 502/503/504 responses for idempotent GET/HEAD requests
 * using short exponential backoff. Never retries POST/PUT/DELETE or 4xx client responses.
 */
class RetryInterceptor(
    private val maxRetries: Int = 2,
    private val baseDelayMs: Long = 220L
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val isIdempotent = request.method.equals("GET", ignoreCase = true) ||
            request.method.equals("HEAD", ignoreCase = true)
        if (!isIdempotent) {
            return chain.proceed(request)
        }

        var attempt = 0
        var lastException: IOException? = null

        while (attempt <= maxRetries) {
            try {
                val response = chain.proceed(request)
                if (!isRetryableStatus(response.code) || attempt == maxRetries) {
                    return response
                }
                response.close()
            } catch (e: IOException) {
                lastException = e
                if (!isRetryableException(e) || attempt == maxRetries) {
                    throw e
                }
            }

            attempt++
            try {
                val delayMs = baseDelayMs * (1L shl (attempt - 1))
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw lastException ?: IOException("Request interrupted")
            }
        }

        throw lastException ?: IOException("Request failed after $maxRetries retries")
    }

    companion object {
        internal fun isRetryableStatus(code: Int): Boolean =
            code == 502 || code == 503 || code == 504

        internal fun isRetryableException(e: IOException): Boolean =
            e is SocketTimeoutException || e is ConnectException || e is UnknownHostException
    }
}
