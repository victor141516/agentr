package com.agentr.tools.system

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.view.WindowManager
import com.agentr.device.DeviceCapabilities
import com.agentr.device.ShizukuShell
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatBytes
import com.agentr.tools.formatTime
import com.agentr.tools.has
import com.agentr.tools.int
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.permissionHint
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

fun systemTools(): List<AgentTool> = listOf(
    deviceInfo, getDatetime, getVolume, setVolume, setRingerMode, setDoNotDisturb, flashlight, setBrightness,
    clipboardSet, clipboardGet, getLocation, vibrate, keepScreenOn,
)

private val SYSTEM = ToolCategory.SYSTEM

private fun dndHint() = permissionHint("Do Not Disturb access (Acceso a No molestar)")

// ---- Device info ------------------------------------------------------------------------------

private val deviceInfo = tool(
    name = "device_info",
    title = "Información del dispositivo",
    category = SYSTEM,
    description = "Get the phone's status: model, Android version, battery level and charging, free storage, RAM, screen size and density, network type and connectivity, locale, time zone and uptime.",
    summary = { "Consultar el estado del dispositivo" },
) {
    io {
        val battery = context.getSystemService(BatteryManager::class.java)
        val activity = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
        val stat = StatFs(Environment.getDataDirectory().path)
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val caps = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        val network = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Bluetooth"
            else -> "other"
        } + if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) " (VPN)" else ""
        val internet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val uptime = SystemClock.elapsedRealtime() / 60_000
        ok(buildString {
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), security patch ${Build.VERSION.SECURITY_PATCH}")
            appendLine("Battery: ${battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%${if (battery.isCharging) ", charging" else ""}")
            appendLine("Storage: ${formatBytes(stat.availableBytes)} free of ${formatBytes(stat.totalBytes)}")
            appendLine("RAM: ${formatBytes(memory.availMem)} available of ${formatBytes(memory.totalMem)}${if (memory.lowMemory) " (low memory)" else ""}")
            appendLine("Screen: ${bounds.width()}x${bounds.height()} px, ${context.resources.displayMetrics.densityDpi} dpi")
            appendLine("Network: $network, internet ${if (internet) "available" else "not validated"}")
            appendLine("Locale: ${Locale.getDefault().toLanguageTag()}, time zone ${java.util.TimeZone.getDefault().id}")
            append("Uptime: ${uptime / 60}h ${uptime % 60}m")
        })
    }
}

private val getDatetime = tool(
    name = "get_datetime",
    title = "Fecha y hora",
    category = SYSTEM,
    description = "Get the current local date, time, weekday and time zone of the phone.",
    summary = { "Consultar la fecha y hora" },
) {
    val now = ZonedDateTime.now()
    ok(
        "Now: ${now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}\n" +
            "Weekday: ${now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} (${now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())})\n" +
            "Time zone: ${now.zone.id} (UTC${now.offset.id.replace("Z", "+00:00")})\n" +
            "Epoch millis: ${now.toInstant().toEpochMilli()}",
    )
}

// ---- Audio ------------------------------------------------------------------------------------

private val streams = linkedMapOf(
    "music" to AudioManager.STREAM_MUSIC,
    "ring" to AudioManager.STREAM_RING,
    "notification" to AudioManager.STREAM_NOTIFICATION,
    "alarm" to AudioManager.STREAM_ALARM,
    "call" to AudioManager.STREAM_VOICE_CALL,
    "system" to AudioManager.STREAM_SYSTEM,
    "accessibility" to AudioManager.STREAM_ACCESSIBILITY,
)

private val ringerModes = mapOf(
    AudioManager.RINGER_MODE_NORMAL to "normal",
    AudioManager.RINGER_MODE_VIBRATE to "vibrate",
    AudioManager.RINGER_MODE_SILENT to "silent",
)

private fun AudioManager.describe(name: String, stream: Int): String {
    val max = getStreamMaxVolume(stream)
    val current = getStreamVolume(stream)
    val percent = if (max > 0) current * 100 / max else 0
    return "$name: $current/$max ($percent%)${if (isStreamMute(stream)) " muted" else ""}"
}

