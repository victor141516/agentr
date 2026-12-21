package com.agentr.tools.shell

import android.content.Context
import com.agentr.device.PrivilegedShell
import com.agentr.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Folder (writable by the ADB shell user) where each job's wrapper leaves its process group id. */
private const val PID_DIR = "/data/local/tmp/.agentr-jobs"
/** Output kept in memory per job; the full output is always in the log file. */
private const val MAX_MEM_CHARS = 1_000_000

/** A shell command running in its own session (process group), with its merged stdout/stderr captured. */
internal class ShellJob(
    val id: String,
    val command: String,
    val shell: PrivilegedShell,
    val process: Process,
    val logFile: File,
    /** Conversation whose agent started it (null for jobs started outside a conversation). */
    val conversationId: String? = null,
) {
    /** True once the agent has seen the job finished (sync result, shell_output or shell_kill). */
    @Volatile var reported = false
    val pidFile = "$PID_DIR/$id.pid"
    val startedAt = System.currentTimeMillis()
    @Volatile var endedAt: Long? = null
    @Volatile var exitCode: Int? = null
    @Volatile var killed = false
    /** Absolute offset of output already returned to the model. */
    @Volatile var cursor = 0L

    private val buf = StringBuilder()
    private var dropped = 0L

    val done: Boolean get() = exitCode != null
    val total: Long @Synchronized get() = dropped + buf.length

    @Synchronized fun append(s: String) {
        buf.append(s)
        if (buf.length > MAX_MEM_CHARS) {
            val cut = buf.length - MAX_MEM_CHARS / 2
            buf.delete(0, cut)
            dropped += cut
        }
    }

    /** Output from absolute offset [from]; the flag is true when part of it is only in the log file. */
    @Synchronized fun since(from: Long): Pair<String, Boolean> {
        val start = (from - dropped).coerceAtLeast(0).toInt().coerceAtMost(buf.length)
        return buf.substring(start) to (from < dropped)
    }

    fun elapsedMs(): Long = (endedAt ?: System.currentTimeMillis()) - startedAt

    fun status(): String = when {
        killed -> "killed (exit ${exitCode ?: "?"})"
        done -> "exited with code $exitCode"
        else -> "running"
    }
}

internal object ShellJobs {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, ShellJob>()
    private val counter = AtomicInteger(0)

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    fun get(id: String): ShellJob? = jobs[id.trim()]

    /** Bumped whenever a job starts or ends, so the UI can refresh running/finished indicators. */
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun all(): List<ShellJob> = jobs.values.sortedBy { it.startedAt }

    /** Finished jobs of [conversationId] the agent has not seen yet. */
    fun unreported(conversationId: String): List<ShellJob> =
        all().filter { it.done && !it.reported && it.conversationId == conversationId }

