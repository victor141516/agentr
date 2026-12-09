package com.agentr.tools.shell

import com.agentr.device.DeviceCapabilities
import com.agentr.device.PrivilegedShell
import com.agentr.device.ShizukuState
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolOutput
import com.agentr.tools.ToolRisk
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.int
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import java.io.IOException

fun shellTools(): List<AgentTool> = listOf(runShell, shellOutput, shellKill, shellJobs)

private const val OUTPUT_LIMIT = 12_000
/** Tool calls are cut at 180 s by the agent loop, so a single call never waits longer than this. */
private const val MAX_WAIT_S = 150
private val SHELL = ToolCategory.SHELL

private fun ToolContext.shell(): PrivilegedShell =
    PrivilegedShell.available(context) ?: fail(noShellMessage(DeviceCapabilities.shizukuState(context)))

private fun job(id: String): ShellJob =
    ShellJobs.get(id) ?: fail("No job '$id'. Jobs are lost when Agentr restarts; use shell_jobs to list the current ones.")

/** New output since the last read (advancing the cursor), optionally filtered, with head+tail truncation. */
private fun takeNew(j: ShellJob, filter: Regex?, tailLines: Int?): String {
    val (raw, lost) = j.since(j.cursor)
    j.cursor += raw.length
    var text = raw.trimEnd()
    if (filter != null) text = text.lineSequence().filter { filter.containsMatchIn(it) }.joinToString("\n")
    if (tailLines != null) text = text.lines().takeLast(tailLines).joinToString("\n")
    val prefix = if (lost) "[earlier output only in ${j.logFile.path}]\n" else ""
    return prefix + headTail(text, OUTPUT_LIMIT, j.logFile.path)
}

private fun report(j: ShellJob, output: String, label: String? = null): ToolOutput {
    if (j.done) j.reported = true
    val head = buildString {
        append(label ?: "Job ${j.id}").append(": ").append(j.status()).append(" after ").append(formatDuration(j.elapsedMs()))
    }
    val body = if (output.isBlank()) "(no new output)" else output
    val tail = if (!j.done) "\n\nStill running as job ${j.id}. Use shell_output(job_id=\"${j.id}\", wait_seconds=…) to follow it or shell_kill to stop it." else ""
    return ToolOutput("$head\n$body$tail")
}

