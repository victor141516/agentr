package com.agentr.tools.files

import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolImages
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatBytes
import com.agentr.tools.formatTime
import com.agentr.tools.int
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import com.agentr.tools.withNote
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException

private const val MAX_SCAN_BYTES = 2L * 1024 * 1024
private const val MAX_LINE_CHARS = 300

/** Build output, caches and dependency folders: skipped unless include_ignored=true. */
private val IGNORED_DIRS = setOf(
    ".git", ".svn", ".hg", "build", "node_modules", ".gradle", ".idea", ".kotlin", "__pycache__",
    ".cache", ".venv", "venv", "dist", "target", ".next",
)

/** Prints the shown matches with [ctx] lines of context; ':' marks matching lines, '-' context, '--' gaps. */
private fun appendBlocks(out: StringBuilder, lines: List<String>, shown: List<Int>, ctx: Int, hits: Set<Int>) {
    var last = -1
    for (h in shown) {
        val from = maxOf(h - ctx, last + 1)
        val to = minOf(h + ctx, lines.lastIndex)
        if (last >= 0 && from > last + 1) out.append("  --\n")
        for (i in from..to) {
            out.append("  ").append(i + 1).append(if (i in hits) ": " else "- ")
                .append(lines[i].trimEnd('\r').ellipsize(MAX_LINE_CHARS)).append('\n')
        }
        last = maxOf(last, to)
    }
}

