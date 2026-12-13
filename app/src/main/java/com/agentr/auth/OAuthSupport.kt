package com.agentr.auth

import android.util.Base64
import com.agentr.core.AppJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

internal object Pkce {
    private val random = SecureRandom()

    fun randomToken(bytes: Int = 32): String = ByteArray(bytes).also(random::nextBytes).b64url()

    fun challenge(verifier: String): String = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()).b64url()

    private fun ByteArray.b64url() = Base64.encodeToString(this, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}

internal object Jwt {
    /** Decoded payload of a JWT, or null when [token] is not a JWT. */
    fun claims(token: String?): JsonObject? {
        val payload = token?.split('.')?.getOrNull(1) ?: return null
        return runCatching {
            AppJson.parseToJsonElement(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))).jsonObject
        }.getOrNull()
    }
}

internal fun parseQuery(query: String?): Map<String, String> = query.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
    val k = it.substringBefore('=')
    val v = it.substringAfter('=', "")
    URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
}

/**
 * One-shot loopback HTTP server receiving the OAuth redirect (`/auth/callback?code=…&state=…`).
 * The phone's browser reaches it at http://localhost:<port> because the app process is alive.
 */
internal class LoopbackServer private constructor(private val socket: ServerSocket, private val callbackPath: String) {
    val port: Int get() = socket.localPort
    private val result = CompletableDeferred<Map<String, String>>()

    private fun start() = thread(name = "oauth-loopback", isDaemon = true) {
        try {
            while (!result.isCompleted) {
                socket.accept().use { client ->
                    if (!client.inetAddress.isLoopbackAddress) return@use
                    val reader = client.getInputStream().bufferedReader()
                    val requestLine = reader.readLine().orEmpty()
                    val target = requestLine.split(' ').getOrNull(1).orEmpty()
                    val uri = runCatching { URI("http://localhost$target") }.getOrNull()
                    val isCallback = uri?.path == callbackPath
                    val params = if (isCallback) parseQuery(uri?.rawQuery) else emptyMap()
                    val ok = params["code"] != null
                    val html = page(
                        if (ok) "Sesión iniciada" else "No se pudo iniciar sesión",
                        if (ok) "Ya puedes volver a Agentr." else (params["error_description"] ?: params["error"] ?: "Falta el código de autorización."),
                        autoReturn = ok,
                    )
                    val body = html.toByteArray()
                    client.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                    if (isCallback) result.complete(params)
                }
            }
        } catch (_: SocketException) {
            // closed
        } finally {
            runCatching { socket.close() }
        }
    }

    suspend fun await(): Map<String, String> = result.await()

    fun close() {
        result.cancel()
        runCatching { socket.close() }
    }

    companion object {
        /** Binds the first free port among [ports]; wildcard so both 127.0.0.1 and ::1 work (non-loopback clients are ignored). */
        suspend fun open(ports: List<Int>, callbackPath: String = "/auth/callback"): LoopbackServer = withContext(Dispatchers.IO) {
            var last: Exception? = null
            for (p in ports) {
                try {
                    return@withContext LoopbackServer(ServerSocket(p, 4), callbackPath).also { it.start() }
                } catch (e: Exception) {
                    last = e
                }
            }
            throw IllegalStateException("No se pudo abrir el puerto local para el inicio de sesión", last)
        }

        private const val RETURN_URL = "intent://open#Intent;scheme=agentr;package=com.agentr;end"

        private fun page(title: String, message: String, autoReturn: Boolean) = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$title</title><style>body{font-family:sans-serif;display:flex;align-items:center;justify-content:center;
            height:90vh;margin:0;background:#f5f2fa;color:#1d1b20}div{text-align:center;padding:24px}h1{font-size:22px}</style>
            </head><body><div><h1>$title</h1><p>$message</p><p><a href="$RETURN_URL" style="display:inline-block;padding:12px 24px;border-radius:24px;background:#6750a4;color:#fff;text-decoration:none">Volver a Agentr</a></p></div>
            ${if (autoReturn) "<script>setTimeout(function(){location.href='$RETURN_URL'},300)</script>" else ""}
            </body></html>
        """.trimIndent()
    }
}
