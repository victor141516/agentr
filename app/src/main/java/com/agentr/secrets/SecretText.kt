package com.agentr.secrets

import java.net.URLEncoder
import java.util.Base64

/**
 * The pure rules of the user's secrets (no Android; unit-tested). The agent only knows a secret's name and writes
 * `{{secret:NAME}}`; code puts the value in when a tool runs, and takes it out of everything the agent or the AI
 * provider could read.
 */
object SecretText {
    private val NAME = Regex("""^[A-Z][A-Z0-9_]{1,39}$""")
    private val REF = Regex("""\{\{secret:([A-Z][A-Z0-9_]{1,39})\}\}""")

    /** Shorter values would match ordinary text (a 4-digit PIN), so they are not looked for in outputs. */
    const val MIN_HIDDEN = 8
    private const val MIN_LINE = 20
    private const val ENV = "AGENTR_SECRET_"

    fun validName(name: String) = NAME.matches(name)

    fun ref(name: String) = "{{secret:$name}}"

    fun refs(text: String): List<String> = REF.findAll(text).map { it.groupValues[1] }.distinct().toList()

    /** [text] with each reference replaced by its value; names without a value are left as they are. */
    fun resolve(text: String, value: (String) -> String?): String =
        REF.replace(text) { m -> value(m.groupValues[1]) ?: m.value }

    /** Breaks references in untrusted text, so content from a box can never pull a secret in. */
    fun defuse(text: String): String = text.replace("{{secret:", "{{ secret:")

    // ---- Shell -------------------------------------------------------------------------------------------------

    fun envName(name: String) = ENV + name

    /**
     * [command] with each reference turned into an expansion of its environment variable, quoted for where it is, so the
     * value is not in the command given to the shell (the programs it runs may still get it as an argument): closed and reopened inside single quotes, bare inside double quotes, and
     * quoted elsewhere. Null when a reference is after a here-document starts, where quotes are literal.
     */
    fun shellCommand(command: String): String? {
        val out = StringBuilder()
        var quote = ' '
        var heredoc = false
        var i = 0
        while (i < command.length) {
            val m = if (command[i] == '{') REF.matchAt(command, i) else null
            if (m != null) {
                if (heredoc) return null
                val v = "\${" + envName(m.groupValues[1]) + "}"
                out.append(
                    when (quote) {
                        '\'' -> "'\"$v\"'"
                        '"' -> v
                        else -> "\"$v\""
                    },
                )
                i = m.range.last + 1
                continue
            }
            val c = command[i]
            when {
                quote == '\'' -> if (c == '\'') quote = ' '
                c == '\\' && i + 1 < command.length && command[i + 1] != '{' -> { out.append(c); i++ }
                quote == '"' -> if (c == '"') quote = ' '
                c == '\'' || c == '"' -> quote = c
                // A comment runs to the end of the line and its quotes mean nothing.
                c == '#' && (i == 0 || command[i - 1].isWhitespace() || command[i - 1] == ';') -> {
                    val end = command.indexOf('\n', i).let { if (it < 0) command.length else it }
                    out.append(command, i, end)
                    i = end
                    continue
                }
                c == '<' && command.startsWith("<<", i) -> {
                    if (command.startsWith("<<<", i)) { out.append("<<"); i += 2 } else heredoc = true
                }
            }
            out.append(command[i])
            i++
        }
        return out.toString()
    }

    /** Lines that define the variables; the shell reads them from its standard input. */
    fun shellExports(values: Map<String, String>): String =
        values.entries.joinToString("") { (n, v) -> "export ${envName(n)}='" + v.replace("'", "'\\''") + "'\n" }

    // ---- Hiding ------------------------------------------------------------------------------------------------

    /** Finds the values of [secrets] (name to value), also in the usual encodings, and puts the name instead. */
    class Hider(secrets: Map<String, String>) {
        /** What to look for, longest first, with its replacement. */
        private val patterns: List<Pair<String, String>> = secrets.flatMap { (name, value) -> patternsOf(name, value) }
            .distinctBy { it.first }.sortedByDescending { it.first.length }

        val isEmpty get() = patterns.isEmpty()

        fun hide(text: String): String {
            var t = text
            for ((find, put) in patterns) if (t.contains(find)) t = t.replace(find, put)
            return t
        }

        /** Length of the end of [text] that could be the start of a value (to wait for the rest before showing it). */
        fun pending(text: String): Int {
            var longest = 0
            for ((find, _) in patterns) {
                for (n in minOf(find.length - 1, text.length) downTo longest + 1) {
                    if (text.regionMatches(text.length - n, find, 0, n)) { longest = n; break }
                }
            }
            return longest
        }
    }

    private fun patternsOf(name: String, value: String): List<Pair<String, String>> {
        if (value.length < MIN_HIDDEN) return emptyList()
        val encoded = "[secret $name, encoded]"
        val out = mutableListOf(value to ref(name))
        // A key of several lines may be printed with other line breaks, or in part.
        if ('\n' in value) value.lines().map { it.trim() }.filter { it.length >= MIN_LINE && !it.startsWith("-----") }
            .forEach { out += it to encoded }
        val url = URLEncoder.encode(value, "UTF-8")
        val json = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        listOf(url, url.replace("+", "%20"), json, json.replace("/", "\\/")).forEach { out += it to encoded }
        base64Forms(value.toByteArray()).forEach { out += it to encoded }
        return out.filter { it.first == value || it.first.length >= MIN_HIDDEN }
    }

    /**
     * How [bytes] look inside base64, at each of the three alignments it can have in a longer text ("user:password"),
     * without the characters shared with its neighbours.
     */
    private fun base64Forms(bytes: ByteArray): List<String> = (0..2).flatMap { shift ->
        val padded = ByteArray(shift) + bytes
        listOf(Base64.getEncoder(), Base64.getUrlEncoder()).map { e ->
            val s = e.withoutPadding().encodeToString(padded)
            s.substring(if (shift == 0) 0 else shift + 1, if (padded.size % 3 == 0) s.length else s.length - 1)
        }
    }

    /** Hides values in a stream: a value split between two chunks is caught, and only a possible start of one waits. */
    class StreamHider(private val hider: Hider) {
        private var held = ""

        fun next(chunk: String): String {
            val text = hider.hide(held + chunk)
            val keep = hider.pending(text)
            held = text.substring(text.length - keep)
            return text.substring(0, text.length - keep)
        }

        fun end(): String = held.also { held = "" }
    }
}
