package com.agentr.tools.files

import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolRisk
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import com.agentr.tools.withNote
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

private const val MAX_EDIT_BYTES = 10L * 1024 * 1024
private const val SNIPPET_CONTEXT = 3
private const val SNIPPET_MAX_LINES = 40

private data class Edit(val old: String, val new: String, val all: Boolean)

private fun parseEdits(args: JsonObject): List<Edit> {
    val list = mutableListOf<Edit>()
    args.str("old_string")?.let {
        list += Edit(it, args.str("new_string") ?: fail("Missing 'new_string'."), args.bool("replace_all") ?: false)
    }
    (args["edits"] as? JsonArray)?.forEachIndexed { i, e ->
        val o = e as? JsonObject ?: fail("edits[$i] must be an object.")
        list += Edit(
            o.str("old_string") ?: fail("edits[$i]: missing 'old_string'."),
            o.str("new_string") ?: fail("edits[$i]: missing 'new_string'."),
            o.bool("replace_all") ?: false,
        )
    }
    if (list.isEmpty()) fail("Provide 'old_string' and 'new_string', or 'edits'.")
    return list
}

private fun countOf(text: String, s: String): Int {
    var n = 0
    var i = text.indexOf(s)
    while (i >= 0) { n++; i = text.indexOf(s, i + s.length) }
    return n
}

private fun squash(s: String) = s.replace(Regex("\\s+"), "")

/** Explains near misses so the model can fix old_string instead of guessing. */
private fun notFoundHint(text: String, old: String): String = when {
    text.contains(old, ignoreCase = true) -> " (a match exists with different letter case)"
    squash(old).isNotEmpty() && squash(text).contains(squash(old)) ->
        " (a match exists if whitespace is ignored: check indentation, tabs, spaces and line breaks; read_file the region first)"
    else -> ""
}

private class Applied(val text: String, val regions: List<Pair<Int, Int>>, val replacements: Int)

/** Applies all edits in memory; any failure throws before the file is touched. */
private fun applyEdits(original: String, edits: List<Edit>): Applied {
    var text = original
    val crlf = "\r\n" in original
    val regions = mutableListOf<Pair<Int, Int>>()
    var replacements = 0
    edits.forEachIndexed { i, e ->
        val label = if (edits.size > 1) "edits[$i]: " else ""
        if (e.old.isEmpty()) fail("${label}old_string is empty. Use write_file to create or overwrite a file.")
        var old = e.old
        var new = e.new
        if (crlf && old !in text && "\r\n" !in old) {
            old = old.replace("\n", "\r\n"); new = new.replace("\n", "\r\n")
        }
        if (old == new) fail("${label}old_string and new_string are identical.")
        val n = countOf(text, old)
        if (n == 0) fail("${label}old_string not found${notFoundHint(text, e.old)}. Nothing was changed.")
        if (n > 1 && !e.all) fail("${label}old_string appears $n times. Add surrounding lines to make it unique, or set replace_all=true. Nothing was changed.")
        val pos = text.indexOf(old)
        text = if (e.all) text.replace(old, new) else text.replaceFirst(old, new)
        // Shift regions recorded by earlier edits that lie after this change (approximation for replace_all).
        val delta = new.length - old.length
        for (r in regions.indices) if (regions[r].first > pos) regions[r] = regions[r].first + delta to regions[r].second
        regions += pos to new.length
        replacements += if (e.all) n else 1
    }
    return Applied(text, regions, replacements)
}

/** Edited regions as 0-based line ranges with context, merged when they overlap or touch. */
private fun lineRanges(text: String, regions: List<Pair<Int, Int>>, lastIndex: Int): List<IntRange> {
    val ranges = regions.map { (pos, len) ->
        val start = pos.coerceIn(0, text.length)
        val end = (pos + len).coerceIn(start, text.length)
        val first = text.substring(0, start).count { it == '\n' }
        val last = first + text.substring(start, end).count { it == '\n' }
        (first - SNIPPET_CONTEXT).coerceAtLeast(0)..minOf(last + SNIPPET_CONTEXT, lastIndex)
    }.sortedBy { it.first }
    val merged = mutableListOf<IntRange>()
    for (r in ranges) {
        val prev = merged.lastOrNull()
        if (prev != null && r.first <= prev.last + 1) merged[merged.lastIndex] = prev.first..maxOf(prev.last, r.last) else merged += r
    }
    return merged
}

