package com.agentr.tools.files

import android.graphics.BitmapFactory
import android.webkit.MimeTypeMap
import com.agentr.tools.AgentTool
import com.agentr.tools.ResolvedPath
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.Locale

fun fileTools(): List<AgentTool> = listOf(
    listFiles, readFile, writeFile, deleteFile, moveFile, copyFile, makeDirectory, searchFiles, fileInfo,
)

private val FILES = ToolCategory.FILES

private const val PATH_HELP = "Absolute path, or relative to shared storage (/storage/emulated/0)"

// ---- Helpers ----------------------------------------------------------------------------------

private fun ToolContext.existing(path: String?): ResolvedPath {
    val resolved = resolvePath(path)
    if (!resolved.file.exists()) fail("'${resolved.file.path}' does not exist." + (resolved.note?.let { " $it" }.orEmpty()))
    return resolved
}

private fun mimeOf(file: File): String? =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))

/** Heuristic: NUL bytes or many control characters in the first 8 KB. */
private fun looksBinary(file: File): Boolean {
    val buffer = ByteArray(8192)
    val n = file.inputStream().use { it.read(buffer) }
    if (n <= 0) return false
    var control = 0
    for (i in 0 until n) {
        val b = buffer[i].toInt() and 0xFF
        if (b == 0) return true
        if (b < 9 || b in 14..31) control++
    }
    return control > n / 10
}

private fun describe(file: File): String =
    if (file.isDirectory) "${file.name}/ (${file.list()?.size ?: "?"} items, modified ${formatTime(file.lastModified())})"
    else "${file.name} (${formatBytes(file.length())}, modified ${formatTime(file.lastModified())})"

private fun isProtectedRoot(file: File): Boolean {
    val path = file.absoluteFile.normalize().path
    return path == "/" || path == sharedStorageRoot.path || path == "/storage" || path == "/sdcard"
}

/** Glob (with * and ?) when it contains wildcards, otherwise a case-insensitive substring. */
private fun nameMatcher(pattern: String): (String) -> Boolean {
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

private fun copyInto(source: File, target: File, overwrite: Boolean) {
    if (!source.copyRecursively(target, overwrite)) throw IOException("copy failed")
}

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
    val (dir, note) = existing(args.str("path"))
    if (!dir.isDirectory) fail("'${dir.path}' is a file, not a folder. Use file_info or read_file.")
    val maxDepth = (args.int("depth") ?: 0).coerceIn(0, 5)
    val showHidden = args.bool("show_hidden") ?: false
    val cap = (args.int("max_entries") ?: 300).coerceIn(1, 2000)
    io {
        val lines = mutableListOf<String>()
        var truncated = false
        suspend fun walk(folder: File, depth: Int) {
            currentCoroutineContext().ensureActive()
            val children = folder.listFiles() ?: run {
                lines += "${"  ".repeat(depth)}(cannot read ${folder.name})"
                return
            }
            children.filter { showHidden || !it.isHidden }
                .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
                .forEach { child ->
                    if (lines.size >= cap) { truncated = true; return }
                    lines += "  ".repeat(depth) + describe(child)
                    if (child.isDirectory && depth < maxDepth) walk(child, depth + 1)
                }
        }
        walk(dir, 0)
        val header = "${dir.path}:"
        val body = if (lines.isEmpty()) "(empty)" else lines.joinToString("\n")
        ok("$header\n$body" + if (truncated) "\n… truncated at $cap entries" else "").withNote(note)
    }
}

