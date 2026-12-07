package com.agentr.tools

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Environment
import com.agentr.device.DeviceCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

// ---- Tool construction ------------------------------------------------------------------------

private class SimpleTool(
    override val name: String,
    override val title: String,
    override val category: ToolCategory,
    override val description: String,
    override val parameters: JsonObject,
    override val risk: ToolRisk,
    private val summary: ((JsonObject) -> String)?,
    private val body: suspend ToolContext.(JsonObject) -> ToolOutput,
) : AgentTool {
    override fun summarize(args: JsonObject): String =
        summary?.let { runCatching { it(args) }.getOrNull() } ?: title

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput = try {
        ctx.body(args)
    } catch (e: ToolException) {
        ToolOutput.error(e.message ?: "Tool failed")
    } catch (e: SecurityException) {
        ToolOutput.error("Android denied the operation: ${e.message}")
    } catch (e: ActivityNotFoundException) {
        ToolOutput.error("No app on the device can handle this action.")
    }
}

/** Declares a tool; [ToolException], [SecurityException] and missing activities become error results. */
fun tool(
    name: String,
    title: String,
    category: ToolCategory,
    description: String,
    parameters: JsonObject = schema(),
    risk: ToolRisk = ToolRisk.SAFE,
    summary: ((JsonObject) -> String)? = null,
    run: suspend ToolContext.(JsonObject) -> ToolOutput,
): AgentTool = SimpleTool(name, title, category, description, parameters, risk, summary, run)

fun ok(text: String) = ToolOutput(text)

fun fail(message: String): Nothing = throw ToolException(message)

suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

// ---- Arguments ---------------------------------------------------------------------------------

/** Integer list given either as a JSON array or as a comma/space separated string. */
fun JsonObject.intList(key: String): List<Int>? = when (val v = this[key]) {
    is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.toDoubleOrNull()?.toInt() }
    is JsonPrimitive -> v.contentOrNull?.split(',', ' ', ';')?.mapNotNull { it.trim().toIntOrNull() }
    else -> null
}

// ---- Permissions & activities -----------------------------------------------------------------

fun ToolContext.has(permission: String) = DeviceCapabilities.hasPermission(context, permission)

fun permissionHint(what: String) =
    "$what is not granted. Ask the user to grant it in Agentr › Ajustes › Permisos."

fun ToolContext.requirePermission(permission: String, what: String) {
    if (!has(permission)) fail(permissionHint("The $what permission (${permission.substringAfterLast('.')})"))
}

/** Starts an activity in a new task; a missing handler becomes a clear [ToolException]. */
fun Context.launchActivity(intent: Intent) {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        val target = listOfNotNull(intent.action, intent.data?.toString(), intent.`package`, intent.component?.flattenToShortString())
        fail("No app can handle this intent (${target.joinToString(" ")}).")
    }
}

// ---- Text & formatting ------------------------------------------------------------------------

private val dateTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

fun formatTime(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(dateTimeFormat)

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) { value /= 1024; unit++ }
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}

/** Lowercase without diacritics, for fuzzy matching of names. */
fun normalizeName(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase(Locale.ROOT).trim()

fun String.ellipsize(max: Int): String = if (length <= max) this else take(max) + "…"

// ---- Paths ------------------------------------------------------------------------------------

/** A path argument resolved to a file, with a note for the model when access is restricted. */
data class ResolvedPath(val file: File, val note: String?)

val sharedStorageRoot: File get() = Environment.getExternalStorageDirectory()

/**
 * Absolute paths are used as-is; relative ones are relative to shared storage (/storage/emulated/0).
 * Without all-files access relative paths fall back to the app-specific external folder.
 */
fun ToolContext.resolvePath(path: String?): ResolvedPath {
    val raw = path?.trim().orEmpty().removePrefix("~").let { if (it == "/sdcard" || it.startsWith("/sdcard/")) sharedStorageRoot.path + it.removePrefix("/sdcard") else it }
    val allFiles = DeviceCapabilities.hasAllFilesAccess()
    val appDir = context.getExternalFilesDir(null) ?: context.filesDir
    if (raw.startsWith("/")) {
        val file = File(raw)
        val note = if (!allFiles && file.path.startsWith(sharedStorageRoot.path) && !file.path.startsWith(appDir.path)) {
            "Note: 'Acceso a todos los archivos' is not granted, so shared storage may be unreadable or unwritable " +
                "(media files may still be readable). Ask the user to enable it in Agentr › Ajustes › Permisos, or use paths under ${appDir.path}."
        } else null
        return ResolvedPath(file, note)
    }
    return if (allFiles) {
        ResolvedPath(File(sharedStorageRoot, raw), null)
    } else {
        ResolvedPath(
            File(appDir, raw),
            "Note: 'Acceso a todos los archivos' is not granted, so relative paths resolve to the app's private folder ${appDir.path}. " +
                "Ask the user to enable it in Agentr › Ajustes › Permisos to work with shared storage.",
        )
    }
}

fun ToolOutput.withNote(note: String?): ToolOutput = if (note == null) this else copy(text = "$text\n\n$note")

// ---- Images for the model ---------------------------------------------------------------------

object ToolImages {
    private const val MAX_DIMENSION = 1568
    private const val JPEG_QUALITY = 85
    val extensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif")

    fun isImage(file: File) = file.extension.lowercase(Locale.ROOT) in extensions

    data class Prepared(val file: File, val originalWidth: Int, val originalHeight: Int)

    fun mediaDir(context: Context) = File(context.filesDir, "media").apply { mkdirs() }

    /** Decodes, downscales and re-encodes an image as JPEG under filesDir/media. */
    suspend fun prepare(context: Context, file: File): Prepared = prepare(context, ImageDecoder.createSource(file))

    suspend fun prepare(context: Context, uri: Uri): Prepared = prepare(context, ImageDecoder.createSource(context.contentResolver, uri))

    private suspend fun prepare(context: Context, source: ImageDecoder.Source): Prepared = io {
        var width = 0
        var height = 0
        val decoded = try {
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                width = info.size.width
                height = info.size.height
                val scale = MAX_DIMENSION.toDouble() / max(width, height)
                if (scale < 1.0) {
                    decoder.setTargetSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (e: java.io.IOException) {
            fail("Could not decode the image: ${e.message}")
        }
        val bitmap = if (decoded.hasAlpha()) {
            Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply { drawColor(Color.WHITE); drawBitmap(decoded, 0f, 0f, null) }
                decoded.recycle()
            }
        } else decoded
        val out = File(mediaDir(context), "img_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.jpg")
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        bitmap.recycle()
        Prepared(out, width, height)
    }
}
