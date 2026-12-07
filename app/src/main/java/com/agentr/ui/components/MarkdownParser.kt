package com.agentr.ui.components

import androidx.compose.ui.text.style.TextAlign

/** Block-level Markdown tree produced by [MarkdownParser]. Inline text stays raw and is styled at render time. */
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class Code(val language: String, val code: String) : MdBlock
    data class ListBlock(val ordered: Boolean, val start: Int, val items: List<MdListItem>) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data object Rule : MdBlock
    data class Table(val header: List<String>, val alignments: List<TextAlign>, val rows: List<List<String>>) : MdBlock
}

/** [checked] is null for regular items and true/false for task list items. */
data class MdListItem(val checked: Boolean?, val blocks: List<MdBlock>)

/** Small GitHub-flavoured Markdown block parser tuned for model output (tolerates unterminated fences while streaming). */
object MarkdownParser {
    private val fenceRe = Regex("^ {0,3}(`{3,}|~{3,})\\s*([^`\\s]*).*$")
    private val headingRe = Regex("^ {0,3}(#{1,6})\\s+(.*?)(\\s+#+)?\\s*$")
    private val ruleRe = Regex("^ {0,3}([-*_])(\\s*\\1){2,}\\s*$")
    private val listRe = Regex("^( *)([-*+]|\\d{1,9}[.)])(?:[ ]+(.*))?$")
    private val quoteRe = Regex("^ {0,3}> ?(.*)$")
    private val tableSepRe = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
    private val taskRe = Regex("^\\[([ xX])]\\s+(.*)$", RegexOption.DOT_MATCHES_ALL)

    fun parse(source: String): List<MdBlock> =
        parseLines(source.replace("\r\n", "\n").replace("\t", "    ").split('\n'))

