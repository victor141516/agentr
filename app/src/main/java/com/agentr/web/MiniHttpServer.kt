package com.agentr.web

import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** One HTTP request as the server read it. */
class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    private val headers: Map<String, String>,
    val body: ByteArray,
    val remoteIp: String,
    val secure: Boolean,
) {
    fun header(name: String): String? = headers[name.lowercase()]
    val cookies: Map<String, String> by lazy {
        header("cookie").orEmpty().split(';').mapNotNull { part ->
            val i = part.indexOf('=')
            if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
        }.toMap()
    }
    fun text(): String = String(body, Charsets.UTF_8)
}

class HttpResponse(
    val status: Int,
    val contentType: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
) {
    companion object {
        fun text(status: Int, text: String, type: String = "text/plain; charset=utf-8", headers: Map<String, String> = emptyMap()) =
            HttpResponse(status, type, text.toByteArray(), headers)
        fun json(json: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            text(status, json, "application/json; charset=utf-8", headers)
    }
}

/** A WebSocket connection (RFC 6455, text and binary messages). Sending is thread-safe. */
class WebSocketConnection internal constructor(private val socket: Socket, private val out: OutputStream) {
    @Volatile var closed = false
        private set

    fun send(text: String) = frame(0x1, text.toByteArray())
    fun sendBinary(data: ByteArray) = frame(0x2, data)

    @Synchronized internal fun frame(opcode: Int, payload: ByteArray) {
        if (closed) return
        try {
            val header = ByteArrayOutputStream()
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(payload.size)
                payload.size < 65_536 -> { header.write(126); header.write(payload.size shr 8); header.write(payload.size and 0xff) }
                else -> { header.write(127); for (i in 7 downTo 0) header.write(((payload.size.toLong() shr (8 * i)) and 0xff).toInt()) }
            }
            out.write(header.toByteArray())
            out.write(payload)
            out.flush()
        } catch (_: IOException) {
            close()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { synchronized(this) { out.write(byteArrayOf(0x88.toByte(), 0)); out.flush() } }
        runCatching { socket.close() }
    }
}

/** What to do with an accepted WebSocket: called from its reading thread. */
interface WebSocketHandler {
    fun onOpen(ws: WebSocketConnection) {}
    fun onText(ws: WebSocketConnection, text: String) {}
    fun onBinary(ws: WebSocketConnection, data: ByteArray) {}
    fun onClose(ws: WebSocketConnection) {}
}

/**
 * A small HTTP/1.1 server with WebSocket upgrade, on blocking sockets and one thread per connection; plain or TLS
 * depending on [ssl]. Enough for a handful of browsers on the local network, with no dependency.
 */
class MiniHttpServer(
    private val port: Int,
    private val ssl: SSLContext?,
    private val handler: (HttpRequest) -> HttpResponse,
    /** Returns the handler for an upgrade request, or null to refuse it with 403. */
    private val upgrade: (HttpRequest) -> WebSocketHandler?,
) {
    private var server: ServerSocket? = null
    private var pool: ExecutorService? = null
    @Volatile private var running = false
    val boundPort: Int get() = server?.localPort ?: port

    fun start() {
        val s = if (ssl != null) ssl.serverSocketFactory.createServerSocket() else ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        running = true
        val p = Executors.newCachedThreadPool()
        pool = p
        p.execute {
            while (running) {
                val socket = try { s.accept() } catch (_: IOException) { break }
                p.execute { serve(socket) }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        pool?.shutdownNow()
        server = null
        pool = null
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 60_000
            socket.tcpNoDelay = true
            (socket as? SSLSocket)?.startHandshake()
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()
            val ip = socket.inetAddress?.hostAddress.orEmpty().removePrefix("::ffff:")
            while (running) {
                val request = readRequest(input, ip, ssl != null) ?: break
                if (request.header("upgrade").equals("websocket", ignoreCase = true)) {
                    val ws = upgrade(request)
                    if (ws == null) {
                        write(out, HttpResponse.text(403, "Forbidden"), keepAlive = false)
                        break
                    }
                    acceptWebSocket(socket, input, out, request, ws)
                    return
                }
                val response = try {
                    handler(request)
                } catch (e: Exception) {
                    Log.w(TAG, "Handler failed for ${request.method} ${request.path}", e)
                    HttpResponse.json("""{"error":${quote(e.message ?: e.javaClass.simpleName)}}""", 500)
                }
                val keepAlive = !request.header("connection").equals("close", ignoreCase = true)
                write(out, response, keepAlive)
                if (!keepAlive) break
            }
        } catch (_: SocketException) {
        } catch (_: IOException) {
        } catch (e: Exception) {
            Log.w(TAG, "Connection failed", e)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 16_384) throw IOException("Header line too long")
        }
        return buf.toString(Charsets.UTF_8.name())
    }

    private fun readRequest(input: InputStream, ip: String, secure: Boolean): HttpRequest? {
        val first = readLine(input) ?: return null
        val parts = first.split(' ')
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            if (headers.size > 100) throw IOException("Too many headers")
        }
        val length = headers["content-length"]?.toLongOrNull() ?: 0
        if (length > MAX_BODY) throw IOException("Body too large")
        val body = ByteArray(length.toInt())
        var read = 0
        while (read < body.size) {
            val n = input.read(body, read, body.size - read)
            if (n < 0) throw IOException("Body cut short")
            read += n
        }
        val target = parts[1]
        val q = target.indexOf('?')
        val path = URLDecoder.decode(if (q < 0) target else target.substring(0, q), "UTF-8")
        val query = if (q < 0) emptyMap() else target.substring(q + 1).split('&').filter { it.isNotEmpty() }.associate { kv ->
            val e = kv.indexOf('=')
            if (e < 0) URLDecoder.decode(kv, "UTF-8") to ""
            else URLDecoder.decode(kv.substring(0, e), "UTF-8") to URLDecoder.decode(kv.substring(e + 1), "UTF-8")
        }
        return HttpRequest(parts[0].uppercase(), path, query, headers, body, ip, secure)
    }

    private fun write(out: OutputStream, r: HttpResponse, keepAlive: Boolean) {
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n")
        head.append("Content-Type: ").append(r.contentType).append("\r\n")
        head.append("Content-Length: ").append(r.body.size).append("\r\n")
        head.append("Cache-Control: no-store\r\n")
        head.append("X-Content-Type-Options: nosniff\r\n")
        head.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        r.headers.forEach { (k, v) -> head.append(k).append(": ").append(v).append("\r\n") }
        head.append("\r\n")
        out.write(head.toString().toByteArray())
        out.write(r.body)
        out.flush()
    }

    private fun acceptWebSocket(socket: Socket, input: InputStream, out: OutputStream, request: HttpRequest, handler: WebSocketHandler) {
        val key = request.header("sec-websocket-key") ?: return
        val accept = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            Base64.NO_WRAP,
        )
        out.write(
            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
        )
        out.flush()
        socket.soTimeout = 0
        val ws = WebSocketConnection(socket, out)
        handler.onOpen(ws)
        val message = ByteArrayOutputStream()
        var messageOpcode = 0
        try {
            while (!ws.closed) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break
                val fin = b0 and 0x80 != 0
                val opcode = b0 and 0x0f
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = ((input.read() shl 8) or input.read()).toLong()
                else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or input.read().toLong() } }
                if (len > MAX_BODY) break
                val mask = if (b1 and 0x80 != 0) ByteArray(4).also { readFully(input, it) } else null
                val payload = ByteArray(len.toInt()).also { readFully(input, it) }
                if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (opcode) {
                    0x8 -> break
                    0x9 -> ws.frame(0xA, payload)
                    0xA -> Unit
                    0x0, 0x1, 0x2 -> {
                        if (opcode != 0) { messageOpcode = opcode; message.reset() }
                        message.write(payload)
                        if (message.size() > MAX_BODY) break
                        if (fin) {
                            val data = message.toByteArray()
                            message.reset()
                            if (messageOpcode == 0x1) handler.onText(ws, String(data, Charsets.UTF_8)) else handler.onBinary(ws, data)
                        }
                    }
                }
            }
        } catch (_: IOException) {
        } finally {
            ws.close()
            handler.onClose(ws)
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) throw IOException("Stream ended")
            read += n
        }
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"; 204 -> "No Content"; 302 -> "Found"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; else -> "Error"
    }

    companion object {
        private const val TAG = "MiniHttpServer"
        private const val MAX_BODY = 25L * 1024 * 1024

        fun quote(s: String): String = kotlinx.serialization.json.JsonPrimitive(s).toString()
    }
}