    /** Starts [command] in a new session so the whole tree (proot, gradle…) can be killed as a group. */
    suspend fun start(context: Context, shell: PrivilegedShell, command: String, conversationId: String? = null): ShellJob {
        prune(context)
        // Secrets reach the shell as environment variables read from its standard input, not in the command.
        val secrets = context.graph.secrets
        val ready = secrets.forShell(command)
        val id = "j${counter.incrementAndGet()}"
        val inner = "mkdir -p $PID_DIR; echo \$\$ > $PID_DIR/$id.pid; ${if (ready.exports != null) "eval \"\$(cat)\"; " else ""}exec sh -c \"\$1\""
        val wrapped = "setsid -w sh -c ${q(inner)} agentr ${q(ready.command)} 2>&1"
        val process = shell.spawn(wrapped)
        runCatching { process.outputStream.use { o -> ready.exports?.let { o.write(it.toByteArray()) } } }
        val dir = File(context.cacheDir, "shell-jobs").apply { mkdirs() }
        val job = ShellJob(id, command, shell, process, File(dir, "$id.log"), conversationId)
        jobs[id] = job
        changes.value += 1
        com.agentr.tools.BackgroundTasks.started(
            com.agentr.tools.BackgroundTask(id, conversationId, "Comando: ${command.lineSequence().first().take(60)}"),
        )
        scope.launch {
            runCatching {
                job.logFile.bufferedWriter().use { log ->
                    InputStreamReader(process.inputStream, Charsets.UTF_8).use { reader ->
                        val chunk = CharArray(8192)
                        // Neither the memory copy nor the log file ever holds a secret's value.
                        val hider = secrets.streamHider()
                        fun put(s: String) {
                            if (s.isEmpty()) return
                            job.append(s)
                            log.write(s)
                            log.flush()
                        }
                        while (true) {
                            val n = reader.read(chunk)
                            if (n < 0) break
                            put(hider.next(String(chunk, 0, n)))
                        }
                        put(hider.end())
                    }
                }
            }
        }
        scope.launch {
            runCatching { process.errorStream.bufferedReader().forEachLine { job.append("[stderr] ${secrets.hide(it)}\n") } }
        }
        scope.launch {
            val code = runCatching { process.waitFor() }.getOrDefault(-1)
            delay(200) // let the readers drain the pipes
            job.endedAt = System.currentTimeMillis()
            job.exitCode = code
            changes.value += 1
            com.agentr.tools.BackgroundTasks.finished(id, job.status(), "shell_output", seen = { job.reported }, markSeen = { job.reported = true })
            runCatching { shell.exec("rm -f ${q(job.pidFile)}", 5_000) }
        }
        return job
    }

    /** Waits until the job ends, [until] appears in its new output, or [timeoutMs] passes. */
    suspend fun await(job: ShellJob, timeoutMs: Long, until: String? = null) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.done && System.currentTimeMillis() < deadline) {
            if (until != null && job.since(job.cursor).first.contains(until, ignoreCase = true)) return
            delay(250)
        }
    }

    /** SIGTERM to the process group, then SIGKILL if it is still alive after [graceMs]. */
    suspend fun kill(job: ShellJob, graceMs: Long = 3_000) {
        if (job.done) return
        job.killed = true
        val pid = runCatching { job.shell.exec("cat ${q(job.pidFile)} 2>/dev/null", 5_000).stdout.trim() }.getOrDefault("")
        if (pid.toIntOrNull() != null) {
            job.shell.exec("kill -TERM -$pid 2>/dev/null; kill -TERM $pid 2>/dev/null; true", 5_000)
            await(job, graceMs)
            if (!job.done) job.shell.exec("kill -KILL -$pid 2>/dev/null; kill -KILL $pid 2>/dev/null; true", 5_000)
        }
        await(job, 1_500)
        if (!job.done) runCatching { job.process.destroy() }
        await(job, 1_500)
    }

    /** Forgets finished jobs beyond the 30 most recent and deletes logs older than a day. */
    private fun prune(context: Context) {
        val finished = all().filter { it.done }
        if (finished.size > 30) finished.take(finished.size - 30).forEach { jobs.remove(it.id) }
        val dir = File(context.cacheDir, "shell-jobs")
        val limit = System.currentTimeMillis() - 24 * 3600_000L
        dir.listFiles()?.filter { it.lastModified() < limit && jobs.values.none { j -> j.logFile == it } }?.forEach { it.delete() }
    }
}

internal fun formatDuration(ms: Long): String = when {
    ms < 60_000 -> String.format(Locale.US, "%.1f s", ms / 1000.0)
    else -> "${ms / 60_000} min ${(ms % 60_000) / 1000} s"
}

/** Keeps the start and, above all, the end (where errors usually are) of long output. */
internal fun headTail(text: String, max: Int, logPath: String?): String {
    if (text.length <= max) return text
    val head = max / 3
    val tail = max - head
    val omitted = text.length - head - tail
    val where = logPath?.let { " (full output: $it)" }.orEmpty()
    return text.take(head) + "\n\n… [$omitted characters omitted$where] …\n\n" + text.takeLast(tail)
}
