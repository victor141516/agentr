package com.agentr.agent

import android.content.Context
import java.io.File

/**
 * The agent's instructions as editable text files. The defaults ship in the APK (the .md files of assets/prompt); a file with the
 * same name in the app's private storage (filesDir/prompt/) overrides it, so the user or the agent can edit the
 * instructions without rebuilding. Private storage on purpose: other apps must not be able to rewrite them.
 *
 * Template syntax (a minimal Mustache subset):
 * - `{{name}}` inserts a value (empty when missing).
 * - `{{> file}}` inserts the file `file.md` of this folder, itself rendered as a template.
 * - `{{#flag}}…{{/flag}}` keeps its content when `flag` is truthy (true or a non-blank string); `{{^flag}}…{{/flag}}`
 *   when it is not.
 * - `{{! …}}` is a comment.
 * A line left empty by a block or a comment tag alone is dropped, so templates can be laid out one tag per line.
 */
object PromptTemplates {
    const val DIR = "prompt"
    private const val MAX_DEPTH = 8

    fun userDir(context: Context) = File(context.filesDir, DIR)

    /** Names (without .md) of every template, from the APK. */
    fun names(context: Context): List<String> =
        context.assets.list(DIR).orEmpty().filter { it.endsWith(".md") }.map { it.removeSuffix(".md") }.sorted()

    fun default(context: Context, name: String): String? =
        runCatching { context.assets.open("$DIR/$name.md").bufferedReader().use { it.readText() } }.getOrNull()

    fun isOverridden(context: Context, name: String) = File(userDir(context), "$name.md").isFile

    /** The user's copy when there is one, else the default. */
    fun read(context: Context, name: String): String =
        File(userDir(context), "$name.md").takeIf { it.isFile }?.readText() ?: default(context, name).orEmpty()

    fun save(context: Context, name: String, text: String) {
        userDir(context).mkdirs()
        File(userDir(context), "$name.md").writeText(text)
    }

    /** Back to the text shipped with the app. */
    fun reset(context: Context, name: String) = File(userDir(context), "$name.md").delete()

    fun render(context: Context, name: String, values: Map<String, Any?>): String =
        render(read(context, name), values, { read(context, it) }, 0).trim()

    private val TAG = Regex("""\{\{([#^/>!]?)\s*([^}]*?)\s*}}""")

    private fun truthy(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is String -> v.isNotBlank()
        is Collection<*> -> v.isNotEmpty()
        else -> true
    }

    private fun render(template: String, values: Map<String, Any?>, include: (String) -> String, depth: Int): String {
        if (depth > MAX_DEPTH) return ""
        val out = StringBuilder()
        var i = 0
        while (i < template.length) {
            val m = TAG.find(template, i)
            if (m == null) { out.append(template, i, template.length); break }
            out.append(template, i, m.range.first)
            val kind = m.groupValues[1]
            val key = m.groupValues[2]
            var next = m.range.last + 1
            when (kind) {
                "!" -> next = dropLineIfAlone(template, out, next)
                ">" -> out.append(render(include(key), values, include, depth + 1).trimEnd('\n'))
                "#", "^" -> {
                    val (body, after) = section(template, next, key)
                    if (truthy(values[key]) == (kind == "#")) out.append(render(body, values, include, depth + 1))
                    next = dropLineIfAlone(template, out, after)
                }
                "/" -> next = dropLineIfAlone(template, out, next) // stray closing tag
                else -> out.append(values[key]?.toString().orEmpty())
            }
            i = next
        }
        return out.toString()
    }

    /** The body of the section opened just before [from], and the index after its matching `{{/key}}`. */
    private fun section(template: String, from: Int, key: String): Pair<String, Int> {
        var depth = 1
        var i = from
        while (true) {
            val m = TAG.find(template, i) ?: return template.substring(from) to template.length
            if (m.groupValues[2] == key) {
                when (m.groupValues[1]) {
                    "#", "^" -> depth++
                    "/" -> if (--depth == 0) return template.substring(from, m.range.first) to m.range.last + 1
                }
            }
            i = m.range.last + 1
        }
    }

    /** When a tag stood alone on its line, skip the line break after it (and the indentation before it). */
    private fun dropLineIfAlone(template: String, out: StringBuilder, after: Int): Int {
        val lineStart = out.lastIndexOf("\n") + 1
        val before = out.substring(lineStart)
        val restEnd = template.indexOf('\n', after).let { if (it < 0) template.length else it }
        val rest = template.substring(after, restEnd)
        if (before.isNotBlank() || rest.isNotBlank()) return after
        out.setLength(lineStart)
        return if (restEnd < template.length) restEnd + 1 else restEnd
    }
}
