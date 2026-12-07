package com.agentr.auth

import android.content.Context
import com.agentr.AppGraph
import com.agentr.core.AppJson
import com.agentr.llm.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Request

/**
 * Claude Code version the subscription (OAuth) requests identify as. Anthropic requires a minimum
 * Claude Code version for newer models, so the effective version is the highest of: the bundled pin,
 * the latest release published on npm (checked at most once a day) and any minimum learned from a
 * "version too old" rejection.
 */
class ClaudeCodeVersion(private val graph: AppGraph) {
    private val prefs = graph.app.getSharedPreferences("claude_code_version", Context.MODE_PRIVATE)

    val current: String
        get() = listOfNotNull(BUNDLED, prefs.getString(KEY_LATEST, null), prefs.getString(KEY_FLOOR, null))
            .maxWith(::compare)

    /** Refreshes the npm "latest" version when the cached one is older than a day; failures are ignored. */
    suspend fun refreshIfStale() {
        if (System.currentTimeMillis() - prefs.getLong(KEY_CHECKED_AT, 0) < DAY_MS) return
        prefs.edit().putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()
        val version = runCatching {
            withTimeoutOrNull(5_000) {
                graph.http.await(Request.Builder().url(NPM_DIST_TAGS).get().build()).use { r ->
                    if (!r.isSuccessful) return@use null
                    (AppJson.parseToJsonElement(r.body.string()).jsonObject["latest"] as? JsonPrimitive)?.contentOrNull
                }
            }
        }.getOrNull()
        if (version != null && VERSION.matches(version)) prefs.edit().putString(KEY_LATEST, version).apply()
    }

    /**
     * Learns the minimum version named in a rejection such as "use version 2.1.280 or later".
     * Returns true when the effective version went up (the request is worth retrying).
     */
    fun learnFromError(message: String): Boolean {
        if (!VERSION_ERROR.containsMatchIn(message)) return false
        val required = VERSION_IN_TEXT.findAll(message).map { it.value }.maxWithOrNull(::compare) ?: return false
        val before = current
        if (compare(required, before) <= 0) return false
        prefs.edit().putString(KEY_FLOOR, required).apply()
        return true
    }

    companion object {
        /** Latest release when this build was made; npm and learned floors can only raise it. */
        const val BUNDLED = "2.1.337"
        private const val NPM_DIST_TAGS = "https://registry.npmjs.org/-/package/@anthropic-ai/claude-code/dist-tags"
        private const val KEY_LATEST = "npm_latest"
        private const val KEY_FLOOR = "learned_floor"
        private const val KEY_CHECKED_AT = "checked_at"
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        private val VERSION = Regex("^\\d+\\.\\d+\\.\\d+$")
        private val VERSION_IN_TEXT = Regex("\\b\\d+\\.\\d+\\.\\d+\\b")
        private val VERSION_ERROR = Regex("version|claude_code_version", RegexOption.IGNORE_CASE)

        fun compare(a: String, b: String): Int {
            val x = a.split('.').map { it.toIntOrNull() ?: 0 }
            val y = b.split('.').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(x.size, y.size)) {
                val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return 0
        }
    }
}
