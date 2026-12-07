package com.agentr.llm

import com.agentr.core.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

val JSON_MEDIA = "application/json".toMediaType()

fun JsonObject.toBody(): RequestBody = toString().toRequestBody(JSON_MEDIA)

data class SseEvent(val event: String?, val data: String)

/** Executes the call off the main thread; cancels the HTTP call when the coroutine is cancelled. */
suspend fun OkHttpClient.await(request: Request): Response = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(LlmException(networkMessage(e), retryable = true))
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, r, _ -> r.close() }
        }
    })
}

private fun networkMessage(e: IOException) = "Error de red: ${e.message ?: e.javaClass.simpleName}"

/** Streams Server-Sent Events from [request]; HTTP errors become [LlmException]. */
fun OkHttpClient.sse(request: Request, onResponse: (Response) -> Unit = {}): Flow<SseEvent> = callbackFlow {
    val response = await(request)
    onResponse(response)
    if (!response.isSuccessful) {
        val body = response.body.string()
        response.close()
        throw httpError(response, body)
    }
    // Blocking reads ignore coroutine cancellation: closing the response unblocks them.
    val closer = launch { try { awaitCancellation() } finally { response.close() } }
    try {
        val source = response.body.source()
        var event: String? = null
        val data = StringBuilder()
        while (true) {
            val line = try {
                source.readUtf8Line()
            } catch (e: IOException) {
                throw LlmException(networkMessage(e), retryable = true)
            } ?: break
            when {
                line.isEmpty() -> {
                    if (data.isNotEmpty()) send(SseEvent(event, data.toString()))
                    event = null
                    data.setLength(0)
                }
                line.startsWith(":") -> Unit
                line.startsWith("event:") -> event = line.substring(6).trim()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substring(5).removePrefix(" "))
                }
            }
        }
        if (data.isNotEmpty()) send(SseEvent(event, data.toString()))
    } finally {
        closer.cancel()
        response.close()
    }
    close()
    awaitClose()
}.flowOn(Dispatchers.IO)

/** Maps an HTTP error response to a readable [LlmException]. */
fun httpError(response: Response, body: String): LlmException {
    val code = response.code
    val detail = runCatching {
        val obj = AppJson.parseToJsonElement(body).jsonObject
        val err = obj["error"]
        when {
            err is JsonObject -> err["message"]?.jsonPrimitive?.contentOrNull
            err != null -> err.jsonPrimitive.contentOrNull
            else -> obj["detail"]?.let { (it as? JsonObject)?.toString() ?: it.jsonPrimitive.contentOrNull }
                ?: obj["message"]?.jsonPrimitive?.contentOrNull
        }
    }.getOrNull() ?: body.take(300).ifBlank { response.message }
    val retryAfter = response.header("retry-after")?.toDoubleOrNull()?.let { (it * 1000).toLong() }
    val prefix = when (code) {
        401 -> "Credenciales rechazadas (401)"
        403 -> "Acceso denegado (403)"
        404 -> "No encontrado (404)"
        429 -> "Límite de uso alcanzado (429)"
        in 500..599 -> "Error del servidor ($code)"
        else -> "Error HTTP $code"
    }
    return LlmException(
        "$prefix: $detail",
        status = code,
        retryable = code == 429 || code == 408 || code == 409 || code >= 500,
        unauthorized = code == 401,
        retryAfterMs = retryAfter,
    )
}
