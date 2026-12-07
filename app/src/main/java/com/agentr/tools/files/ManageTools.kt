package com.agentr.tools.files

import android.graphics.BitmapFactory
import com.agentr.tools.ToolImages
import com.agentr.tools.ToolRisk
import com.agentr.tools.bool
import com.agentr.tools.formatBytes
import com.agentr.tools.formatTime
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import com.agentr.tools.withNote
import java.io.File
import java.io.IOException

/** Destination path; an existing folder means "into that folder". */
private suspend fun com.agentr.tools.ToolContext.destination(source: Target, path: String): Target {
    val dest = target(path, forWrite = true)
    if (dest.entry?.isDir != true) return dest
    return target(File(dest.file, source.file.name).path, forWrite = true)
}

/** Shell backend if either side needs it, so one backend can reach both paths. */
private fun pick(a: Target, b: Target): Fs = if (b.fs.viaShell) b.fs else a.fs

internal val deleteFile = tool(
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
    val t = existing(args.reqStr("path"), forWrite = true)
    if (isProtectedRoot(t.file)) t.err("Refusing to delete '${t.file.path}'.")
    val recursive = args.bool("recursive") ?: false
    io {
        if (t.entry!!.isDir && !recursive) {
            val children = runCatching { t.fs.walk(t.path, 0, skipHidden = false) }.getOrDefault(emptyList())
            if (children.isNotEmpty()) t.err("'${t.file.path}' is not empty; pass recursive=true to delete it with its contents.")
        }
        try { withFallback(t.fs) { it.delete(t.path, recursive) } } catch (e: IOException) {
            t.err("Could not delete '${t.file.path}': ${e.message}")
        }
        if (runCatching { t.fs.stat(t.path) }.getOrNull() != null) t.err("Could not delete '${t.file.path}' (no permission or in use).")
        ok("Deleted ${t.file.path}.").withNote(t.info)
    }
}

internal val moveFile = tool(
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
    val src = existing(args.reqStr("source"), forWrite = true)
    val dst = destination(src, args.reqStr("destination"))
    val overwrite = args.bool("overwrite") ?: false
    if (isProtectedRoot(src.file)) src.err("Refusing to move '${src.file.path}'.")
    io {
        val fs = pick(src, dst)
        if (dst.entry != null) {
            if (!overwrite) dst.err("'${dst.file.path}' already exists; pass overwrite=true to replace it.")
            runCatching { withFallback(fs) { it.delete(dst.path, true) } }
        }
        try { withFallback(fs) { it.move(src.path, dst.path) } } catch (e: IOException) {
            src.err("Could not move '${src.file.path}' to '${dst.file.path}': ${e.message}")
        }
        ok("Moved ${src.file.path} → ${dst.file.path}.").withNote(if (fs.viaShell) VIA_SHELL_NOTE else src.note ?: dst.note)
    }
}

internal val copyFile = tool(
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
    val src = existing(args.reqStr("source"))
    val dst = destination(src, args.reqStr("destination"))
    val overwrite = args.bool("overwrite") ?: false
    io {
        if (dst.entry != null && !overwrite) dst.err("'${dst.file.path}' already exists; pass overwrite=true to replace it.")
        val fs = pick(src, dst)
        try { withFallback(fs) { it.copy(src.path, dst.path) } } catch (e: IOException) {
            src.err("Could not copy '${src.file.path}' to '${dst.file.path}': ${e.message}")
        }
        ok("Copied ${src.file.path} → ${dst.file.path}.").withNote(if (fs.viaShell) VIA_SHELL_NOTE else src.note ?: dst.note)
    }
}

internal val makeDirectory = tool(
    name = "make_directory",
    title = "Crear carpeta",
    category = FILES,
    description = "Create a folder, including missing parent folders.",
    parameters = schema { string("path", PATH_HELP, required = true) },
    summary = { a -> "Crear carpeta ${a.str("path")}" },
) { args ->
    val t = target(args.reqStr("path"), forWrite = true)
    io {
        when {
            t.entry?.isDir == true -> ok("'${t.file.path}' already exists.")
            t.entry != null -> t.err("'${t.file.path}' exists and is a file.")
            else -> {
                try { withFallback(t.fs) { it.mkdirs(t.path) } } catch (e: IOException) {
                    t.err("Could not create '${t.file.path}': ${e.message}")
                }
                ok("Created ${t.file.path}.").withNote(t.info)
            }
        }
    }
}

internal val fileInfo = tool(
    name = "file_info",
    title = "Información de archivo",
    category = FILES,
    description = "Get details about a file or folder: type, size (total for folders), item count, modification date, MIME type and image dimensions.",
    parameters = schema { string("path", PATH_HELP, required = true) },
    summary = { a -> "Información de ${a.str("path")}" },
) { args ->
    val t = existing(args.reqStr("path"))
    val e = t.entry!!
    io {
        ok(buildString {
            appendLine("Path: ${t.path}")
            if (e.isDir) {
                val all = runCatching { withFallback(t.fs) { it.walk(t.path, 50, skipHidden = false) } }.getOrDefault(emptyList())
                appendLine("Type: folder")
                appendLine("Direct items: ${all.count { norm(it.parent) == t.path }}")
                appendLine("Total items: ${all.size}")
                appendLine("Total size: ${formatBytes(all.filter { !it.isDir }.sumOf { it.size })}")
            } else {
                appendLine("Type: file")
                appendLine("Size: ${formatBytes(e.size)} (${e.size} bytes)")
                appendLine("MIME: ${mimeOf(t.file) ?: "unknown"}")
                if (ToolImages.isImage(t.file) && !t.fs.viaShell) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(t.path, bounds)
                    if (bounds.outWidth > 0) appendLine("Image: ${bounds.outWidth}x${bounds.outHeight}")
                }
            }
            appendLine("Modified: ${formatTime(e.modified)}")
            appendLine("Hidden: ${e.hidden}")
            append("Accessed by: ${if (t.fs.viaShell) "Shizuku/root" else "the app"}")
        }).withNote(t.info)
    }
}
