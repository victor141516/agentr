package com.agentr.tools.shell

import com.agentr.device.DeviceCapabilities
import com.agentr.device.PrivilegedShell
import com.agentr.device.ShizukuState
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolOutput
import com.agentr.tools.ToolRisk
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.int
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool

fun shellTools(): List<AgentTool> = listOf(runShell)

private const val STDOUT_LIMIT = 12_000
private const val STDERR_LIMIT = 4_000

private val runShell = tool(
    name = "run_shell",
    title = "Ejecutar comando de shell",
    category = ToolCategory.SHELL,
    description = "Runs a command with `sh -c` with ADB shell privileges through Shizuku (or as root when Shizuku is unavailable and the " +
        "device is rooted). Useful for things no dedicated tool covers: pm (list/disable/grant), am (start/broadcast/force-stop), " +
        "settings get/put (system/secure/global), cmd (wifi, bluetooth_manager, notification…), svc, dumpsys, input, wm, getprop. " +
        "Prefer dedicated tools when they exist. Output is truncated to about 12000 characters; avoid interactive or endless commands.",
    parameters = schema {
        string("command", "Shell command line.", required = true)
        integer("timeout_seconds", "Kill the command after this many seconds (default 30, max 300).")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { "Ejecutar «${it.str("command").orEmpty().ellipsize(60)}»" },
) { args ->
    val command = args.reqStr("command")
    val timeoutSeconds = (args.int("timeout_seconds") ?: 30).coerceIn(1, 300)
    val shell = PrivilegedShell.available(context) ?: fail(noShellMessage(DeviceCapabilities.shizukuState(context)))
    val result = shell.exec(command, timeoutSeconds * 1000L)
    val text = buildString {
        append("Exit code ").append(result.exitCode).append(" (").append(shell.label).append(")\n")
        val stdout = result.stdout.trimEnd()
        val stderr = result.stderr.trimEnd()
        if (stdout.isNotEmpty()) append("stdout:\n").append(stdout.ellipsize(STDOUT_LIMIT)).append('\n')
        if (stderr.isNotEmpty()) append("stderr:\n").append(stderr.ellipsize(STDERR_LIMIT)).append('\n')
        if (stdout.isEmpty() && stderr.isEmpty()) append("(no output)")
    }
    ToolOutput(text.trimEnd(), isError = result.exitCode < 0)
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
