package com.agentr.tools.files

import android.content.Context
import com.agentr.tools.ToolOutput
import com.agentr.tools.formatBytes
import com.agentr.tools.io
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import java.io.File
import java.io.IOException

/** Largest file the agent can hand over (the shell path reads it in memory). */
private const val MAX_SHARE_BYTES = 45L * 1024 * 1024

/** Folder inside filesDir (already covered by the FileProvider) holding the delivered copies. */
fun sharedFilesDir(context: Context) = File(context.filesDir, "shared").apply { mkdirs() }

private fun safeName(name: String) = name.replace(Regex("[/\\\\:*?\"<>|\\x00-\\x1f]"), "_").take(120).ifBlank { "archivo" }

internal val shareFile = tool(
    name = "share_file",
    title = "Entregar archivo",
    category = FILES,
    description = "Deliver a file to the user: it appears as a card in the chat that opens the file with the right app when tapped " +
        "(PDF, image, video, text, APK…) and can also be shared. A copy is kept with the conversation, so later changes to the original " +
        "are not reflected (call it again to deliver a new version). Works with paths the app cannot reach through Shizuku/root. " +
        "Use it whenever you produce or find a file the user will want to open. Max 45 MB.",
    parameters = schema {
        string("path", PATH_HELP, required = true)
        string("name", "File name shown to the user (default: the original name)")
    },
    summary = { a -> "Entregar ${a.str("path")?.substringAfterLast('/')}" },
) { args ->
    val t = existing(args.reqStr("path"))
    val e = t.entry!!
    if (e.isDir) t.err("'${t.file.path}' is a folder. Compress it first (e.g. run_shell with tar or zip) and share the archive.")
    if (e.size > MAX_SHARE_BYTES) t.err("'${t.file.path}' is too large to deliver (${formatBytes(e.size)}, max 45 MB). Copy it to /sdcard/Download instead.")
    val name = safeName(args.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: t.file.name)
    io {
        val dir = File(sharedFilesDir(context), System.currentTimeMillis().toString()).apply { mkdirs() }
        val copy = File(dir, name)
        try {
            if (t.fs.viaShell) copy.writeBytes(t.fs.read(t.path)) else t.file.copyTo(copy, overwrite = true)
        } catch (ex: IOException) {
            dir.deleteRecursively()
            t.err("Could not read '${t.file.path}': ${ex.message}")
        }
        ToolOutput(
            "Delivered '$name' (${formatBytes(copy.length())}, ${mimeOf(copy) ?: "unknown type"}) to the user as a card they can tap to open.",
            files = listOf(copy),
        )
    }
}
