package com.agentr.device

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val isSuccess: Boolean get() = exitCode == 0
}

/** A shell with elevated privileges: ADB level through Shizuku, or root through `su`. */
sealed interface PrivilegedShell {
    /** Short name for messages, e.g. "Shizuku". */
    val label: String

    fun isAvailable(context: Context): Boolean

    /** Runs [command] with `sh -c`. Never throws for command failures: they are reported in the [ShellResult]. */
    suspend fun exec(command: String, timeoutMs: Long = 30_000): ShellResult

    /** Starts [command] with `sh -c` and returns the live process (the caller owns its streams); throws [IOException]. */
    suspend fun spawn(command: String): Process

    /** Runs [command] (feeding [input] to its stdin when given) and returns its raw stdout; throws [IOException] when it fails. */
    suspend fun execBytes(command: String, timeoutMs: Long = 30_000, input: ByteArray? = null): ByteArray

    companion object {
        /** Shizuku when granted, else root, else null. */
        fun available(context: Context): PrivilegedShell? = when {
            ShizukuShell.isAvailable(context) -> ShizukuShell
            RootShell.isAvailable(context) -> RootShell
            else -> null
        }
    }
}

/** ADB-level shell through Shizuku (`Shizuku.newProcess`, private in api 13.1.5, invoked reflectively). */
object ShizukuShell : PrivilegedShell {
    override val label = "Shizuku"

    private val newProcess: Method by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        ).apply { isAccessible = true }
    }

    override fun isAvailable(context: Context): Boolean =
        DeviceCapabilities.shizukuState(context) == ShizukuState.GRANTED

    private fun start(command: String): Process = try {
        newProcess.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
    } catch (e: InvocationTargetException) {
        throw IOException(e.targetException.message ?: "Shizuku could not start the process", e.targetException)
    } catch (e: ReflectiveOperationException) {
        throw IOException("This Shizuku version does not expose newProcess: ${e.message}", e)
    }

    private fun ensureReady() {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!running) throw IOException("Shizuku is not running. Start it from the Shizuku app.")
        val granted = runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
        if (!granted) throw IOException("Agentr has no Shizuku permission. Grant it in Agentr › Ajustes › Permisos.")
    }

    override suspend fun exec(command: String, timeoutMs: Long): ShellResult = try {
        ensureReady()
        ProcessRunner.run(timeoutMs, ProcessRunner.TEXT_LIMIT) { start(command) }.toShellResult(timeoutMs)
    } catch (e: IOException) {
        ShellResult(-1, "", e.message ?: "Shizuku failed")
    }

    override suspend fun spawn(command: String): Process {
        ensureReady()
        return start(command)
    }

    override suspend fun execBytes(command: String, timeoutMs: Long, input: ByteArray?): ByteArray {
        ensureReady()
        return ProcessRunner.run(timeoutMs, ProcessRunner.BINARY_LIMIT, input) { start(command) }.requireBytes(command)
    }
}

/** Root shell through `su -c`. The grant is probed once (this may show the root manager's prompt). */
object RootShell : PrivilegedShell {
    override val label = "root"

    private const val PROBE_TIMEOUT_MS = 20_000L
    private val knownSuPaths = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/system/sbin/su", "/vendor/bin/su", "/debug_ramdisk/su",
    )

    /** null = not probed yet. */
    @Volatile private var granted: Boolean? = null

    private fun suExists(): Boolean {
        val fromPath = System.getenv("PATH").orEmpty().split(':').filter { it.isNotEmpty() }.map { "$it/su" }
        return (fromPath + knownSuPaths).any { runCatching { File(it).exists() }.getOrDefault(false) }
    }

    override fun isAvailable(context: Context): Boolean = granted ?: suExists()

    private fun start(command: String): Process = ProcessBuilder("su", "-c", command).start()

    private suspend fun ensureGranted() {
        if (granted == true) return
        val probe = try {
            ProcessRunner.run(PROBE_TIMEOUT_MS, ProcessRunner.TEXT_LIMIT) { start("id -u") }
        } catch (e: IOException) {
            granted = false
            throw IOException("su is not available on this device: ${e.message}", e)
        }
        when {
            probe.exitCode == null -> throw IOException("The root prompt was not answered in time.")
            probe.exitCode == 0 && probe.stdout.decodeToString().trim() == "0" -> granted = true
            else -> {
                granted = false
                throw IOException("Root access was denied.")
            }
        }
    }

    override suspend fun exec(command: String, timeoutMs: Long): ShellResult = try {
        ensureGranted()
        ProcessRunner.run(timeoutMs, ProcessRunner.TEXT_LIMIT) { start(command) }.toShellResult(timeoutMs)
    } catch (e: IOException) {
        ShellResult(-1, "", e.message ?: "su failed")
    }

    override suspend fun spawn(command: String): Process {
        ensureGranted()
        return start(command)
    }

    override suspend fun execBytes(command: String, timeoutMs: Long, input: ByteArray?): ByteArray {
        ensureGranted()
        return ProcessRunner.run(timeoutMs, ProcessRunner.BINARY_LIMIT, input) { start(command) }.requireBytes(command)
    }
}