private val getVolume = tool(
    name = "get_volume",
    title = "Consultar volumen",
    category = SYSTEM,
    description = "Get the volume of every audio stream (music, ring, notification, alarm, call…) and the ringer mode.",
    summary = { "Consultar el volumen" },
) {
    val audio = context.getSystemService(AudioManager::class.java)
    ok(streams.entries.joinToString("\n") { audio.describe(it.key, it.value) } + "\nRinger mode: ${ringerModes[audio.ringerMode]}")
}

private val setVolume = tool(
    name = "set_volume",
    title = "Cambiar volumen",
    category = SYSTEM,
    description = "Change the volume of an audio stream: set an absolute level or a percentage, or adjust up/down/mute/unmute.",
    parameters = schema {
        string("stream", "Audio stream (default music)", enum = streams.keys.toList())
        integer("level", "Absolute level between 0 and the stream's maximum (see get_volume)")
        integer("percent", "Level as a percentage 0-100")
        string("adjust", "Relative change instead of a level", enum = listOf("up", "down", "mute", "unmute"))
    },
    summary = { a -> "Volumen ${a.str("stream") ?: "music"}: ${a.int("percent")?.let { "$it%" } ?: a.int("level") ?: a.str("adjust")}" },
) { args ->
    val name = args.str("stream") ?: "music"
    val stream = streams[name] ?: fail("Unknown stream '$name'.")
    val audio = context.getSystemService(AudioManager::class.java)
    val max = audio.getStreamMaxVolume(stream)
    val adjust = args.str("adjust")
    val level = args.int("level")
    val percent = args.int("percent")
    if ((stream == AudioManager.STREAM_RING || stream == AudioManager.STREAM_NOTIFICATION) &&
        !DeviceCapabilities.hasDndAccess(context) && audio.ringerMode == AudioManager.RINGER_MODE_SILENT
    ) fail("The phone is in silent mode; changing the ring/notification volume needs Do Not Disturb access. ${dndHint()}")
    when {
        adjust != null -> audio.adjustStreamVolume(
            stream,
            when (adjust) {
                "up" -> AudioManager.ADJUST_RAISE
                "down" -> AudioManager.ADJUST_LOWER
                "mute" -> AudioManager.ADJUST_MUTE
                "unmute" -> AudioManager.ADJUST_UNMUTE
                else -> fail("Unknown adjust '$adjust'.")
            },
            AudioManager.FLAG_SHOW_UI,
        )
        level != null -> audio.setStreamVolume(stream, level.coerceIn(0, max), AudioManager.FLAG_SHOW_UI)
        percent != null -> audio.setStreamVolume(stream, (percent.coerceIn(0, 100) * max / 100.0).roundToInt(), AudioManager.FLAG_SHOW_UI)
        else -> fail("Provide 'level', 'percent' or 'adjust'.")
    }
    ok("Volume set. ${audio.describe(name, stream)}")
}

private val setRingerMode = tool(
    name = "set_ringer_mode",
    title = "Modo de timbre",
    category = SYSTEM,
    description = "Set the ringer mode to normal, vibrate or silent.",
    parameters = schema { string("mode", "Ringer mode", required = true, enum = listOf("normal", "vibrate", "silent")) },
    summary = { a -> "Modo de timbre: ${a.str("mode")}" },
) { args ->
    val mode = when (val m = args.reqStr("mode")) {
        "normal" -> AudioManager.RINGER_MODE_NORMAL
        "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
        "silent" -> AudioManager.RINGER_MODE_SILENT
        else -> fail("Unknown mode '$m'.")
    }
    val audio = context.getSystemService(AudioManager::class.java)
    if (!DeviceCapabilities.hasDndAccess(context) && (mode == AudioManager.RINGER_MODE_SILENT || audio.ringerMode == AudioManager.RINGER_MODE_SILENT)) {
        fail("Switching to or from silent mode changes Do Not Disturb. ${dndHint()}")
    }
    audio.ringerMode = mode
    ok("Ringer mode is now ${ringerModes[audio.ringerMode]}.")
}

private val dndModes = linkedMapOf(
    "off" to NotificationManager.INTERRUPTION_FILTER_ALL,
    "priority" to NotificationManager.INTERRUPTION_FILTER_PRIORITY,
    "on" to NotificationManager.INTERRUPTION_FILTER_PRIORITY,
    "alarms" to NotificationManager.INTERRUPTION_FILTER_ALARMS,
    "total_silence" to NotificationManager.INTERRUPTION_FILTER_NONE,
)

