package com.agentr.tools.files

import android.webkit.MimeTypeMap
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolImages
import com.agentr.tools.ToolOutput
import com.agentr.tools.ToolRisk
import com.agentr.tools.bool
import com.agentr.tools.fail
import com.agentr.tools.formatBytes
import com.agentr.tools.formatTime
import com.agentr.tools.int
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.resolvePath
import com.agentr.tools.schema
import com.agentr.tools.sharedStorageRoot
import com.agentr.tools.str
import com.agentr.tools.tool
import com.agentr.tools.withNote
import java.io.File
import java.io.IOException
import java.util.Locale

fun fileTools(): List<AgentTool> = listOf(
    listFiles, readFile, writeFile, editFile, deleteFile, moveFile, copyFile, makeDirectory, searchFiles, fileInfo, shareFile,
)

internal val FILES = ToolCategory.FILES

internal const val PATH_HELP = "Absolute path, or relative to shared storage (/storage/emulated/0)"

internal const val VIA_SHELL_NOTE = "(accessed through Shizuku/root because the app itself cannot reach this path)"

private const val MAX_READ_BYTES = 40L * 1024 * 1024

// ---- Helpers ----------------------------------------------------------------------------------

/** Path without trailing slash ("/" stays "/"). */
internal fun norm(path: String) = path.trimEnd('/').ifEmpty { "/" }

/** A resolved path argument, the backend that can reach it and its current state ([entry] is null when it does not exist). */
internal class Target(val file: File, val note: String?, val fs: Fs, val entry: FsEntry?) {
    val path: String get() = norm(file.absolutePath)
    /** Note for the model: Shizuku was used, or the resolver's note about storage access. */
    val info: String? get() = if (fs.viaShell) VIA_SHELL_NOTE else note
    fun err(message: String): Nothing = fail(message + (if (fs.viaShell) "" else note?.let { " $it" }.orEmpty()))
}

internal suspend fun ToolContext.target(path: String?, forWrite: Boolean = false): Target {
    val (file, note) = resolvePath(path)
    return io {
        val fs = fsFor(file, forWrite)
        Target(file, note, fs, runCatching { fs.stat(norm(file.absolutePath)) }.getOrNull())
    }
}

internal suspend fun ToolContext.existing(path: String?, forWrite: Boolean = false): Target =
    target(path, forWrite).also { if (it.entry == null) it.err("'${it.file.path}' does not exist.") }

/** Runs [op] with [fs]; when the app's own access fails with an I/O error it is retried through Shizuku/root if available. */
internal suspend fun <T> ToolContext.withFallback(fs: Fs, op: suspend (Fs) -> T): T = try {
    op(fs)
} catch (e: IOException) {
    val shell = if (fs.viaShell) null else shellFs()
    if (shell == null) throw e else op(shell)
}

internal fun mimeOf(file: File): String? =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))

internal fun isProtectedRoot(file: File): Boolean {
    val path = file.absoluteFile.normalize().path
    return path == "/" || path == sharedStorageRoot.path || path == "/storage" || path == "/sdcard" || path == "/data"
}

/** Glob (with * and ?) when it contains wildcards, otherwise a case-insensitive substring. */
internal fun nameMatcher(pattern: String): (String) -> Boolean {
    if ('*' !in pattern && '?' !in pattern) return { it.contains(pattern, ignoreCase = true) }
    val regex = Regex(
        pattern.map { ch ->
            when (ch) {
                '*' -> ".*"
                '?' -> "."
                else -> Regex.escape(ch.toString())
            }
        }.joinToString(""),
        RegexOption.IGNORE_CASE,
    )
    return { regex.matches(it) }
}

private fun describe(e: FsEntry, items: Int?): String =
    if (e.isDir) "${e.name}/ (${items?.let { "$it items, " }.orEmpty()}modified ${formatTime(e.modified)})"
    else "${e.name} (${formatBytes(e.size)}, modified ${formatTime(e.modified)})"

// ---- Tools ------------------------------------------------------------------------------------

private val listFiles = tool(
    name = "list_files",
    title = "Listar archivos",
    category = FILES,
    description = "List the contents of a folder (names, sizes, modification dates; folders end with '/'). Use 'depth' to include subfolders. Defaults to the root of shared storage.",
    parameters = schema {
        string("path", "$PATH_HELP; default is the storage root")
        integer("depth", "How many levels of subfolders to expand (0 = only this folder, max 5)")
        boolean("show_hidden", "Include entries whose name starts with '.'")
        integer("max_entries", "Maximum entries to return (default 300, max 2000)")
    },
    summary = { a -> "Listar ${a.str("path") ?: "almacenamiento"}" },
) { args ->
    val t = existing(args.str("path"))
    if (t.entry?.isDir != true) t.err("'${t.file.path}' is a file, not a folder. Use file_info or read_file.")
    val maxDepth = (args.int("depth") ?: 0).coerceIn(0, 5)
    val showHidden = args.bool("show_hidden") ?: false
    val cap = (args.int("max_entries") ?: 300).coerceIn(1, 2000)
    io {
        val entries = try {
            withFallback(t.fs) { it.walk(t.path, maxDepth, skipHidden = !showHidden) }
        } catch (e: IOException) {
            t.err("Could not list '${t.file.path}': ${e.message}")
        }
        val byParent = entries.groupBy { norm(it.parent) }
        val lines = mutableListOf<String>()
        var truncated = false
        fun print(dir: String, depth: Int) {
            val kids = byParent[dir].orEmpty().sortedWith(compareBy<FsEntry>({ !it.isDir }, { it.name.lowercase() }))
            for (k in kids) {
                if (lines.size >= cap) { truncated = true; return }
                val items = if (k.isDir && depth < maxDepth) byParent[norm(k.path)]?.size ?: 0 else null
                lines += "  ".repeat(depth) + describe(k, items)
                if (k.isDir && depth < maxDepth) print(norm(k.path), depth + 1)
            }
        }
        print(t.path, 0)
        val body = if (lines.isEmpty()) "(empty)" else lines.joinToString("\n")
        ok("${t.file.path}:\n$body" + if (truncated) "\n… truncated at $cap entries" else "").withNote(t.info)
    }
}

