package com.example.data.network

import android.os.Handler
import android.os.Looper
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
 * Lightweight loopback-only (127.0.0.1) HTTP/HTTPS CONNECT proxy attached to WebView via
 * [ProxyController]. Resolves domains through [CloudflareDohResolver] (1.1.1.1 DoH) while
 * relaying TLS streams unmodified end-to-end (zero MITM, full Chromium certificate validation).
 * Also rejects known blocked ad/tracker hosts before opening an outbound TCP socket.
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

    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isProxyOverrideSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    fun isRunning(): Boolean = running.get() && activePort > 0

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
                        { onComplete?.invoke(true) }
                    )
                }.onFailure {
                    onComplete?.invoke(false)
                }
            }
        } else {
            clearProxyOverride {
                stopServer()
                onComplete?.invoke(true)
            }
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

    @Synchronized
    private fun ensureServerStarted(): Int {
        if (running.get() && serverSocket?.isClosed == false && activePort > 0) {
            return activePort
        }
        return runCatching {
            val server = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
            serverSocket = server
            activePort = server.localPort
            running.set(true)
            executor.execute { acceptLoop(server) }
            activePort
        }.getOrElse {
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
        while (running.get() && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            executor.execute { handleClient(client) }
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
                val (host, port) = parseHostPort(target, 443) ?: return
                if (blockAdsAtDnsLayer && AdTrackerBlocker.isBlockedHost(host)) {
                    AdTrackerBlocker.recordBlocked()
                    writeStatus(clientOut, "403 Forbidden")
                    return
                }
                remote = connectViaDoh(host, port) ?: run {
                    writeStatus(clientOut, "502 Bad Gateway")
                    return
                }
                clientOut.write("$version 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
                relayBidirectional(client, clientIn, clientOut, remote)
            } else {
                val uri = runCatching { URI(target) }.getOrNull() ?: return
                val host = uri.host ?: return
                val port = if (uri.port > 0) uri.port else 80
                if (blockAdsAtDnsLayer && AdTrackerBlocker.isBlockedHost(host)) {
                    AdTrackerBlocker.recordBlocked()
                    writeStatus(clientOut, "403 Forbidden")
                    return
                }
                remote = connectViaDoh(host, port) ?: run {
                    writeStatus(clientOut, "502 Bad Gateway")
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
                        !h.startsWith("Proxy-Authorization:", ignoreCase = true)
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

    private fun connectViaDoh(host: String, port: Int): Socket? {
        val addresses = runCatching { resolver.lookup(host) }.getOrNull().orEmpty()
        for (addr in addresses) {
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

    private fun relayBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        remote: Socket
    ) {
        client.soTimeout = 0
        remote.soTimeout = 0
        val remoteIn = remote.getInputStream()
        val remoteOut = remote.getOutputStream()

        val upstream = executor.submit {
            copyStream(clientIn, remoteOut)
            runCatching { remote.shutdownOutput() }
        }
        try {
            copyStream(remoteIn, clientOut)
            runCatching { client.shutdownOutput() }
        } finally {
            runCatching { upstream.get() }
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
            // Expected on socket close/reset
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

    private fun writeStatus(out: OutputStream, status: String) {
        runCatching {
            out.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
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
                clean.substring(close + 2).toIntOrNull() ?: defaultPort
            } else {
                defaultPort
            }
            return host to port
        }
        val colon = clean.lastIndexOf(':')
        return if (colon > 0) {
            val host = clean.substring(0, colon)
            val port = clean.substring(colon + 1).toIntOrNull() ?: return null
            host to port
        } else {
            clean to defaultPort
        }
    }

    companion object {
        private const val BUFFER_SIZE = 16 * 1024
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val CLIENT_READ_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_LINE_LEN = 8192
    }
}
