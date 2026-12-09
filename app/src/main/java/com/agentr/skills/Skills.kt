package com.agentr.skills

import android.content.Context
import com.agentr.device.PrivilegedShell
import java.io.File

/**
 * Agent Skills (agentskills.io): a folder with a SKILL.md whose YAML frontmatter has `name` and `description`.
 * Only name + description go into the system prompt ("progressive disclosure"); the agent reads the full
 * SKILL.md with read_file when a task matches.
 *
 * Global skills live in the app (filesDir/skills/<name>/SKILL.md) and are managed from Ajustes › Skills.
 * Project skills come from the working directory: `.agents/skills/` (the cross-agent standard used by Codex,
 * Cursor, Gemini CLI, OpenCode, Copilot…) and `.claude/skills/` (Claude Code).
 */
data class Skill(
    val name: String,
    val description: String,
    /** Absolute path of SKILL.md. */
    val path: String,
    val source: Source,
    /** `disable-model-invocation: true`: only the user can invoke it, so it stays out of the model's catalog. */
    val userInvoked: Boolean = false,
) {
    enum class Source { GLOBAL, PROJECT }
}

object Skills {
    val PROJECT_DIRS = listOf(".agents/skills", ".claude/skills")
    /** Instruction files of a project, in order of preference (AGENTS.md is the open standard). */
    val INSTRUCTION_FILES = listOf("AGENTS.md", "CLAUDE.md")
    private const val MAX_INSTRUCTIONS_CHARS = 20_000

    fun globalDir(context: Context) = File(context.filesDir, "skills").apply { mkdirs() }

    /** name/description from the YAML frontmatter (simple `key: value` lines, quotes stripped, `>`/`|` blocks). */
    fun parseFrontmatter(text: String): Map<String, String> {
        val lines = text.replace("\r", "").lines()
        if (lines.firstOrNull()?.trim() != "---") return emptyMap()
        val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
        if (end < 0) return emptyMap()
        val out = LinkedHashMap<String, String>()
        var i = 1
        while (i <= end) {
            val line = lines[i]
            val m = Regex("^([A-Za-z0-9_-]+):\\s*(.*)$").find(line)
            if (m != null && !line.startsWith(" ")) {
                val key = m.groupValues[1]
                var value = m.groupValues[2].trim()
                if (value == ">" || value == "|" || value == ">-" || value == "|-") {
                    val block = StringBuilder()
                    while (i + 1 <= end && (lines[i + 1].startsWith(" ") || lines[i + 1].isBlank())) {
                        i++; block.append(lines[i].trim()).append(' ')
                    }
                    value = block.toString().trim()
                }
                out[key] = value.trim().removeSurrounding("\"").removeSurrounding("'")
            }
            i++
        }
        return out
    }

    /** Markdown body after the frontmatter. */
    fun body(text: String): String {
        val lines = text.replace("\r", "").lines()
        if (lines.firstOrNull()?.trim() != "---") return text
        val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
        return if (end < 0) text else lines.drop(end + 2).joinToString("\n").trimStart()
    }

    fun validName(name: String) = Regex("^[a-z0-9]+(-[a-z0-9]+)*$").matches(name) && name.length <= 64