internal val searchFiles = tool(
    name = "search_files",
    title = "Buscar archivos",
    category = ToolCategory.FILES,
    description = "Search under a folder by file name and/or by text inside files (like grep -rn). With 'content' it returns the " +
        "matching lines grouped by file, as 'N: text' (context lines as 'N- text', gaps as '--'), with paths relative to root. " +
        "Without 'content' it lists matching files and folders. Skips binary files, files over 2 MB, hidden entries and " +
        "build/cache folders (.git, build, node_modules, .gradle…) unless asked. Use 'name' (e.g. '*.kt') to narrow the files searched.",
    parameters = schema {
        string("root", "Folder (or single file) to search: absolute path, or relative to shared storage; default is the storage root")
        string("name", "Only files whose name matches: glob with * and ? (e.g. '*.kt') or case-insensitive substring")
        string("content", "Text to find inside files (literal unless regex=true)")
        boolean("regex", "Treat 'content' as a regular expression (Java syntax)")
        boolean("case_sensitive", "Match letter case (default false)")
        integer("context_lines", "Lines shown before and after each match (default 0, max 10)")
        boolean("files_only", "With 'content': list only the matching files with their match counts")
        integer("max_results", "Maximum matching lines (or entries without 'content'); default 100, max 1000")
        integer("max_per_file", "Maximum matching lines shown per file (default 20)")
        boolean("include_hidden", "Also search hidden files and folders")
        boolean("include_ignored", "Also search build/cache folders (.git, build, node_modules, .gradle…)")
    },
    summary = { a -> "Buscar ${a.str("content")?.let { "«${it.ellipsize(40)}»" } ?: a.str("name").orEmpty()}" },
) { args ->
    val namePattern = args.str("name")?.takeIf { it.isNotBlank() }
    val content = args.str("content")?.takeIf { it.isNotEmpty() }
    if (namePattern == null && content == null) fail("Provide 'name' and/or 'content'.")
    val t = existing(args.str("root"))
    val caseSensitive = args.bool("case_sensitive") ?: false
    val regex: Regex? = content?.let { c ->
        val options = buildSet {
            if (args.bool("regex") != true) add(RegexOption.LITERAL)
            if (!caseSensitive) add(RegexOption.IGNORE_CASE)
        }
        try { Regex(c, options) } catch (e: IllegalArgumentException) { fail("Invalid regular expression: ${e.message}") }
    }
    val ctx = (args.int("context_lines") ?: 0).coerceIn(0, 10)
    val filesOnly = args.bool("files_only") ?: false
    val max = (args.int("max_results") ?: 100).coerceIn(1, 1000)
    val perFile = (args.int("max_per_file") ?: 20).coerceIn(1, 1000)
    val hidden = args.bool("include_hidden") ?: false
    val ignored = args.bool("include_ignored") ?: false
    val matchesName = namePattern?.let(::nameMatcher)
    io {
        val rootEntry = t.entry!!
        val base = if (rootEntry.isDir) t.path else norm(rootEntry.parent)
        fun rel(p: String) = if (p.startsWith("$base/")) p.removePrefix("$base/") else p
        val all = if (!rootEntry.isDir) listOf(rootEntry) else try {
            withFallback(t.fs) { it.walk(t.path, 40, skipHidden = !hidden, skipDirs = if (ignored) emptySet() else IGNORED_DIRS) }
        } catch (e: IOException) {
            t.err("Could not search '${t.file.path}': ${e.message}")
        }
        val candidates = all.filter { e ->
            (regex == null || !e.isDir) && (matchesName == null || matchesName(e.name))
        }

        val out = StringBuilder()
        var count = 0
        var files = 0
        var truncated = false
        var tooBig = 0
        var unreadable = 0
        if (regex == null) {
            for (e in candidates) {
                if (count >= max) { truncated = true; break }
                out.append(if (e.isDir) "${rel(e.path)}/" else "${rel(e.path)} (${formatBytes(e.size)}, ${formatTime(e.modified)})").append('\n')
                count++
            }
        } else {
            val scan = candidates.filter { e ->
                when {
                    ToolImages.isImage(File(e.path)) -> false
                    e.size > MAX_SCAN_BYTES -> { tooBig++; false }
                    else -> true
                }
            }
            scanning@ for (chunk in scan.chunked(200)) {
                currentCoroutineContext().ensureActive()
                val contents = withFallback(t.fs) { it.readMany(chunk) }
                for (e in chunk) {
                    if (count >= max) { truncated = true; break@scanning }
                    val bytes = contents[e.path] ?: run { unreadable++; null } ?: continue
                    if (looksBinary(bytes)) continue
                    val lines = bytes.decodeToString().split('\n').let { if (it.lastOrNull() == "") it.dropLast(1) else it }
                    val hits = lines.indices.filter { regex.containsMatchIn(lines[it]) }
                    if (hits.isEmpty()) continue
                    files++
                    if (filesOnly) {
                        out.append(rel(e.path)).append(" (").append(hits.size).append(")\n")
                        count++
                        continue
                    }
                    val shown = hits.take(minOf(perFile, max - count))
                    out.append(rel(e.path)).append('\n')
                    appendBlocks(out, lines, shown, ctx, hits.toHashSet())
                    if (hits.size > shown.size) out.append("  … ${hits.size - shown.size} more match(es) in this file\n")
                    count += shown.size
                }
            }
        }
        val root = t.file
        val note = t.info

        val notes = buildList {
            if (truncated) add("Stopped at $max results: narrow the search (name, root) or raise max_results.")
            if (tooBig > 0) add("$tooBig file(s) over 2 MB were not searched.")
            if (unreadable > 0) add("$unreadable file(s) could not be read (no permission?).")
            if (!ignored && regex != null) add("Build/cache folders and hidden entries were skipped (include_ignored / include_hidden).")
        }.joinToString("\n")
        if (count == 0) return@io ok("No matches under ${root.path}.${if (notes.isEmpty()) "" else "\n$notes"}").withNote(note)
        val header = when {
            regex == null -> "$count match(es) under ${root.path}:"
            filesOnly -> "$files file(s) match under ${root.path}:"
            else -> "$count matching line(s) in $files file(s) under ${root.path}:"
        }
        ok("$header\n${out.toString().trimEnd()}${if (notes.isEmpty()) "" else "\n\n$notes"}").withNote(note)
    }
}
