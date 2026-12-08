package com.tailremote.android.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Small dependency-free HTTP/1.1 server for the viewer assets and the signaling API.
 *
 * It mirrors the contract of the desktop hosts (macos/HTTP1Server.swift, windows/HttpServer.cpp):
 * Content-Length bodies only, keep-alive, bounded headers, and a pre-routing hook for auth.
 */
class HttpServer {

    class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val remoteAddress: String,
        val contentLength: Long,
        private val bodyStream: InputStream,
    ) {
        /** Path parameter captured by a `{name}` route segment. */
        var segment: String = ""
            internal set
        private var consumed = 0L

        fun header(name: String): String = headers[name.lowercase(Locale.ROOT)] ?: ""
        fun hasHeader(name: String): Boolean = headers.containsKey(name.lowercase(Locale.ROOT))

        /** Reads the whole body; callers are protected by the pre-routing body limit. */
        fun bodyText(): String = String(readBody(), Charsets.UTF_8)

        fun readBody(): ByteArray {
            val out = ByteArrayOutputStream(contentLength.coerceIn(0, 1 shl 20).toInt())
            readBody { data, len -> out.write(data, 0, len); true }
            return out.toByteArray()
        }

        /** Streams the body in chunks. Returns false if the sink aborted or the peer hung up. */
        fun readBody(sink: (ByteArray, Int) -> Boolean): Boolean {
            val buffer = ByteArray(64 * 1024)
            while (consumed < contentLength) {
                val want = minOf(buffer.size.toLong(), contentLength - consumed).toInt()
                val got = bodyStream.read(buffer, 0, want)
                if (got < 0) return false
                consumed += got
                if (!sink(buffer, got)) return false
            }
            return true
        }

        internal fun bodyFullyRead() = consumed >= contentLength
    }

    class Response {
        var status = 200
        val headers = LinkedHashMap<String, String>()
        internal var body: ByteArray = EMPTY
        internal var stream: InputStream? = null
        internal var streamLength = -1L

        fun content(bytes: ByteArray, contentType: String) {
            body = bytes
            stream = null
            headers["Content-Type"] = contentType
        }

        fun content(text: String, contentType: String) = content(text.toByteArray(Charsets.UTF_8), contentType)

        fun stream(input: InputStream, length: Long, contentType: String) {
            stream = input
            streamLength = length
            headers["Content-Type"] = contentType
        }

        private companion object {
            val EMPTY = ByteArray(0)
        }
    }

    fun interface Handler {
        fun handle(request: Request, response: Response)
    }

    /** Return true when the request was fully answered and routing must stop. */
    fun interface PreRouting {
        fun handle(request: Request, response: Response): Boolean
    }

    private class Route(val method: String, val parts: List<String>, val handler: Handler)

    private val routes = ArrayList<Route>()
    private var fallback: Handler? = null
    var preRouting: PreRouting? = null
    var errorHandler: (Throwable, Response) -> Unit = { _, res ->
        res.status = 500
        res.content("{\"error\":\"Internal error\"}", "application/json")
    }

    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null
    private val openSockets = java.util.Collections.synchronizedSet(HashSet<Socket>())

    fun get(pattern: String, handler: Handler) = route("GET", pattern, handler)
    fun post(pattern: String, handler: Handler) = route("POST", pattern, handler)
    fun delete(pattern: String, handler: Handler) = route("DELETE", pattern, handler)

    fun route(method: String, pattern: String, handler: Handler) {
        routes += Route(method, pattern.split('/'), handler)
    }

    /** Serves any GET/HEAD that matched no route (static viewer assets). */
    fun fallback(handler: Handler) {
        fallback = handler
    }

    @Throws(IOException::class)
    fun start(port: Int) {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 64)
        serverSocket = socket
        val counter = AtomicInteger()
        val pool = ThreadPoolExecutor(
            0, MAX_CONNECTIONS, 30, TimeUnit.SECONDS, SynchronousQueue(),
            { r -> Thread(r, "http-${counter.incrementAndGet()}").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
        workers = pool
        acceptThread = Thread({ acceptLoop(socket, pool) }, "http-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        val socket = serverSocket
        serverSocket = null
        try { socket?.close() } catch (_: IOException) {}
        synchronized(openSockets) {
            for (s in openSockets) try { s.close() } catch (_: IOException) {}
            openSockets.clear()
        }
        workers?.shutdownNow()
        workers = null
        acceptThread = null
    }

    val port: Int get() = serverSocket?.localPort ?: 0

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            try {
                pool.execute { serve(client) }
            } catch (_: Exception) {
                // Connection limit reached or shutting down.
                try { client.close() } catch (_: IOException) {}
            }
        }
    }

    private fun serve(client: Socket) {
        openSockets += client
        try {
            client.tcpNoDelay = true
            client.soTimeout = IDLE_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(client.getOutputStream(), 32 * 1024)
            val remote = client.inetAddress?.hostAddress ?: "unknown"
            while (!client.isClosed) {
                val request = readRequest(input, remote, output) ?: break
                val response = Response()
                val keepAlive = dispatch(request, response) &&
                    !request.header("Connection").equals("close", ignoreCase = true)
                writeResponse(output, request.method == "HEAD", response, keepAlive)
                if (!keepAlive) break
            }
        } catch (_: SocketException) {
        } catch (_: IOException) {
        } finally {
            openSockets -= client
            try { client.close() } catch (_: IOException) {}
        }
    }

    /** Returns false when the connection can no longer be reused (unread body). */
    private fun dispatch(request: Request, response: Response): Boolean {
        try {
            val handled = preRouting?.handle(request, response) == true
            if (!handled) route(request, response)
        } catch (e: Throwable) {
            response.headers.clear()
            response.stream = null
            errorHandler(e, response)
        }
        return request.bodyFullyRead()
    }

    private fun route(request: Request, response: Response) {
        val parts = request.path.split('/')
        var pathMatched = false
        for (route in routes) {
            if (route.parts.size != parts.size) continue
            var segment = ""
            var ok = true
            for (i in parts.indices) {
                val pattern = route.parts[i]
                if (pattern.startsWith("{") && pattern.endsWith("}")) {
                    if (parts[i].isEmpty()) { ok = false; break }
                    segment = parts[i]
                } else if (pattern != parts[i]) {
                    ok = false
                    break
                }
            }
            if (!ok) continue
            pathMatched = true
            val method = if (request.method == "HEAD") "GET" else request.method
            if (route.method != method) continue
            request.segment = segment
            route.handler.handle(request, response)
            return
        }
        val fb = fallback
        if (!pathMatched && fb != null && (request.method == "GET" || request.method == "HEAD")) {
            fb.handle(request, response)
            return
        }
        response.status = if (pathMatched) 405 else 404
        response.content("{\"error\":\"Not found\"}", "application/json")
    }

    private fun readRequest(input: InputStream, remote: String, output: OutputStream): Request? {
        val requestLine = readLine(input, MAX_LINE) ?: return null
        if (requestLine.isEmpty()) return null
        val pieces = requestLine.split(' ')
        if (pieces.size != 3 || !pieces[2].startsWith("HTTP/1.")) {
            writeSimple(output, 400, "Bad request")
            return null
        }
        val headers = HashMap<String, String>()
        var total = 0
        while (true) {
            val line = readLine(input, MAX_LINE) ?: return null
            if (line.isEmpty()) break
            total += line.length
            if (total > MAX_HEADER_BYTES || headers.size > 100) {
                writeSimple(output, 431, "Request header fields too large")
                return null
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
        }
        if (headers["transfer-encoding"]?.isNotBlank() == true) {
            writeSimple(output, 411, "Chunked transfer encoding is not supported")
            return null
        }
        val length = headers["content-length"]?.toLongOrNull() ?: 0L
        if (length < 0) {
            writeSimple(output, 400, "Bad request")
            return null
        }
        val target = pieces[1]
        val queryAt = target.indexOf('?')
        val rawPath = if (queryAt >= 0) target.substring(0, queryAt) else target
        val path = try {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            writeSimple(output, 400, "Bad request")
            return null
        }
        val query = HashMap<String, String>()
        if (queryAt >= 0) {
            for (pair in target.substring(queryAt + 1).split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                try {
                    val key = URLDecoder.decode(if (eq >= 0) pair.substring(0, eq) else pair, "UTF-8")
                    val value = if (eq >= 0) URLDecoder.decode(pair.substring(eq + 1), "UTF-8") else ""
                    query[key] = value
                } catch (_: IllegalArgumentException) {
                }
            }
        }
        return Request(pieces[0].uppercase(Locale.ROOT), path, query, headers, remote, length, input)
    }

    private fun readLine(input: InputStream, max: Int): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            if (out.size() > max) return null
        }
        return out.toString("ISO-8859-1")
    }

    private fun writeSimple(output: OutputStream, status: Int, message: String) {
        val response = Response().apply {
            this.status = status
            content("{\"error\":\"$message\"}", "application/json")
        }
        writeResponse(output, false, response, false)
    }

    private fun writeResponse(output: OutputStream, headOnly: Boolean, response: Response, keepAlive: Boolean) {
        val stream = response.stream
        val length = if (stream != null) response.streamLength else response.body.size.toLong()
        val head = StringBuilder(256)
        head.append("HTTP/1.1 ").append(response.status).append(' ').append(reason(response.status)).append("\r\n")
        for ((name, value) in response.headers) {
            if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) continue
            head.append(name).append(": ").append(value).append("\r\n")
        }
        head.append("Content-Length: ").append(length).append("\r\n")
        head.append("X-Content-Type-Options: nosniff\r\n")
        // The viewer drives a device; no other page may embed it (clickjacking).
        if (!response.headers.containsKey("X-Frame-Options")) head.append("X-Frame-Options: DENY\r\n")
        head.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
        try {
            output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (!headOnly) {
                if (stream != null) {
                    val buffer = ByteArray(64 * 1024)
                    var left = length
                    while (left > 0) {
                        val got = stream.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (got < 0) throw IOException("Short response body")
                        output.write(buffer, 0, got)
                        left -= got
                    }
                } else {
                    output.write(response.body)
                }
            }
            output.flush()
        } finally {
            try { stream?.close() } catch (_: IOException) {}
        }
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"
        302 -> "Found"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    private companion object {
        const val MAX_CONNECTIONS = 48
        const val MAX_LINE = 8 * 1024
        const val MAX_HEADER_BYTES = 32 * 1024
        const val IDLE_TIMEOUT_MS = 30_000
    }
}
