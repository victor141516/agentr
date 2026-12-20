package com.agentr.device

import android.content.Context
import android.os.Build
import android.view.WindowManager
import com.agentr.tools.ToolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The agents' virtual ("simulated") screens: off-screen displays where an agent opens and drives apps while the user
 * keeps using the phone. Each conversation has its own, so several agents can work at once without taking each
 * other's screen. A screen is created by a small program (assets/vdisp.dex, source in tools/vdisplay) run as the ADB
 * shell user through Shizuku or root, and lives while that process does. It is trusted, always unlocked (it keeps
 * working with the phone's screen off and locked) and never takes the input focus from the phone's screen.
 *
 * Opening apps on a secondary display needs two developer settings: they are switched on while any virtual screen
 * exists and restored when the last one is removed. A screen is removed by itself after [IDLE_MS] without use.
 */
object VirtualScreen {
    /** One conversation's virtual screen. [layerId] is SurfaceFlinger's id, needed by `screencap -d`. */
    data class Info(val displayId: Int, val layerId: String?, val width: Int, val height: Int, val dpi: Int)

    /** [info] changes when the screen is resized; [lines] reads the helper's stdout (its answers to commands). */
    private class Entry(val process: Process, @Volatile var info: Info, val lines: java.io.BufferedReader, val name: String) {
        @Volatile var lastUse = System.currentTimeMillis()
    }

    /** What [create] did. */
    data class Result(val info: Info, val created: Boolean)

    private const val IDLE_MS = 10 * 60_000L
    private val SETTINGS = listOf("force_resizable_activities", "force_desktop_mode_on_external_displays")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val screens = ConcurrentHashMap<String, Entry>()
    private val lock = Mutex()
    /** Developer settings as they were before the first virtual screen; restored after the last one. */
    private var savedSettings: Map<String, String>? = null
    @Volatile private var watching = false

    /** Requirements, or null when it can be used. */
    fun unavailableReason(context: Context): String? = when {
        Build.VERSION.SDK_INT < 34 -> "The virtual screen needs Android 14 or newer."
        PrivilegedShell.available(context) == null ->
            "The virtual screen needs Shizuku (or root). Ask the user to start Shizuku and grant Agentr access in Agentr › Ajustes › Permisos."
        else -> null
    }

    /** Whether [p] (the helper that keeps the display) is still running. */
    private fun alive(p: Process): Boolean {
        // Shizuku's remote process: its own alive() asks the server (isAlive/exitValue are not reliable on it).
        if (p is rikka.shizuku.ShizukuRemoteProcess) return runCatching { p.alive() }.getOrDefault(false)
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    /** [conversationId]'s virtual screen, or null (also when its helper died, e.g. Agentr or Shizuku restarted). */
    fun current(conversationId: String): Info? {
        val e = screens[conversationId] ?: return null
        if (!alive(e.process)) {
            screens.remove(conversationId)
            return null
        }
        return e.info
    }

    /** Like [current] but fails with an explanation for the model; marks the screen as used. */
    fun require(conversationId: String): Info {
        val i = current(conversationId) ?: throw ToolException(
            "This conversation has no virtual screen (it was never created, it was removed, or it closed because Agentr or " +
                "Shizuku restarted). Create it with create_virtual_screen, or use the main screen.",
        )
        screens[conversationId]?.lastUse = System.currentTimeMillis()
        return i
    }

    /**
     * The virtual screen only works while the phone's screen is on: Android puts it in the same power group, so with
     * the screen off it freezes (black captures, empty tree, input lost). Fails with an explanation then.
     */
    fun requireAwake(context: Context) {
        if (!context.getSystemService(android.os.PowerManager::class.java).isInteractive) {
            throw ToolException(
                "The phone's screen is off, and the virtual screen freezes with it (nothing can be read or touched there). " +
                    "Wait until the user turns the screen on, or tell them. To avoid this during long work on the virtual " +
                    "screen, call keep_screen_on(on=true) while the screen is still on, and release it when done.",
            )
        }
    }

    /**
     * The phone's native resolution and density (any orientation; [VirtualScreenSpec] normalises it), read from the
     * physical display, so the `phone` preset matches whatever phone this runs on.
     */
    fun nativeSize(context: Context): Triple<Int, Int, Int> {
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return Triple(bounds.width(), bounds.height(), context.resources.displayMetrics.densityDpi)
    }

    /**
     * Creates [conversationId]'s virtual screen at [size], or, when it already has one, resizes that one in place (same
     * display id, apps stay open).
     */
    suspend fun create(context: Context, conversationId: String, size: VirtualScreenSpec.Size): Result = withContext(Dispatchers.IO) {
        lock.withLock {
            current(conversationId)?.let { existing ->
                val e = screens[conversationId]!!
                e.lastUse = System.currentTimeMillis()
                if (existing.width == size.width && existing.height == size.height && existing.dpi == size.dpi) return@withLock Result(existing, false)
                return@withLock Result(resize(context, e, size), false)
            }
            unavailableReason(context)?.let { throw ToolException(it) }
            val shell = PrivilegedShell.available(context)!!
            val w = size.width
            val h = size.height
            val dpi = size.dpi

            val dex = File(context.cacheDir, "vdisp.dex")
            context.assets.open("vdisp.dex").use { input -> dex.outputStream().use { input.copyTo(it) } }
            // The shell user cannot read the app's cache: copy it somewhere it can.
            val shellDex = "/data/local/tmp/agentr-vdisp.dex"
            shell.execBytes("cat > $shellDex && chmod 644 $shellDex", 10_000, dex.readBytes())

            if (savedSettings == null) {
                savedSettings = SETTINGS.associateWith { key ->
                    shell.exec("settings get global $key", 5_000).stdout.trim().takeIf { it.isNotEmpty() && it != "null" } ?: "0"
                }
            }
            SETTINGS.forEach { shell.exec("settings put global $it 1", 5_000) }

            // Each screen gets a unique name so its SurfaceFlinger id can be found.
            val name = "agentr-vd-" + conversationId.take(8)
            val p = shell.spawn("CLASSPATH=$shellDex exec app_process / VDisp $w $h $dpi $name")
            val reader = p.inputStream.bufferedReader()
            val id = withTimeoutOrNull(10_000) {
                var found: Int? = null
                while (found == null) {
                    val line = reader.readLine() ?: break
                    found = Regex("display=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
                }
                found
            }
            if (id == null) {
                val err = runCatching { p.errorStream.bufferedReader().readText().take(400) }.getOrDefault("")
                p.destroy()
                if (screens.isEmpty()) restoreSettings(shell)
                throw ToolException("Could not create the virtual screen. ${err.ifBlank { "The helper did not report a display." }}")
            }
            lockRotation(shell, id)
            val info = Info(id, layerId(shell, name), w, h, dpi)
            screens[conversationId] = Entry(p, info, reader, name)
            startIdleWatch(context)
            Result(info, true)
        }
    }

    /**
     * Resizes [e]'s display through its helper (`resize w h dpi`: VirtualDisplay.resize plus a new surface of the new
     * size). The SurfaceFlinger id changes with the surface, so it is looked up again for screencap.
     */
    private suspend fun resize(context: Context, e: Entry, size: VirtualScreenSpec.Size): Info {
        val shell = PrivilegedShell.available(context) ?: throw ToolException("Resizing the virtual screen needs Shizuku (or root).")
        try {
            e.process.outputStream.apply { write("resize ${size.width} ${size.height} ${size.dpi}\n".toByteArray()); flush() }
        } catch (ex: java.io.IOException) {
            throw ToolException("Could not resize the virtual screen (its helper is gone): ${ex.message}. Remove it and create it again.")
        }
        val answer = withTimeoutOrNull(5_000) {
            var line: String? = null
            while (line == null || !(line.startsWith("resized=") || line.startsWith("error="))) {
                line = e.lines.readLine() ?: break
            }
            line
        }
        if (answer == null || !answer.startsWith("resized=")) {
            throw ToolException("Could not resize the virtual screen: ${answer?.removePrefix("error=") ?: "no answer from its helper"}.")
        }
        lockRotation(shell, e.info.displayId)
        // Let the apps relayout before the next capture.
        delay(500)
        val info = Info(e.info.displayId, layerId(shell, e.name), size.width, size.height, size.dpi)
        e.info = info
        // Screen tools read the size from here on every call; only the last read/screenshot of it is stale now.
        com.agentr.device.screen.ScreenSession.forgetVirtual()
        return info
    }

    /**
     * Keeps the display at its own size's orientation: otherwise an app locked to portrait (OnePlus Settings) rotates
     * a landscape screen back to portrait, and the screen's real size no longer matches what was asked. Apps that
     * cannot rotate show letterboxed instead.
     */
    private suspend fun lockRotation(shell: PrivilegedShell, displayId: Int) {
        shell.exec("wm fixed-to-user-rotation -d $displayId enabled; wm user-rotation -d $displayId lock 0", 5_000)
    }

    /** SurfaceFlinger's id of the display named [name] (screencap -d wants it, not the logical display id). */
    private suspend fun layerId(shell: PrivilegedShell, name: String): String? {
        repeat(10) {
            val out = shell.exec("dumpsys SurfaceFlinger --display-id", 5_000).stdout
            Regex("Display (\\d+)[^\\n]*\"$name\"").find(out)?.groupValues?.get(1)?.let { return it }
            Regex("Display (\\d+)[^\\n]*$name").find(out)?.groupValues?.get(1)?.let { return it }
            delay(200)
        }
        return null
    }

    /** Removes [conversationId]'s virtual screen; the settings are restored when no screen is left. */
    suspend fun remove(context: Context, conversationId: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val e = screens.remove(conversationId) ?: return@withLock false
            runCatching { e.process.outputStream.apply { write("quit\n".toByteArray()); flush(); close() } }
            withTimeoutOrNull(3_000) { while (alive(e.process)) delay(100) }
            if (alive(e.process)) e.process.destroy()
            if (screens.isEmpty()) PrivilegedShell.available(context)?.let { restoreSettings(it) }
            true
        }
    }

    private suspend fun restoreSettings(shell: PrivilegedShell) {
        savedSettings?.forEach { (key, value) -> runCatching { shell.exec("settings put global $key $value", 5_000) } }
        savedSettings = null
    }

    /** One watcher for all screens: drops dead ones and removes idle ones. */
    private fun startIdleWatch(context: Context) {
        if (watching) return
        watching = true
        scope.launch {
            while (true) {
                delay(30_000)
                for ((id, e) in screens.entries.toList()) {
                    when {
                        !alive(e.process) -> screens.remove(id)
                        System.currentTimeMillis() - e.lastUse > IDLE_MS -> remove(context, id)
                    }
                }
                if (screens.isEmpty()) {
                    lock.withLock { if (screens.isEmpty()) PrivilegedShell.available(context)?.let { restoreSettings(it) } }
                    watching = false
                    return@launch
                }
            }
        }
    }
}