    private fun parseLines(lines: List<String>): List<MdBlock> {
        val out = ArrayList<MdBlock>()
        val paragraph = ArrayList<String>()
        fun flush() {
            if (paragraph.isNotEmpty()) {
                out += MdBlock.Paragraph(paragraph.joinToString("\n") { it.trim() })
                paragraph.clear()
            }
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                flush(); i++; continue
            }
            val fence = fenceRe.matchEntire(line)
            if (fence != null) {
                flush()
                val marker = fence.groupValues[1]
                val indent = line.indexOfFirst { it != ' ' }
                val code = ArrayList<String>()
                i++
                while (i < lines.size && !isClosingFence(lines[i], marker)) {
                    code += lines[i].dropIndent(indent)
                    i++
                }
                i++ // closing fence (or past the end while streaming)
                out += MdBlock.Code(fence.groupValues[2], code.joinToString("\n"))
                continue
            }
            val heading = headingRe.matchEntire(line)
            if (heading != null) {
                flush()
                out += MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2])
                i++; continue
            }
            if (ruleRe.matches(line)) {
                flush()
                out += MdBlock.Rule
                i++; continue
            }
            if (quoteRe.matches(line)) {
                flush()
                val quoted = ArrayList<String>()
                while (i < lines.size) {
                    val m = quoteRe.matchEntire(lines[i])
                    when {
                        m != null -> quoted += m.groupValues[1]
                        // Lazy continuation of a quoted paragraph.
                        lines[i].isNotBlank() && quoted.lastOrNull()?.isNotBlank() == true && !startsBlock(lines[i]) -> quoted += lines[i]
                        else -> break
                    }
                    i++
                }
                out += MdBlock.Quote(parseLines(quoted))
                continue
            }
            if (line.contains('|') && i + 1 < lines.size && lines[i + 1].contains('-') && tableSepRe.matches(lines[i + 1])) {
                flush()
                val header = splitRow(line)
                val alignments = splitRow(lines[i + 1]).map { cell ->
                    val c = cell.trim()
                    when {
                        c.startsWith(':') && c.endsWith(':') -> TextAlign.Center
                        c.endsWith(':') -> TextAlign.End
                        else -> TextAlign.Start
                    }
                }
                i += 2
                val rows = ArrayList<List<String>>()
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    rows += splitRow(lines[i])
                    i++
                }
                val columns = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0)
                out += MdBlock.Table(
                    header = header.padTo(columns),
                    alignments = List(columns) { alignments.getOrElse(it) { TextAlign.Start } },
                    rows = rows.map { it.padTo(columns) },
                )
                continue
            }
            if (listRe.matches(line)) {
                flush()
                val (list, next) = parseList(lines, i)
                out += list
                i = next
                continue
            }
            paragraph += line
            i++
        }
        flush()
        return out
    }

    private fun parseList(lines: List<String>, start: Int): Pair<MdBlock.ListBlock, Int> {
        val first = listRe.matchEntire(lines[start])!!
        val baseIndent = first.groupValues[1].length
        val ordered = first.groupValues[2].last().let { it == '.' || it == ')' }
        val startNumber = if (ordered) first.groupValues[2].dropLast(1).toIntOrNull() ?: 1 else 1
        val nestedIndent = baseIndent + 2
        val items = ArrayList<MdListItem>()

        var i = start
        while (i < lines.size) {
            val m = listRe.matchEntire(lines[i]) ?: break
            val indent = m.groupValues[1].length
            val isOrdered = m.groupValues[2].last().let { it == '.' || it == ')' }
            if (indent < baseIndent || indent >= nestedIndent || isOrdered != ordered) break

            val contentIndent = indent + m.groupValues[2].length + 1
            val body = arrayListOf(m.groupValues[3])
            i++
            while (i < lines.size) {
                val l = lines[i]
                if (l.isBlank()) {
                    val next = (i + 1 until lines.size).firstOrNull { lines[it].isNotBlank() } ?: break
                    if (indentOf(lines[next]) >= nestedIndent) {
                        body += ""; i++; continue
                    }
                    break
                }
                val lineIndent = indentOf(l)
                when {
                    lineIndent >= nestedIndent -> body += l.dropIndent(minOf(lineIndent, contentIndent))
                    listRe.matches(l) || startsBlock(l) -> break
                    body.last().isNotBlank() -> body += l.trim()
                    else -> break
                }
                i++
            }

            val firstLine = body.first()
            val task = taskRe.matchEntire(firstLine)
            val checked = task?.groupValues?.get(1)?.let { it != " " }
            if (task != null) body[0] = task.groupValues[2]
            items += MdListItem(checked, parseLines(body))

            // Blank lines between sibling items keep the list going.
            while (i < lines.size && lines[i].isBlank()) {
                val next = (i until lines.size).firstOrNull { lines[it].isNotBlank() }
                val sibling = next?.let { listRe.matchEntire(lines[it]) }
                if (sibling != null && sibling.groupValues[1].length in baseIndent until nestedIndent) i = next else break
            }
        }
        return MdBlock.ListBlock(ordered, startNumber, items) to i
    }

    private fun startsBlock(line: String) =
        fenceRe.matches(line) || headingRe.matches(line) || ruleRe.matches(line) || quoteRe.matches(line)

    private fun isClosingFence(line: String, marker: String): Boolean {
        val t = line.trim()
        return t.length >= marker.length && t.all { it == marker[0] }
    }

    private fun indentOf(line: String) = line.indexOfFirst { it != ' ' }.let { if (it < 0) line.length else it }

    private fun String.dropIndent(n: Int): String {
        var k = 0
        while (k < n && k < length && this[k] == ' ') k++
        return substring(k)
    }

    private fun splitRow(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith('|')) t = t.substring(1)
        if (t.endsWith('|') && !t.endsWith("\\|")) t = t.dropLast(1)
        val cells = ArrayList<String>()
        val cell = StringBuilder()
        var k = 0
        var inCode = false
        while (k < t.length) {
            val c = t[k]
            when {
                c == '\\' && k + 1 < t.length && t[k + 1] == '|' -> { cell.append('|'); k++ }
                c == '`' -> { inCode = !inCode; cell.append(c) }
                c == '|' && !inCode -> { cells += cell.toString().trim(); cell.clear() }
                else -> cell.append(c)
            }
            k++
        }
        cells += cell.toString().trim()
        return cells
    }

    private fun List<String>.padTo(n: Int) = if (size >= n) take(n) else this + List(n - size) { "" }
}