/** Lines of [range] with 1-based numbers, like `cat -n`, capped at SNIPPET_MAX_LINES. */
private fun snippet(lines: List<String>, range: IntRange): String {
    val to = minOf(range.last, range.first + SNIPPET_MAX_LINES - 1)
    val body = (range.first..to).joinToString("\n") { "%6d\t%s".format(it + 1, lines[it].trimEnd('\r').ellipsize(300)) }
    return if (to < range.last) "$body\n     …" else body
}

private val editItemsSchema = buildJsonObject {
    put("type", "array")
    put("description", "Several edits applied in order, all or nothing. Each item: {old_string, new_string, replace_all?}")
    put("items", buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("old_string", buildJsonObject { put("type", "string") })
            put("new_string", buildJsonObject { put("type", "string") })
            put("replace_all", buildJsonObject { put("type", "boolean") })
        })
        put("required", JsonArray(listOf(JsonPrimitive("old_string"), JsonPrimitive("new_string"))))
    })
}

internal val editFile = tool(
    name = "edit_file",
    title = "Editar archivo",
    category = ToolCategory.FILES,
    description = "Edit part of a text file by exact string replacement, without rewriting the whole file. old_string must match the file " +
        "exactly (whitespace and indentation included) and be unique unless replace_all=true; include a few surrounding lines to make " +
        "it unique. Pass several changes in 'edits' (applied in order, all or nothing). Use new_string='' to delete. Prefer this over " +
        "write_file for changes to existing files. Returns only how many replacements were made; set show_result=true to also " +
        "get the edited regions with line numbers (to check indentation or context).",
    parameters = schema {
        string("path", "Absolute path, or relative to shared storage (/storage/emulated/0)", required = true)
        string("old_string", "Exact text to replace")
        string("new_string", "Replacement text (empty to delete)")
        boolean("replace_all", "Replace every occurrence instead of requiring a unique match")
        add("edits", false, editItemsSchema)
        boolean("show_result", "Also return the edited regions with line numbers (default false)")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Editar ${a.str("path")}" },
) { args ->
    val edits = parseEdits(args)
    val t = target(args.reqStr("path"), forWrite = true)
    val e = t.entry ?: t.err("'${t.file.path}' does not exist. Use write_file to create it.")
    if (e.isDir) t.err("'${t.file.path}' is a folder.")
    if (e.size > MAX_EDIT_BYTES) t.err("'${t.file.path}' is too large to edit (over 10 MB).")
    io {
        val bytes = try { withFallback(t.fs) { it.read(t.path) } } catch (ex: IOException) {
            t.err("Could not read '${t.file.path}': ${ex.message}")
        }
        if (looksBinary(bytes)) t.err("'${t.file.path}' looks like a binary file; it cannot be edited as text.")
        val applied = applyEdits(bytes.decodeToString(), edits)
        try { withFallback(t.fs) { it.write(t.path, applied.text.toByteArray(), append = false) } } catch (ex: IOException) {
            t.err("Could not write '${t.file.path}': ${ex.message}. Nothing was changed.")
        }
        ok(buildString {
            append("OK, ${applied.replacements} replacement(s) in ${edits.size} edit(s): ${t.file.path}")
            if (args.bool("show_result") == true) {
                val lines = applied.text.split('\n')
                lineRanges(applied.text, applied.regions, lines.lastIndex).forEach { append("\n\n").append(snippet(lines, it)) }
            }
        }).withNote(t.info)
    }
}
