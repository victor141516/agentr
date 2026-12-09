package com.agentr.tools.skills

import com.agentr.device.PrivilegedShell
import com.agentr.skills.Skills
import com.agentr.skills.SkillsSh
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolOutput
import com.agentr.tools.fail
import com.agentr.tools.int
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.resolvePath
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import java.io.File

fun skillTools(): List<AgentTool> = listOf(setWorkingDirectory, searchSkills, installSkill)

private const val ACCEPT = "Sí, trabajar ahí"
private const val REJECT = "No"

private val setWorkingDirectory = tool(
    name = "set_working_directory",
    title = "Directorio de trabajo",
    category = ToolCategory.FILES,
    description = "Ask the user to make a folder this conversation's working directory, before working on a software project or " +
        "any folder with its own conventions. If they accept, the project's AGENTS.md (or CLAUDE.md) and its skills " +
        "(.agents/skills, .claude/skills) become part of your instructions from the next step on, and relative paths you " +
        "mention should be taken as relative to it. Pass an empty path to stop working on a project. The user may refuse.",
    parameters = schema {
        string("path", "Absolute folder path (e.g. /data/local/tmp/agentr/rootfs/root/apps/distrans), or empty to clear it", required = true)
        string("reason", "One short sentence for the user: what you will do there")
    },
    summary = { a -> "Trabajar en ${a.str("path").orEmpty().ifBlank { "(ningún proyecto)" }}" },
) { args ->
    val raw = args.str("path")?.trim().orEmpty()
    if (raw.isEmpty()) {
        graph.conversations.update(conversationId, touch = false) { it.copy(workingDirectory = null) }
        return@tool ok("Working directory cleared.")
    }
    val dir = resolvePath(raw).file.absoluteFile.normalize().path.trimEnd('/')
    val exists = io {
        File(dir).isDirectory || PrivilegedShell.available(context)
            ?.exec("[ -d '${dir.replace("'", "'\\''")}' ]", 5_000)?.exitCode == 0
    }
    if (!exists) fail("'$dir' is not a folder.")
    val project = Skills.project(context, dir)
    val found = buildList {
        project.instructionsFile?.let { add(File(it).name) }
        if (project.skills.isNotEmpty()) add("${project.skills.size} skill(s)")
    }.joinToString(" y ")
    val question = buildString {
        append("Agentr quiere trabajar en $dir")
        args.str("reason")?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.trim().removeSuffix(".")) }
        append(".")
        if (found.isNotEmpty()) append(" Usará su $found.")
    }
    val answer = graph.agent.askUser(conversationId, callId, question, listOf(ACCEPT, REJECT), allowOther = false)
    if (answer != ACCEPT) return@tool ok("The user did NOT accept $dir as the working directory. Do not use it as the project; ask what they prefer.")
    Skills.invalidate(dir)
    graph.conversations.update(conversationId, touch = false) { it.copy(workingDirectory = dir) }
    ok(buildString {
        append("Working directory set to $dir.")
        if (project.instructionsFile != null) append(" Its ${File(project.instructionsFile).name} is now in your instructions.")
        if (project.skills.isNotEmpty()) append(" Project skills available: ${project.skills.joinToString { it.name }}.")
        if (found.isEmpty()) append(" It has no AGENTS.md and no skills.")
    })
}

private val searchSkills = tool(
    name = "search_skills",
    title = "Buscar skills",
    category = ToolCategory.FILES,
    description = "Search the public skills.sh directory of Agent Skills (reusable instructions for agents) by keywords. Returns " +
        "ids (owner/repo/skill), names and install counts. Install one with install_skill when the user wants it.",
    parameters = schema {
        string("query", "Keywords, e.g. 'react', 'pdf', 'code review'", required = true)
        integer("limit", "Maximum results (default 10, max 30)")
    },
    summary = { a -> "Buscar skills: ${a.str("query")}" },
) { args ->
    val results = try { SkillsSh.search(graph, args.reqStr("query"), (args.int("limit") ?: 10).coerceIn(1, 30)) } catch (e: Exception) {
        fail("Could not search skills.sh: ${e.message}")
    }
    if (results.isEmpty()) return@tool ok("No skills found.")
    val installed = Skills.global(context).map { it.name }.toSet()
    ok(results.joinToString("\n") { r ->
        "${r.id} — ${r.name} (${r.installs} installs)${if (r.name in installed) " [installed]" else ""}"
    })
}

private val installSkill = tool(
    name = "install_skill",
    title = "Instalar skill",
    category = ToolCategory.FILES,
    description = "Install a skill from skills.sh as a GLOBAL skill (available in every conversation, listed in Ajustes › Skills). " +
        "Pass the id returned by search_skills (owner/repo/skill). Only install skills the user asked for.",
    parameters = schema { string("id", "skills.sh id, e.g. vercel-labs/agent-skills/web-design-guidelines", required = true) },
    risk = com.agentr.tools.ToolRisk.SENSITIVE,
    summary = { a -> "Instalar skill ${a.str("id")}" },
) { args ->
    val name = try { SkillsSh.install(context, graph, args.reqStr("id")) } catch (e: Exception) {
        fail("Could not install it: ${e.message}")
    }
    val skill = Skills.global(context).firstOrNull { it.name == name }
    ToolOutput("Installed global skill '$name'${skill?.let { ": ${it.description}" }.orEmpty()}. It is listed in your skills from the next step.")
}
