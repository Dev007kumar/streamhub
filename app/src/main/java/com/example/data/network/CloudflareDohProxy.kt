package com.example.data.network

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.example.webview.AdTrackerBlocker
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback-only IPv4 (`127.0.0.1`) HTTP/HTTPS CONNECT proxy attached to WebView via
 * [ProxyController].
 *
 * Key guarantees:
 * - Binds explicitly to `127.0.0.1` (never ambiguous `[::1]` loopback).
 * - Relays TLS streams unmodified end-to-end (zero MITM, full Chromium cert + SNI validation).
 * - Deadlock-free bidirectional relay teardown (closes peer socket immediately on EOF/error).
 * - Automatically detects dead accept loop and restarts cleanly.
 * - Optional fail-safe detach when the custom DoH resolver fails repeatedly.
 * - Never returns fake/random IPs for blocked domains and preserves critical auth/payment/CDN hosts.
 */
class CloudflareDohProxy(
    private val resolver: CloudflareDohResolver
) {

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activePort: Int = -1

    @Volatile
    var blockAdsAtDnsLayer: Boolean = true

    @Volatile
    var allowlistCheck: ((String) -> Boolean)? = null

    @Volatile
    var onFailSafeDetached: ((String) -> Unit)? = null

    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        resolver.onFailSafeTriggered = { reason ->
            if (resolver.allowSafeFallbackToSystem) {
                safeLog("DoH fail-safe triggered: $reason")
                onFailSafeDetached?.invoke(reason)
            }
        }
    }

    fun isProxyOverrideSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    fun isRunning(): Boolean = running.get() && serverSocket?.isClosed == false && activePort > 0

    fun getActivePort(): Int = activePort

    /**
     * Starts or stops the local DoH proxy and applies/clears WebView's ProxyController override.
     */
    fun applyToWebView(enabled: Boolean, onComplete: ((Boolean) -> Unit)? = null) {
        resolver.enabled = enabled
        if (!isProxyOverrideSupported()) {
            stopServer()
            onComplete?.invoke(false)
            return
        }

        if (enabled) {
            val port = ensureServerStarted()
            if (port <= 0) {
                clearProxyOverride { onComplete?.invoke(false) }
                return
            }
            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule("http://127.0.0.1:$port")
                .addBypassRule("localhost")
                .addBypassRule("127.0.0.1")
                .addBypassRule("[::1]")
                .build()
            mainHandler.post {
                runCatching {
                    ProxyController.getInstance().setProxyOverride(
                        proxyConfig,
                        { command -> command.run() },
                        {
                            safeLog("WebView proxy override active on 127.0.0.1:$port")
                            onComplete?.invoke(true)
                        }
                    )
                }.onFailure { err ->
                    safeLog("ProxyController setProxyOverride failed: ${err.javaClass.simpleName}")
                    stopServer()
                    onComplete?.invoke(false)
                }
            }
        } else {
            clearProxyOverride {
                stopServer()
                safeLog("WebView proxy override cleared (System DNS)")
                onComplete?.invoke(true)
            }
        }
    }

    /**
     * Emergency fail-safe detach so WebView falls back directly to Chromium's normal network stack.
     */
    fun detachFailSafe(onCleared: (() -> Unit)? = null) {
        clearProxyOverride {
            stopServer()
            onCleared?.invoke()
        }
    }

    private fun clearProxyOverride(onCleared: () -> Unit) {
        if (!isProxyOverrideSupported()) {
            onCleared()
            return
        }
        mainHandler.post {
            runCatching {
                ProxyController.getInstance().clearProxyOverride(
                    { command -> command.run() },
                    onCleared
                )
            }.onFailure {
                onCleared()
            }
        }
    }

    /**
     * Starts the loopback proxy server (exposed internally for unit/integration testing).
     */
    @Synchronized
    internal fun ensureServerStarted(): Int {
        if (isRunning()) {
            return activePort
        }
        stopServer()
        return runCatching {
            val ipv4Loopback = InetAddress.getByName("127.0.0.1")
            val server = ServerSocket(0, 128, ipv4Loopback)
            serverSocket = server
            activePort = server.localPort
            running.set(true)
            executor.execute { acceptLoop(server) }
            activePort
        }.getOrElse { err ->
            safeLog("Failed to bind local DNS proxy: ${err.javaClass.simpleName}")
            running.set(false)
            activePort = -1
            -1
        }
    }

    @Synchronized
    fun stopServer() {
        running.set(false)
        activePort = -1
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun acceptLoop(server: ServerSocket) {
        try {
            while (running.get() && !server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                executor.execute { handleClient(client) }
            }
        } finally {
            // Always clear state if the accept loop terminates unexpectedly
            if (serverSocket === server) {
                running.set(false)
                activePort = -1
                serverSocket = null
            }
        }
    }

    private fun handleClient(client: Socket) {
        var remote: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = CLIENT_READ_TIMEOUT_MS
            val clientIn = BufferedInputStream(client.getInputStream(), BUFFER_SIZE)
            val clientOut = client.getOutputStream()

            val requestLine = readAsciiLine(clientIn) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 3) return
            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2]

            val headers = mutableListOf<String>()
            while (true) {
                val line = readAsciiLine(clientIn) ?: break
                if (line.isEmpty()) break
                headers.add(line)
            }

            if (method == "CONNECT") {
                val (host, port) = parseHostPort(target, 443) ?: run {
                    writeStatus(clientOut, "400 Bad Request", "Invalid target")
                    return
                }
                val blockReason = evaluateDnsBlock(host)
                if (blockReason != null) {
                    resolver.recordBlockedDomain(blockReason)
                    AdTrackerBlocker.recordBlocked()
                    writeStatus(clientOut, "403 Forbidden", blockReason)
                    return
                }
                remote = connectViaDoh(host, port) ?: run {
                    writeStatus(clientOut, "502 Bad Gateway", "DNS or connection failed")
                    return
                }
                clientOut.write("$version 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
                relayBidirectional(client, clientIn, clientOut, remote)
            } else {
                val uri = runCatching { URI(target) }.getOrNull() ?: return
                val host = uri.host ?: return
                val port = if (uri.port in 1..65535) uri.port else 80
                val blockReason = evaluateDnsBlock(host)
                if (blockReason != null) {
                    resolver.recordBlockedDomain(blockReason)
                    AdTrackerBlocker.recordBlocked()
                    writeStatus(clientOut, "403 Forbidden", blockReason)
                    return
                }
                remote = connectViaDoh(host, port) ?: run {
                    writeStatus(clientOut, "502 Bad Gateway", "DNS or connection failed")
                    return
                }
                val pathAndQuery = buildString {
                    append(uri.rawPath.orEmpty().ifEmpty { "/" })
                    uri.rawQuery?.let { append('?').append(it) }
                }
                val remoteOut = remote.getOutputStream()
                val reqBuilder = StringBuilder()
                reqBuilder.append("$method $pathAndQuery $version\r\n")
                for (h in headers) {
                    if (!h.startsWith("Proxy-Connection:", ignoreCase = true) &&
                        !h.startsWith("Proxy-Authorization:", ignoreCase = true) &&
                        !h.startsWith("Proxy-Keep-Alive:", ignoreCase = true)
                    ) {
                        reqBuilder.append(h).append("\r\n")
                    }
                }
                reqBuilder.append("Connection: close\r\n\r\n")
                remoteOut.write(reqBuilder.toString().toByteArray(Charsets.ISO_8859_1))
                remoteOut.flush()
                relayBidirectional(client, clientIn, clientOut, remote)
            }
        } catch (_: Exception) {
            // Silently close aborted client/remote streams
        } finally {
            runCatching { remote?.close() }
            runCatching { client.close() }
        }
    }

    internal fun evaluateDnsBlock(rawHost: String): String? {
        if (!blockAdsAtDnsLayer) return null
        val host = rawHost.trim().lowercase().trimEnd('.').removePrefix("www.")
        if (host.isEmpty()) return null
        if (allowlistCheck?.invoke(host) == true) return null
        // Protect critical CDNs, video hosts, auth & payment services from DNS-level over-blocking
        if (isProtectedServiceHost(host)) return null
        return if (AdTrackerBlocker.isBlockedHost(host)) {
            "Blocked ad/tracker domain: $host"
        } else {
            null
        }
    }

    private fun connectViaDoh(host: String, port: Int): Socket? {
        if (port !in 1..65535) return null
        val addresses = runCatching { resolver.lookup(host) }.getOrNull().orEmpty()
        for (addr in addresses.take(MAX_CONNECT_ATTEMPTS)) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS)
                return socket
            } catch (_: IOException) {
                runCatching { socket.close() }
            }
        }
        return null
    }

    /**
     * Deadlock-free bidirectional stream relay: when either direction completes or errors,
     * both sockets are cleanly half-closed/closed so the companion thread never hangs forever.
     */
    private fun relayBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        remote: Socket
    ) {
        client.soTimeout = RELAY_IDLE_TIMEOUT_MS
        remote.soTimeout = RELAY_IDLE_TIMEOUT_MS
        val remoteIn = remote.getInputStream()
        val remoteOut = remote.getOutputStream()

        val upstream = executor.submit {
            try {
                copyStream(clientIn, remoteOut)
                runCatching { remote.shutdownOutput() }
            } catch (_: Exception) {
                runCatching { remote.close() }
            }
        }
        try {
            copyStream(remoteIn, clientOut)
            runCatching { client.shutdownOutput() }
        } finally {
            // Closing both sockets wakes up the upstream read() immediately and prevents thread leaks
            runCatching { client.close() }
            runCatching { remote.close() }
            upstream.cancel(true)
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: IOException) {
            // Expected on socket close/reset/idle timeout
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < MAX_HEADER_LINE_LEN) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.deleteCharAt(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun writeStatus(out: OutputStream, status: String, reason: String? = null) {
        runCatching {
            val reasonHeader = if (!reason.isNullOrBlank()) {
                "X-StreamHub-Block-Reason: ${reason.take(120)}\r\n"
            } else ""
            val payload = "HTTP/1.1 $status\r\n${reasonHeader}Content-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(payload.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    private fun parseHostPort(target: String, defaultPort: Int): Pair<String, Int>? {
        val clean = target.trim()
        if (clean.startsWith("[")) {
            val close = clean.indexOf(']')
            if (close <= 1) return null
            val host = clean.substring(1, close)
            val port = if (close + 2 < clean.length && clean[close + 1] == ':') {
                clean.substring(close + 2).toIntOrNull() ?: return null
            } else {
                defaultPort
            }
            return if (port in 1..65535) host to port else null
        }
        val colon = clean.lastIndexOf(':')
        return if (colon > 0) {
            val host = clean.substring(0, colon)
            val port = clean.substring(colon + 1).toIntOrNull() ?: return null
            if (port in 1..65535 && host.isNotBlank()) host to port else null
        } else {
            if (clean.isNotBlank()) clean to defaultPort else null
        }
    }

    private fun isProtectedServiceHost(host: String): Boolean {
        return PROTECTED_SERVICE_DOMAINS.any { protected ->
            host == protected || host.endsWith(".$protected")
        }
    }

    private fun safeLog(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    companion object {
        private const val TAG = "StreamHubProxy"
        private const val BUFFER_SIZE = 16 * 1024
        private const val CONNECT_TIMEOUT_MS = 3_500
        private const val CLIENT_READ_TIMEOUT_MS = 10_000
        private const val RELAY_IDLE_TIMEOUT_MS = 60_000
        private const val MAX_HEADER_LINE_LEN = 8_192
        private const val MAX_CONNECT_ATTEMPTS = 4

        private val PROTECTED_SERVICE_DOMAINS = setOf(
            "accounts.google.com",
            "oauth2.googleapis.com",
            "appleid.apple.com",
            "login.microsoftonline.com",
            "login.live.com",
            "github.com",
            "auth0.com",
            "okta.com",
            "stripe.com",
            "js.stripe.com",
            "checkout.stripe.com",
            "paypal.com",
            "paypalobjects.com",
            "razorpay.com",
            "adyen.com",
            "braintreegateway.com",
            "challenges.cloudflare.com",
            "recaptcha.net",
            "hcaptcha.com",
            "gstatic.com",
            "googleapis.com",
            "googleusercontent.com",
            "cloudflare.com",
            "cloudfront.net",
            "akamaized.net",
            "fastly.net",
            "youtube.com",
            "googlevideo.com",
            "ytimg.com",
            "vimeo.com",
            "vimeocdn.com"
        )
    }
}
