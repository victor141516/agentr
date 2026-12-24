package com.agentr.device

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import com.agentr.core.settings.AuthMethod
import com.agentr.graph
import com.agentr.llm.Endpoints
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.FileNotFoundException

/**
 * What command-line programs on the phone may ask Agentr for (docs/transcribe.md), only from the ADB shell or root:
 *
 *     content read --uri content://com.agentr.shell/claude-voice
 *
 * `claude-voice` answers a JSON with the address of Claude's dictation service and the headers to use it with the
 * signed-in account: a short-lived access token, never the refresh token. `?refresh=1` renews it first (after a 401).
 */
class ShellBridge : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val uid = Binder.getCallingUid()
        if (uid != SHELL_UID && uid != ROOT_UID) throw SecurityException("Only the ADB shell or root may use this")
        if (mode != "r" || uri.path != "/claude-voice") throw FileNotFoundException("Unknown request: $uri")
        val answer = claudeVoice(refresh = uri.getQueryParameter("refresh") == "1")
        // A few hundred bytes: they fit in the pipe's buffer, so writing before anyone reads does not block.
        val (read, write) = ParcelFileDescriptor.createPipe()
        ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(answer.toByteArray()) }
        return read
    }

    private fun claudeVoice(refresh: Boolean): String {
        val graph = context!!.graph
        val json = try {
            val headers = runBlocking { graph.auth.headers(AuthMethod.CLAUDE_OAUTH, forceRefresh = refresh) }.filterKeys { it in HEADERS }
            // If the token ever shows up in a tool result, neither the agent nor the AI provider gets it.
            headers["Authorization"]?.removePrefix("Bearer ")?.let { graph.secrets.alsoHide("AGENTR_CLAUDE_TOKEN", it) }
            buildJsonObject {
                put("url", Endpoints(graph.settings.current).claudeVoiceStream)
                putJsonObject("headers") { headers.forEach { (k, v) -> put(k, v) } }
            }
        } catch (e: Exception) {
            buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
        }
        return json.toString()
    }

    override fun getType(uri: Uri): String = "application/json"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

    private companion object {
        const val ROOT_UID = 0
        const val SHELL_UID = 2000
        val HEADERS = setOf("Authorization", "User-Agent", "x-app")
    }
}