    /** Lowercase-hyphen version of a free name ("Revisar PRs" → "revisar-prs"). */
    fun slug(text: String): String = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "").lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(64).trim('-')

    fun global(context: Context): List<Skill> = globalDir(context).listFiles().orEmpty()
        .mapNotNull { dir -> File(dir, "SKILL.md").takeIf { it.isFile }?.let { read(it.readText(), it.absolutePath, Skill.Source.GLOBAL, dir.name) } }
        .sortedBy { it.name }

    private fun read(text: String, path: String, source: Skill.Source, dirName: String): Skill {
        val fm = parseFrontmatter(text)
        return Skill(
            fm["name"]?.takeIf { it.isNotBlank() } ?: dirName, fm["description"].orEmpty(), path, source,
            userInvoked = fm["disable-model-invocation"]?.trim()?.lowercase() == "true",
        )
    }

    /** Writes a global skill; [content] must be a full SKILL.md (frontmatter included). */
    fun saveGlobal(context: Context, name: String, content: String): File {
        val dir = File(globalDir(context), name).apply { mkdirs() }
        return File(dir, "SKILL.md").apply { writeText(content) }
    }

    fun deleteGlobal(context: Context, name: String) = File(globalDir(context), name).deleteRecursively()

    /** SKILL.md text for a new skill written by the user. */
    fun template(name: String, description: String, body: String) = buildString {
        append("---\nname: ").append(name).append('\n')
        append("description: ").append(description.replace('\n', ' ').trim().ifEmpty { name }).append('\n')
        append("---\n\n").append(body.trim()).append('\n')
    }

    /**
     * Skills the model may use in a conversation: project skills of [project] first (they win name collisions),
     * then global ones. Skills without a description or marked user-invoked are left out, as the spec advises.
     */
    fun catalog(global: List<Skill>, project: ProjectContext?): List<Skill> {
        val proj = project?.skills.orEmpty()
        return (proj + global.filter { g -> proj.none { it.name == g.name } })
            .filter { it.description.isNotBlank() && !it.userInvoked }
    }

    // ---- Project (working directory) ---------------------------------------------------------------

    /** Project context loaded for a working directory: instructions file and skills. */
    data class ProjectContext(val dir: String, val instructionsFile: String?, val instructions: String?, val skills: List<Skill>)

    private val cache = HashMap<String, Pair<Long, ProjectContext>>()

    /** Reads AGENTS.md (or CLAUDE.md) and the project skills, through Shizuku when the app cannot reach the folder. */
    suspend fun project(context: Context, dir: String): ProjectContext {
        cache[dir]?.let { (at, ctx) -> if (System.currentTimeMillis() - at < 30_000) return ctx }
        val ctx = loadProject(context, dir.trimEnd('/'))
        cache[dir] = System.currentTimeMillis() to ctx
        return ctx
    }

    fun invalidate(dir: String) { cache.remove(dir) }

    private suspend fun loadProject(context: Context, dir: String): ProjectContext {
        val native = File(dir).let { it.isDirectory && it.list() != null }
        val shell = if (native) null else PrivilegedShell.available(context)
        suspend fun readText(path: String): String? = if (shell == null) {
            File(path).takeIf { it.isFile && it.canRead() }?.readText()
        } else {
            val q = "'" + path.replace("'", "'\\''") + "'"
            runCatching { shell.execBytes("[ -f $q ] && cat $q", 10_000).decodeToString() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        suspend fun skillFiles(root: String): List<String> = if (shell == null) {
            File(root).listFiles().orEmpty().map { File(it, "SKILL.md") }.filter { it.isFile }.map { it.absolutePath }
        } else {
            val q = "'" + root.replace("'", "'\\''") + "'"
            runCatching { shell.execBytes("ls -1 $q/*/SKILL.md 2>/dev/null; exit 0", 10_000).decodeToString() }
                .getOrDefault("").lines().filter { it.isNotBlank() }
        }
        var file: String? = null
        var instructions: String? = null
        for (name in INSTRUCTION_FILES) {
            val text = readText("$dir/$name") ?: continue
            file = "$dir/$name"
            instructions = if (text.length > MAX_INSTRUCTIONS_CHARS) text.take(MAX_INSTRUCTIONS_CHARS) + "\n\n[… truncated; read_file $file for the rest]" else text
            break
        }
        val skills = PROJECT_DIRS.flatMap { sub ->
            skillFiles("$dir/$sub").mapNotNull { path ->
                readText(path)?.let { read(it, path, Skill.Source.PROJECT, File(path).parentFile?.name ?: "skill") }
            }
        }.distinctBy { it.name }
        return ProjectContext(dir, file, instructions, skills)
    }
}