private val readFile = tool(
    name = "read_file",
    title = "Leer archivo",
    category = FILES,
    description = "Read a text file, optionally a range of lines. Lines are prefixed with their number and a tab (like cat -n); " +
        "the prefix is not part of the file, so leave it out of edit_file's old_string. Images are returned as an image you can " +
        "see (when vision is enabled). Binary files are reported, not dumped. Works on paths the app cannot reach (e.g. " +
        "/data/local/tmp) through Shizuku/root.",
    parameters = schema {
        string("path", PATH_HELP, required = true)
        integer("offset", "First line to read, 1-based (default 1)")
        integer("limit", "Maximum lines to read (default 500)")
        integer("max_chars", "Maximum characters returned (default 12000)")
        boolean("line_numbers", "Prefix each line with its number (default true)")
    },
    summary = { a -> "Leer ${a.str("path")}" },
) { args ->
    val t = existing(args.reqStr("path"))
    val e = t.entry!!
    if (e.isDir) t.err("'${t.file.path}' is a folder. Use list_files.")
    if (ToolImages.isImage(t.file)) {
        if (!settings.visionEnabled) {
            return@tool ok("'${t.file.path}' is an image (${formatBytes(e.size)}). Vision is disabled in Agentr's settings, so it cannot be shown.").withNote(t.info)
        }
        val local = if (!t.fs.viaShell) t.file else io {
            File(context.cacheDir, "view_${System.currentTimeMillis()}.${t.file.extension}").also { it.writeBytes(t.fs.read(t.path)) }
        }
        val image = try { ToolImages.prepare(context, local) } finally { if (local !== t.file) local.delete() }
        return@tool ToolOutput(
            "Image ${t.file.path} (${image.originalWidth}x${image.originalHeight}, ${formatBytes(e.size)}).",
            images = listOf(image.file),
        ).withNote(t.info)
    }
    if (e.size > MAX_READ_BYTES) t.err("'${t.file.path}' is too large (${formatBytes(e.size)}). Use run_shell with sed -n, head or tail.")
    val offset = (args.int("offset") ?: 1).coerceAtLeast(1)
    val limit = (args.int("limit") ?: 500).coerceIn(1, 100_000)
    val maxChars = (args.int("max_chars") ?: 12_000).coerceIn(100, 500_000)
    val numbered = args.bool("line_numbers") ?: true
    io {
        val bytes = try { withFallback(t.fs) { it.read(t.path) } } catch (ex: IOException) {
            t.err("Could not read '${t.file.path}': ${ex.message}")
        }
        if (looksBinary(bytes)) {
            return@io ok("'${t.file.path}' is a binary file (${mimeOf(t.file) ?: "unknown type"}, ${formatBytes(e.size)}); it cannot be shown as text.").withNote(t.info)
        }
        val all = bytes.decodeToString().split('\n').let { if (it.lastOrNull() == "") it.dropLast(1) else it }
        val out = StringBuilder()
        var lastLine = offset - 1
        var cut = false
        for (lineNo in offset..minOf(all.size, offset + limit - 1)) {
            val line = all[lineNo - 1].trimEnd('\r')
            if (numbered) out.append("%6d\t".format(lineNo))
            if (out.length + line.length + 1 > maxChars) {
                out.append(line, 0, (maxChars - out.length).coerceIn(0, line.length))
                cut = true
                break
            }
            out.append(line).append('\n')
            lastLine = lineNo
        }
        val range = if (all.isEmpty()) "empty file" else "lines $offset-${maxOf(lastLine, offset)} of ${all.size}"
        val suffix = if (cut) "\n… truncated at $maxChars characters; use offset to continue." else ""
        ok("${t.file.path} ($range):\n$out$suffix").withNote(t.info)
    }
}

private val writeFile = tool(
    name = "write_file",
    title = "Escribir archivo",
    category = FILES,
    description = "Write text to a file, creating it and its parent folders if needed. Overwrites by default (atomically: the old " +
        "content is never left half-written); set append to add to the end. To change part of an existing file use edit_file.",
    parameters = schema {
        string("path", PATH_HELP, required = true)
        string("content", "Text to write", required = true)
        boolean("append", "Append instead of overwriting")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "${if (a.bool("append") == true) "Añadir a" else "Escribir"} ${a.str("path")}" },
) { args ->
    val content = args.str("content") ?: fail("Missing required argument 'content'")
    val append = args.bool("append") ?: false
    val t = target(args.reqStr("path"), forWrite = true)
    if (t.entry?.isDir == true) t.err("'${t.file.path}' is a folder.")
    io {
        val bytes = content.toByteArray()
        try { withFallback(t.fs) { it.write(t.path, bytes, append) } } catch (e: IOException) {
            t.err("Could not write '${t.file.path}': ${e.message}")
        }
        ok("${if (append) "Appended" else "Wrote"} ${bytes.size} bytes to ${t.file.path}.").withNote(t.info)
    }
}