private val readFile = tool(
    name = "read_file",
    title = "Leer archivo",
    category = FILES,
    description = "Read a text file, optionally a range of lines. Images are returned as an image you can see (when vision is enabled). Binary files are reported, not dumped.",
    parameters = schema {
        string("path", PATH_HELP, required = true)
        integer("offset", "First line to read, 1-based (default 1)")
        integer("limit", "Maximum lines to read (default 500)")
        integer("max_chars", "Maximum characters returned (default 20000)")
    },
    summary = { a -> "Leer ${a.str("path")}" },
) { args ->
    val (file, note) = existing(args.reqStr("path"))
    if (file.isDirectory) fail("'${file.path}' is a folder. Use list_files.")
    if (ToolImages.isImage(file)) {
        if (!settings.visionEnabled) {
            return@tool ok("'${file.path}' is an image (${formatBytes(file.length())}). Vision is disabled in Agentr's settings, so it cannot be shown.").withNote(note)
        }
        val image = ToolImages.prepare(context, file)
        return@tool ToolOutput(
            "Image ${file.path} (${image.originalWidth}x${image.originalHeight}, ${formatBytes(file.length())}).",
            images = listOf(image.file),
        ).withNote(note)
    }
    val offset = (args.int("offset") ?: 1).coerceAtLeast(1)
    val limit = (args.int("limit") ?: 500).coerceIn(1, 100_000)
    val maxChars = (args.int("max_chars") ?: 20_000).coerceIn(100, 500_000)
    io {
        if (looksBinary(file)) {
            return@io ok("'${file.path}' is a binary file (${mimeOf(file) ?: "unknown type"}, ${formatBytes(file.length())}); it cannot be shown as text.").withNote(note)
        }
        val out = StringBuilder()
        var lineNo = 0
        var lastLine = offset - 1
        var cut = false
        file.bufferedReader().useLines { lines ->
            for (line in lines) {
                lineNo++
                if (lineNo < offset || lineNo >= offset + limit || cut) continue
                if (out.length + line.length + 1 > maxChars) {
                    out.append(line, 0, (maxChars - out.length).coerceIn(0, line.length))
                    cut = true
                    continue
                }
                out.append(line).append('\n')
                lastLine = lineNo
            }
        }
        val range = if (lineNo == 0) "empty file" else "lines $offset-${maxOf(lastLine, offset)} of $lineNo"
        val suffix = if (cut) "\n… truncated at $maxChars characters; use offset to continue." else ""
        ok("${file.path} ($range):\n$out$suffix").withNote(note)
    }
}

private val writeFile = tool(
    name = "write_file",
    title = "Escribir archivo",
    category = FILES,
    description = "Write text to a file, creating it and its parent folders if needed. Overwrites by default; set append to add to the end.",
    parameters = schema {
        string("path", PATH_HELP, required = true)
        string("content", "Text to write", required = true)
        boolean("append", "Append instead of overwriting")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "${if (a.bool("append") == true) "Añadir a" else "Escribir"} ${a.str("path")}" },
) { args ->
    val (file, note) = resolvePath(args.reqStr("path"))
    val content = args.str("content") ?: fail("Missing required argument 'content'")
    val append = args.bool("append") ?: false
    if (file.isDirectory) fail("'${file.path}' is a folder.")
    io {
        try {
            file.parentFile?.mkdirs()
            if (append) file.appendText(content) else file.writeText(content)
        } catch (e: IOException) {
            fail("Could not write '${file.path}': ${e.message}" + (note?.let { " $it" }.orEmpty()))
        }
        ok("${if (append) "Appended" else "Wrote"} ${content.toByteArray().size} bytes to ${file.path}.").withNote(note)
    }
}