private val runShell = tool(
    name = "run_shell",
    title = "Ejecutar comando de shell",
    category = SHELL,
    description = "Runs a command with `sh -c` with ADB shell privileges through Shizuku (or as root when Shizuku is unavailable and the " +
        "device is rooted); stdout and stderr are merged. Useful for things no dedicated tool covers: pm, am, settings, cmd, svc, dumpsys, " +
        "input, wm, getprop, scripts. It waits up to timeout_seconds (default 30, max 150); if the command is still running then, it is " +
        "NOT killed: it keeps running as a background job and you get a job_id for shell_output / shell_kill. With background=true it " +
        "returns the job_id at once (use it for builds, servers, downloads). Long output keeps its start and end. Prefer dedicated tools " +
        "when they exist; avoid interactive commands.",
    parameters = schema {
        string("command", "Shell command line.", required = true)
        integer("timeout_seconds", "How long to wait for it to finish before leaving it in the background (default 30, max 150).")
        boolean("background", "Start it and return a job_id immediately, without waiting.")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { "Ejecutar «${it.str("command").orEmpty().ellipsize(60)}»" },
) { args ->
    val command = args.reqStr("command")
    val shell = shell()
    val j = try { ShellJobs.start(context, shell, command, conversationId) } catch (e: IOException) {
        return@tool ToolOutput.error("Could not start the command (${shell.label}): ${e.message}")
    }
    com.agentr.agent.AgentService.start(context)
    if (args.bool("background") == true) {
        return@tool ok("Started job ${j.id} (${shell.label}). Follow it with shell_output(job_id=\"${j.id}\", wait_seconds=…); stop it with shell_kill.")
    }
    val waitS = (args.int("timeout_seconds") ?: 30).coerceIn(1, MAX_WAIT_S)
    ShellJobs.await(j, waitS * 1000L)
    val out = takeNew(j, null, null)
    if (!j.done) return@tool report(j, out, "Still running after $waitS s (job ${j.id}, ${shell.label})")
    j.reported = true
    ToolOutput(
        "Exit code ${j.exitCode} (${shell.label}, ${formatDuration(j.elapsedMs())})\n" + out.ifBlank { "(no output)" },
        isError = (j.exitCode ?: 0) < 0,
    )
}

private val shellOutput = tool(
    name = "shell_output",
    title = "Salida de un trabajo de shell",
    category = SHELL,
    description = "Read the NEW output of a background shell job since the last read, plus its status (running / exited N / killed) and " +
        "duration. wait_seconds waits until the job ends (or until_text appears in the new output) instead of sleeping blindly. " +
        "filter keeps only lines matching a regex; tail_lines keeps only the last N lines. The full log is in the file it names.",
    parameters = schema {
        string("job_id", "Job id returned by run_shell", required = true)
        integer("wait_seconds", "Wait up to this long for the job to finish or for until_text (default 0, max 150)")
        string("until_text", "Return as soon as this text (case-insensitive) appears in the new output, e.g. 'BUILD SUCCESSFUL'")
        string("filter", "Only return lines matching this regular expression (e.g. 'error|warning|FAIL')")
        integer("tail_lines", "Only return the last N lines of the new output")
        boolean("from_start", "Return the output from the beginning instead of only the new part")
    },
    summary = { "Salida del trabajo ${it.str("job_id")}" },
) { args ->
    val j = job(args.reqStr("job_id"))
    val filter = args.str("filter")?.takeIf { it.isNotEmpty() }?.let {
        try { Regex(it, RegexOption.IGNORE_CASE) } catch (e: IllegalArgumentException) { fail("Invalid filter: ${e.message}") }
    }
    if (args.bool("from_start") == true) j.cursor = 0
    val waitS = (args.int("wait_seconds") ?: 0).coerceIn(0, MAX_WAIT_S)
    if (waitS > 0) ShellJobs.await(j, waitS * 1000L, args.str("until_text")?.takeIf { it.isNotEmpty() })
    report(j, takeNew(j, filter, args.int("tail_lines")?.coerceIn(1, 5000)))
}

private val shellKill = tool(
    name = "shell_kill",
    title = "Detener trabajo de shell",
    category = SHELL,
    description = "Stop a background shell job and all its child processes (SIGTERM to the process group, then SIGKILL). Returns its last output.",
    parameters = schema { string("job_id", "Job id returned by run_shell", required = true) },
    risk = ToolRisk.SENSITIVE,
    summary = { "Detener trabajo ${it.str("job_id")}" },
) { args ->
    val j = job(args.reqStr("job_id"))
    if (j.done) return@tool report(j, takeNew(j, null, 40), "Job ${j.id} had already finished")
    ShellJobs.kill(j)
    report(j, takeNew(j, null, 40))
}

private val shellJobs = tool(
    name = "shell_jobs",
    title = "Trabajos de shell",
    category = SHELL,
    description = "List background shell jobs started in this Agentr session: id, status, duration, output size and command.",
    summary = { "Listar trabajos de shell" },
) { _ ->
    val all = ShellJobs.all()
    if (all.isEmpty()) return@tool ok("No shell jobs.")
    ok(all.joinToString("\n") { j ->
        val unread = j.total - j.cursor
        "${j.id}: ${j.status()}, ${formatDuration(j.elapsedMs())}, ${j.total} chars output ($unread unread) — ${j.command.ellipsize(80)}"
    })
}

private fun noShellMessage(state: ShizukuState): String {
    val status = when (state) {
        ShizukuState.NOT_INSTALLED -> "Shizuku is not installed and the device is not rooted."
        ShizukuState.NOT_RUNNING -> "Shizuku is installed but not running."
        ShizukuState.NO_PERMISSION -> "Shizuku is running but Agentr has not been granted access."
        ShizukuState.GRANTED -> "Shizuku stopped responding."
    }
    return "$status Shell commands need Shizuku or root. Ask the user to install Shizuku (Play Store or shizuku.rikka.app), start it " +
        "(Android 11+: with Wireless debugging, following the guide in the Shizuku app; it must be restarted after each reboot) and then " +
        "grant Agentr access in Agentr › Ajustes › Permisos."
}