private val setDoNotDisturb = tool(
    name = "set_do_not_disturb",
    title = "No molestar",
    category = SYSTEM,
    description = "Turn Do Not Disturb off or on. 'on'/'priority' allow priority interruptions, 'alarms' allows only alarms, 'total_silence' blocks everything.",
    parameters = schema { string("mode", "Do Not Disturb mode", required = true, enum = dndModes.keys.toList()) },
    summary = { a -> "No molestar: ${a.str("mode")}" },
) { args ->
    val mode = args.reqStr("mode")
    val filter = dndModes[mode] ?: fail("Unknown mode '$mode'.")
    if (!DeviceCapabilities.hasDndAccess(context)) fail(dndHint())
    context.getSystemService(NotificationManager::class.java).setInterruptionFilter(filter)
    ok(if (mode == "off") "Do Not Disturb turned off." else "Do Not Disturb set to $mode.")
}

// ---- Hardware ---------------------------------------------------------------------------------

private val flashlight = tool(
    name = "flashlight",
    title = "Linterna",
    category = SYSTEM,
    description = "Turn the flashlight (camera torch) on or off.",
    parameters = schema { boolean("on", "true to turn on, false to turn off", required = true) },
    summary = { a -> if (a.bool("on") == true) "Encender la linterna" else "Apagar la linterna" },
) { args ->
    val on = args.bool("on") ?: fail("Missing required argument 'on'")
    val camera = context.getSystemService(CameraManager::class.java)
    val id = camera.cameraIdList
        .filter { camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        .minByOrNull { if (camera.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) 0 else 1 }
        ?: fail("This device has no flashlight.")
    try {
        camera.setTorchMode(id, on)
    } catch (e: android.hardware.camera2.CameraAccessException) {
        fail("The camera is in use, so the flashlight cannot be changed (${e.message}).")
    }
    ok(if (on) "Flashlight on." else "Flashlight off.")
}

private val setBrightness = tool(
    name = "set_brightness",
    title = "Brillo de pantalla",
    category = SYSTEM,
    description = "Set the screen brightness as a percentage (0-100), or switch automatic brightness on/off.",
    parameters = schema {
        integer("percent", "Brightness 0-100 (turns automatic brightness off)")
        boolean("auto", "Enable (true) or disable (false) automatic brightness")
    },
    summary = { a -> a.int("percent")?.let { "Brillo al $it%" } ?: "Brillo automático: ${a.bool("auto")}" },
) { args ->
    if (!DeviceCapabilities.canWriteSettings(context)) fail(permissionHint("The 'Modificar ajustes del sistema' (WRITE_SETTINGS) permission"))
    val percent = args.int("percent")
    val auto = args.bool("auto")
    val resolver = context.contentResolver
    when {
        percent != null -> {
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, (percent.coerceIn(0, 100) * 255 / 100.0).roundToInt().coerceAtLeast(1))
        }
        auto != null -> Settings.System.putInt(
            resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            if (auto) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
        )
        else -> fail("Provide 'percent' or 'auto'.")
    }
    ok(percent?.let { "Brightness set to $it% (automatic brightness off)." } ?: "Automatic brightness ${if (auto == true) "on" else "off"}.")
}

private val vibrate = tool(
    name = "vibrate",
    title = "Vibrar",
    category = SYSTEM,
    description = "Vibrate the phone for a duration, e.g. to get the user's attention.",
    parameters = schema { integer("duration_ms", "Duration in milliseconds (default 500, max 5000)") },
    summary = { "Vibrar" },
) { args ->
    val ms = (args.int("duration_ms") ?: 500).coerceIn(1, 5000).toLong()
    val vibrator = context.getSystemService(VibratorManager::class.java).defaultVibrator
    if (!vibrator.hasVibrator()) fail("This device has no vibrator.")
    vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    ok("Vibrated for $ms ms.")
}

// ---- Clipboard --------------------------------------------------------------------------------

private suspend fun <T> ToolContext.withClipboard(block: (ClipboardManager) -> T): T =
    withContext(Dispatchers.Main) { block(context.getSystemService(ClipboardManager::class.java)) }

