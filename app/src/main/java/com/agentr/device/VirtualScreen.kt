package com.agentr.device

import android.content.Context
import android.os.Build
import android.view.WindowManager
import com.agentr.tools.ToolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * The agent's virtual ("simulated") screen: an off-screen display where it can open and drive apps while the user
 * keeps using the phone. It is created by a small program (assets/vdisp.dex, source in tools/vdisplay) run as the
 * ADB shell user through Shizuku or root, and lives while that process does. It is trusted and always unlocked, and
 * never takes the input focus from the phone's screen.
 *
 * Opening apps on a secondary display needs two developer settings; they are switched on while the screen exists and
 * restored when it is removed. It is removed by itself after [IDLE_MS] without use.
 */
object VirtualScreen {
    /** The virtual screen, when it exists. [layerId] is SurfaceFlinger's id, needed by `screencap -d`. */
    data class Info(val displayId: Int, val layerId: String?, val width: Int, val height: Int, val dpi: Int)

    private const val IDLE_MS = 10 * 60_000L
    private val SETTINGS = listOf("force_resizable_activities", "force_desktop_mode_on_external_displays")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var process: Process? = null
    @Volatile private var info: Info? = null
    private var savedSettings: Map<String, String> = emptyMap()
    @Volatile private var lastUse = 0L
    private var idleJob: Job? = null

    /** Requirements, or null when it can be used. */
    fun unavailableReason(context: Context): String? = when {
        Build.VERSION.SDK_INT < 34 -> "The virtual screen needs Android 14 or newer."
        PrivilegedShell.available(context) == null ->
            "The virtual screen needs Shizuku (or root). Ask the user to start Shizuku and grant Agentr access in Agentr › Ajustes › Permisos."
        else -> null
    }

    /**
     * Whether [p] is still running. Shizuku's remote process does not implement isAlive (it calls exitValue, which
     * throws while it runs), so ask exitValue directly: it throws exactly while the process is alive.
     */
    private fun alive(p: Process): Boolean = try {
        p.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    } catch (_: IllegalArgumentException) {
        true
    }

    /** The current virtual screen, or null (also when its process died, e.g. Agentr or Shizuku restarted). */
    fun current(): Info? {
        val p = process
        if (p != null && !alive(p)) cleanupAfterDeath()
        return info
    }

    /** Like [current] but fails with an explanation for the model; marks the screen as used. */
    fun require(): Info {
        val i = current() ?: throw ToolException(
            "There is no virtual screen (it was never created, it was removed, or it closed because Agentr or Shizuku restarted). " +
                "Create it with create_virtual_screen, or use the main screen.",
        )
        lastUse = System.currentTimeMillis()
        return i
    }

    suspend fun create(context: Context): Info = withContext(Dispatchers.IO) {
        current()?.let { lastUse = System.currentTimeMillis(); return@withContext it }
        unavailableReason(context)?.let { throw ToolException(it) }
        val shell = PrivilegedShell.available(context)!!
        // Same size and density as the phone, so a moved app looks the same.
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val w = bounds.width()
        val h = bounds.height()
        val dpi = context.resources.displayMetrics.densityDpi

        val dex = File(context.cacheDir, "vdisp.dex")
        context.assets.open("vdisp.dex").use { input -> dex.outputStream().use { input.copyTo(it) } }
        // The shell user cannot read the app's cache: copy it somewhere it can.
        val shellDex = "/data/local/tmp/agentr-vdisp.dex"
        shell.execBytes("cat > $shellDex && chmod 644 $shellDex", 10_000, dex.readBytes())

        savedSettings = SETTINGS.associateWith { key ->
            shell.exec("settings get global $key", 5_000).stdout.trim().takeIf { it.isNotEmpty() && it != "null" } ?: "0"
        }
        SETTINGS.forEach { shell.exec("settings put global $it 1", 5_000) }

        val p = shell.spawn("CLASSPATH=$shellDex exec app_process / VDisp $w $h $dpi")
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
            restoreSettings(shell)
            throw ToolException("Could not create the virtual screen. ${err.ifBlank { "The helper did not report a display." }}")
        }
        process = p
        val layer = layerId(shell)
        info = Info(id, layer, w, h, dpi)
        lastUse = System.currentTimeMillis()
        startIdleWatch(context)
        info!!
    }

    /** SurfaceFlinger's id of the virtual screen (screencap -d wants it, not the logical display id). */
    private suspend fun layerId(shell: PrivilegedShell): String? {
        repeat(10) {
            val out = shell.exec("dumpsys SurfaceFlinger --display-id", 5_000).stdout
            Regex("Display (\\d+)[^\\n]*agentr-vd").find(out)?.groupValues?.get(1)?.let { return it }
            delay(200)
        }
        return null
    }

    suspend fun remove(context: Context): Boolean = withContext(Dispatchers.IO) {
        val p = process ?: return@withContext false
        idleJob?.cancel()
        runCatching { p.outputStream.apply { write("quit\n".toByteArray()); flush(); close() } }
        withTimeoutOrNull(3_000) { while (alive(p)) delay(100) }
        if (alive(p)) p.destroy()
        process = null
        info = null
        PrivilegedShell.available(context)?.let { restoreSettings(it) }
        true
    }

    private suspend fun restoreSettings(shell: PrivilegedShell) {
        savedSettings.forEach { (key, value) -> runCatching { shell.exec("settings put global $key $value", 5_000) } }
        savedSettings = emptyMap()
    }

    private fun cleanupAfterDeath() {
        process = null
        info = null
        idleJob?.cancel()
    }

    private fun startIdleWatch(context: Context) {
        idleJob?.cancel()
        idleJob = scope.launch {
            while (true) {
                delay(30_000)
                if (process?.let(::alive) != true) { cleanupAfterDeath(); return@launch }
                if (System.currentTimeMillis() - lastUse > IDLE_MS) { remove(context); return@launch }
            }
        }
    }
}