private class RawProcessResult(
    /** null when the process was killed after the timeout. */
    val exitCode: Int?,
    val stdout: ByteArray,
    val stdoutTruncated: Boolean,
    val stderr: ByteArray,
) {
    fun toShellResult(timeoutMs: Long): ShellResult {
        val out = stdout.decodeToString() + if (stdoutTruncated) "\n[output truncated]" else ""
        val err = stderr.decodeToString() + if (exitCode == null) "\n[killed after ${timeoutMs / 1000.0} s timeout]" else ""
        return ShellResult(exitCode ?: TIMEOUT_EXIT_CODE, out, err.trimStart('\n'))
    }

    fun requireBytes(command: String): ByteArray {
        if (exitCode == 0 && !stdoutTruncated) return stdout
        val reason = when {
            exitCode == null -> "timed out"
            stdoutTruncated -> "output too large"
            else -> "exit code $exitCode: ${stderr.decodeToString().trim().take(300)}"
        }
        throw IOException("`${command.take(60)}` failed ($reason)")
    }

    companion object {
        const val TIMEOUT_EXIT_CODE = 124
    }
}

private object ProcessRunner {
    const val TEXT_LIMIT = 512 * 1024
    const val BINARY_LIMIT = 48 * 1024 * 1024
    private const val STDERR_LIMIT = 64 * 1024
    private const val DRAIN_TIMEOUT_MS = 2_000L

    /** Blocking pipe readers and waitFor live here so a stuck binder call never blocks the caller's cancellation. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun run(timeoutMs: Long, stdoutLimit: Int, input: ByteArray? = null, start: () -> Process): RawProcessResult = withContext(Dispatchers.IO) {
        val process = start()
        if (input == null) runCatching { process.outputStream.close() }
        else scope.launch { runCatching { process.outputStream.use { it.write(input); it.flush() } } }
        val out = scope.async { process.inputStream.readCapped(stdoutLimit) }
        val err = scope.async { process.errorStream.readCapped(STDERR_LIMIT) }
        val exit = scope.async { process.waitFor() }
        var completed = false
        try {
            val code = withTimeoutOrNull(timeoutMs) { exit.await() }
            if (code == null) process.destroy()
            val stdout = withTimeoutOrNull(DRAIN_TIMEOUT_MS) { out.await() } ?: Captured(ByteArray(0), false)
            val stderr = withTimeoutOrNull(DRAIN_TIMEOUT_MS) { err.await() } ?: Captured(ByteArray(0), false)
            completed = true
            RawProcessResult(code, stdout.bytes, stdout.truncated, stderr.bytes)
        } finally {
            if (!completed) process.destroy()
            if (!out.isCompleted) runCatching { process.inputStream.close() }
            if (!err.isCompleted) runCatching { process.errorStream.close() }
            exit.cancel()
        }
    }

    private class Captured(val bytes: ByteArray, val truncated: Boolean)

    /** Reads to EOF keeping at most [limit] bytes; the rest is drained so the process never blocks on a full pipe. */
    private fun InputStream.readCapped(limit: Int): Captured {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var truncated = false
        try {
            while (true) {
                val n = read(buffer)
                if (n < 0) break
                val keep = minOf(n, limit - out.size())
                if (keep > 0) out.write(buffer, 0, keep)
                if (keep < n) truncated = true
            }
        } catch (_: IOException) {
            // Pipe closed after the process was destroyed: keep what was read.
        }
        return Captured(out.toByteArray(), truncated)
    }
}