private val deleteFile = tool(
    name = "delete_file",
    title = "Eliminar archivo",
    category = FILES,
    description = "Delete a file, or a folder (non-empty folders need recursive=true). This cannot be undone.",
    parameters = schema {
        string("path", PATH_HELP, required = true)
        boolean("recursive", "Delete a folder with all its contents")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Eliminar ${a.str("path")}" },
) { args ->
    val (file, note) = existing(args.reqStr("path"))
    if (isProtectedRoot(file)) fail("Refusing to delete '${file.path}'.")
    io {
        val deleted = when {
            !file.isDirectory -> file.delete()
            args.bool("recursive") == true -> file.deleteRecursively()
            !file.list().isNullOrEmpty() -> fail("'${file.path}' is not empty; pass recursive=true to delete it with its contents.")
            else -> file.delete()
        }
        if (!deleted) fail("Could not delete '${file.path}' (no permission or in use)." + (note?.let { " $it" }.orEmpty()))
        ok("Deleted ${file.path}.")
    }
}

/** Destination path; an existing folder means "into that folder". */
private fun ToolContext.destination(source: File, path: String): ResolvedPath {
    val dest = resolvePath(path)
    return if (dest.file.isDirectory) dest.copy(file = File(dest.file, source.name)) else dest
}

private val moveFile = tool(
    name = "move_file",
    title = "Mover archivo",
    category = FILES,
    description = "Move or rename a file or folder. If the destination is an existing folder the item is moved into it.",
    parameters = schema {
        string("source", PATH_HELP, required = true)
        string("destination", PATH_HELP, required = true)
        boolean("overwrite", "Replace the destination if it exists")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Mover ${a.str("source")} → ${a.str("destination")}" },
) { args ->
    val (source, note) = existing(args.reqStr("source"))
    val (target, targetNote) = destination(source, args.reqStr("destination"))
    val overwrite = args.bool("overwrite") ?: false
    if (isProtectedRoot(source)) fail("Refusing to move '${source.path}'.")
    io {
        if (target.exists()) {
            if (!overwrite) fail("'${target.path}' already exists; pass overwrite=true to replace it.")
            target.deleteRecursively()
        }
        target.parentFile?.mkdirs()
        if (!source.renameTo(target)) {
            try {
                copyInto(source, target, overwrite)
            } catch (e: IOException) {
                fail("Could not move '${source.path}' to '${target.path}': ${e.message}")
            }
            source.deleteRecursively()
        }
        ok("Moved ${source.path} → ${target.path}.").withNote(note ?: targetNote)
    }
}

private val copyFile = tool(
    name = "copy_file",
    title = "Copiar archivo",
    category = FILES,
    description = "Copy a file or folder (recursively). If the destination is an existing folder the copy is placed inside it.",
    parameters = schema {
        string("source", PATH_HELP, required = true)
        string("destination", PATH_HELP, required = true)
        boolean("overwrite", "Replace existing files at the destination")
    },
    summary = { a -> "Copiar ${a.str("source")} → ${a.str("destination")}" },
) { args ->
    val (source, note) = existing(args.reqStr("source"))
    val (target, targetNote) = destination(source, args.reqStr("destination"))
    val overwrite = args.bool("overwrite") ?: false
    io {
        if (target.exists() && !overwrite) fail("'${target.path}' already exists; pass overwrite=true to replace it.")
        try {
            target.parentFile?.mkdirs()
            copyInto(source, target, overwrite)
        } catch (e: IOException) {
            fail("Could not copy '${source.path}' to '${target.path}': ${e.message}")
        }
        ok("Copied ${source.path} → ${target.path}.").withNote(note ?: targetNote)
    }
}

private val makeDirectory = tool(
    name = "make_directory",
    title = "Crear carpeta",
    category = FILES,
    description = "Create a folder, including missing parent folders.",
    parameters = schema { string("path", PATH_HELP, required = true) },
    summary = { a -> "Crear carpeta ${a.str("path")}" },
) { args ->
    val (dir, note) = resolvePath(args.reqStr("path"))
    io {
        when {
            dir.isDirectory -> ok("'${dir.path}' already exists.")
            dir.exists() -> fail("'${dir.path}' exists and is a file.")
            dir.mkdirs() -> ok("Created ${dir.path}.").withNote(note)
            else -> fail("Could not create '${dir.path}'." + (note?.let { " $it" }.orEmpty()))
        }
    }
}

private const val MAX_CONTENT_SCAN_BYTES = 2L * 1024 * 1024

private val searchFiles = tool(
    name = "search_files",
    title = "Buscar archivos",
    category = FILES,
    description = "Search for files and folders under a root folder by name (glob like '*.pdf' or a substring) and/or by text contained in text files (up to 2 MB each).",
    parameters = schema {
        string("root", "$PATH_HELP; default is the storage root")
        string("name", "Glob with * and ? (e.g. 'IMG_*.jpg') or case-insensitive substring of the name")
        string("content", "Case-insensitive text that text files must contain")
        integer("max_results", "Maximum results (default 50, max 500)")
        boolean("include_hidden", "Also search hidden files and folders")
    },
    summary = { a -> "Buscar archivos: ${a.str("name") ?: a.str("content").orEmpty()}" },
) { args ->
    val namePattern = args.str("name")?.takeIf { it.isNotBlank() }
    val content = args.str("content")?.takeIf { it.isNotBlank() }
    if (namePattern == null && content == null) fail("Provide 'name' and/or 'content'.")
    val (root, note) = existing(args.str("root"))
    val max = (args.int("max_results") ?: 50).coerceIn(1, 500)
    val hidden = args.bool("include_hidden") ?: false
    val matchesName = namePattern?.let(::nameMatcher)
    io {
        val results = mutableListOf<String>()
        val walk = root.walkTopDown().onEnter { it == root || hidden || !it.isHidden }
        for (file in walk) {
            currentCoroutineContext().ensureActive()
            if (file == root || (!hidden && file.isHidden)) continue
            if (matchesName != null && !matchesName(file.name)) continue
            if (content != null) {
                if (!file.isFile || file.length() > MAX_CONTENT_SCAN_BYTES || ToolImages.isImage(file)) continue
                val found = runCatching {
                    !looksBinary(file) && file.bufferedReader().useLines { lines -> lines.any { it.contains(content, ignoreCase = true) } }
                }.getOrDefault(false)
                if (!found) continue
            }
            results += if (file.isDirectory) "${file.path}/" else "${file.path} (${formatBytes(file.length())}, ${formatTime(file.lastModified())})"
            if (results.size >= max) break
        }
        val text = if (results.isEmpty()) "No matches under ${root.path}." else results.joinToString("\n") +
            if (results.size >= max) "\n… stopped at $max results" else ""
        ok(text).withNote(note)
    }
}

private val fileInfo = tool(
    name = "file_info",
    title = "Información de archivo",
    category = FILES,
    description = "Get details about a file or folder: type, size (total for folders), item count, modification date, MIME type, permissions and image dimensions.",
    parameters = schema { string("path", PATH_HELP, required = true) },
    summary = { a -> "Información de ${a.str("path")}" },
) { args ->
    val (file, note) = existing(args.reqStr("path"))
    io {
        ok(buildString {
            appendLine("Path: ${file.absolutePath}")
            if (file.isDirectory) {
                var count = 0
                var size = 0L
                for (f in file.walkTopDown()) {
                    currentCoroutineContext().ensureActive()
                    if (f == file) continue
                    count++
                    if (f.isFile) size += f.length()
                    if (count >= 100_000) break
                }
                appendLine("Type: folder")
                appendLine("Direct items: ${file.list()?.size ?: "unreadable"}")
                appendLine("Total items: $count${if (count >= 100_000) "+" else ""}")
                appendLine("Total size: ${formatBytes(size)}")
            } else {
                appendLine("Type: file")
                appendLine("Size: ${formatBytes(file.length())} (${file.length()} bytes)")
                appendLine("MIME: ${mimeOf(file) ?: "unknown"}")
                if (ToolImages.isImage(file)) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    if (bounds.outWidth > 0) appendLine("Image: ${bounds.outWidth}x${bounds.outHeight}")
                }
            }
            appendLine("Modified: ${formatTime(file.lastModified())}")
            appendLine("Hidden: ${file.isHidden}")
            append("Readable: ${file.canRead()}, writable: ${file.canWrite()}")
        }).withNote(note)
    }
}