private val clipboardSet = tool(
    name = "clipboard_set",
    title = "Copiar al portapapeles",
    category = SYSTEM,
    description = "Put text on the clipboard, e.g. to paste it later into another app.",
    parameters = schema { string("text", "Text to copy", required = true) },
    summary = { a -> "Copiar: ${a.str("text").orEmpty().ellipsize(60)}" },
) { args ->
    val text = args.str("text") ?: fail("Missing required argument 'text'")
    withClipboard { it.setPrimaryClip(ClipData.newPlainText("Agentr", text)) }
    ok("Copied ${text.length} characters to the clipboard.")
}

private val clipboardGet = tool(
    name = "clipboard_get",
    title = "Leer portapapeles",
    category = SYSTEM,
    description = "Read the text currently on the clipboard. Android only allows this while Agentr is in the foreground; otherwise it falls back to Shizuku when available.",
    summary = { "Leer el portapapeles" },
) {
    val text = withClipboard { cm -> cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() }
    if (text != null) return@tool ok(if (text.isEmpty()) "The clipboard is empty." else "Clipboard:\n$text")
    if (!ShizukuShell.isAvailable(context)) {
        fail("Android only lets the foreground app read the clipboard and Agentr is in the background (or the clipboard is empty). Enable Shizuku in Agentr › Ajustes › Permisos to read it from the background, or bring Agentr to the front.")
    }
    val result = ShizukuShell.exec("cmd clipboard get-primary-clip")
    if (result.exitCode != 0) fail("Reading the clipboard through Shizuku failed: ${result.stderr.ifBlank { result.stdout }.trim()}")
    val out = result.stdout.trim()
    ok(if (out.isEmpty() || out == "null") "The clipboard is empty." else "Clipboard (via Shizuku):\n$out")
}

// ---- Location ---------------------------------------------------------------------------------

@SuppressLint("MissingPermission")
private suspend fun ToolContext.freshLocation(lm: LocationManager, provider: String): Location? = withTimeoutOrNull(20_000) {
    suspendCancellableCoroutine { cont ->
        val signal = CancellationSignal()
        cont.invokeOnCancellation { signal.cancel() }
        lm.getCurrentLocation(provider, signal, context.mainExecutor) { location -> if (cont.isActive) cont.resume(location) }
    }
}

private suspend fun ToolContext.address(location: Location): Address? {
    if (!Geocoder.isPresent()) return null
    val geocoder = Geocoder(context, Locale.getDefault())
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine { cont ->
                geocoder.getFromLocation(location.latitude, location.longitude, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) { if (cont.isActive) cont.resume(addresses.firstOrNull()) }
                    override fun onError(errorMessage: String?) { if (cont.isActive) cont.resume(null) }
                })
            }
        }
    } else io {
        @Suppress("DEPRECATION")
        runCatching { geocoder.getFromLocation(location.latitude, location.longitude, 1)?.firstOrNull() }.getOrNull()
    }
}

private val getLocation = tool(
    name = "get_location",
    title = "Ubicación",
    category = SYSTEM,
    description = "Get the phone's current location (latitude, longitude, accuracy) and, when possible, its street address. Falls back to the last known location if a fresh fix is not available.",
    summary = { "Consultar la ubicación" },
) {
    val fine = has(Manifest.permission.ACCESS_FINE_LOCATION)
    if (!fine && !has(Manifest.permission.ACCESS_COARSE_LOCATION)) fail(permissionHint("The Location permission"))
    val lm = context.getSystemService(LocationManager::class.java)
    if (!lm.isLocationEnabled) fail("Location is turned off on the phone. Ask the user to enable it (open_settings page 'location').")
    val provider = when {
        lm.hasProvider(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
        fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
        else -> LocationManager.NETWORK_PROVIDER
    }
    @SuppressLint("MissingPermission")
    val location = freshLocation(lm, provider)
        ?: lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
        ?: fail("No location fix is available right now. Try again outdoors or with Wi-Fi on.")
    val fresh = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos < 120_000_000_000L
    val address = address(location)
    ok(buildString {
        appendLine("Latitude: ${location.latitude}, longitude: ${location.longitude}")
        appendLine("Accuracy: ±${location.accuracy.roundToInt()} m${if (location.hasAltitude()) ", altitude ${location.altitude.roundToInt()} m" else ""}")
        append("Time: ${formatTime(location.time)}${if (fresh) "" else " (last known, may be outdated)"}")
        address?.let { a ->
            val line = (0..a.maxAddressLineIndex).joinToString(", ") { a.getAddressLine(it) }
            append("\nAddress: $line")
        }
    })
}
