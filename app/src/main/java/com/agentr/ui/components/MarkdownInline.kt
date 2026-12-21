package com.agentr.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle

/** Styles applied to inline Markdown spans. */
internal data class InlineStyles(val code: SpanStyle, val link: TextLinkStyles, val dirty: SpanStyle = SpanStyle())

private const val ESCAPABLE = "\\`*_{}[]()#+-.!|~<>\"'"

/** Appends [text] with emphasis, strikethrough, inline code, links and autolinks rendered as spans. */
internal fun AnnotatedString.Builder.appendInline(text: String, styles: InlineStyles) {
    var i = 0
    val plain = StringBuilder()
    fun flushPlain() {
        if (plain.isNotEmpty()) { append(plain.toString()); plain.clear() }
    }

    while (i < text.length) {
        val c = text[i]
        when {
            // Safe mode: untrusted text between the markers, in the "dirty" colour (its Markdown was escaped already).
            c == com.agentr.safety.SafePolicy.DIRTY_START -> {
                val close = text.indexOf(com.agentr.safety.SafePolicy.DIRTY_END, i + 1)
                flushPlain()
                val end = if (close < 0) text.length else close
                withStyle(styles.dirty) { appendInline(text.substring(i + 1, end), styles.copy(link = styles.link)) }
                i = if (close < 0) text.length else close + 1
            }

            c == com.agentr.safety.SafePolicy.DIRTY_END -> i++

            c == '\\' && i + 1 < text.length && text[i + 1] in ESCAPABLE -> {
                plain.append(text[i + 1]); i += 2
            }

            c == '`' -> {
                val run = text.runLength(i, '`')
                val close = findRun(text, i + run, '`', run)
                if (close < 0) {
                    plain.append(text, i, i + run); i += run
                } else {
                    flushPlain()
                    var code = text.substring(i + run, close)
                    if (code.length > 2 && code.startsWith(' ') && code.endsWith(' ')) code = code.substring(1, code.length - 1)
                    withStyle(styles.code) { append(code) }
                    i = close + run
                }
            }

            (c == '*' || c == '_') && text.startsWith("$c$c", i) -> {
                val close = findDoubleClose(text, i + 2, c)
                if (close < 0 || !canOpen(text, i, 2, c)) {
                    plain.append(c).append(c); i += 2
                } else {
                    flushPlain()
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInline(text.substring(i + 2, close), styles) }
                    i = close + 2
                }
            }

            c == '*' || c == '_' -> {
                val close = findSingleClose(text, i + 1, c)
                if (close < 0 || !canOpen(text, i, 1, c)) {
                    plain.append(c); i++
                } else {
                    flushPlain()
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(text.substring(i + 1, close), styles) }
                    i = close + 1
                }
            }

            c == '~' && text.startsWith("~~", i) -> {
                val close = text.indexOf("~~", i + 2)
                if (close <= i + 2) {
                    plain.append("~~"); i += 2
                } else {
                    flushPlain()
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { appendInline(text.substring(i + 2, close), styles) }
                    i = close + 2
                }
            }

            c == '[' || (c == '!' && text.startsWith("![", i)) -> {
                val open = if (c == '!') i + 1 else i
                val link = parseLink(text, open)
                if (link == null) {
                    plain.append(c); i++
                } else {
                    flushPlain()
                    val label = link.label.ifBlank { link.url }
                    withLink(LinkAnnotation.Url(link.url, styles.link)) { appendInline(label, styles) }
                    i = link.end
                }
            }

            c == '<' -> {
                val close = text.indexOf('>', i + 1)
                val inner = if (close > 0) text.substring(i + 1, close) else ""
                if (inner.startsWith("http://") || inner.startsWith("https://") || inner.startsWith("mailto:")) {
                    flushPlain()
                    withLink(LinkAnnotation.Url(inner, styles.link)) { append(inner) }
                    i = close + 1
                } else {
                    plain.append(c); i++
                }
            }

            (c == 'h' && (text.startsWith("https://", i) || text.startsWith("http://", i))) &&
                (i == 0 || !text[i - 1].isLetterOrDigit()) -> {
                var end = i
                while (end < text.length && !text[end].isWhitespace() && text[end] != '<') end++
                while (end > i && text[end - 1] in ".,;:!?\"')]}*_") {
                    // Keep a closing parenthesis that belongs to the URL itself.
                    if (text[end - 1] == ')' && text.substring(i, end).count { it == '(' } >= text.substring(i, end).count { it == ')' }) break
                    end--
                }
                flushPlain()
                val url = text.substring(i, end)
                withLink(LinkAnnotation.Url(url, styles.link)) { append(url) }
                i = end
            }

            else -> {
                plain.append(c); i++
            }
        }
    }
    flushPlain()
}

private fun String.runLength(start: Int, ch: Char): Int {
    var k = start
    while (k < length && this[k] == ch) k++
    return k - start
}

/** Index of a backtick run of exactly [length] starting at or after [from], or -1. */
private fun findRun(text: String, from: Int, ch: Char, length: Int): Int {
    var k = from
    while (k < text.length) {
        if (text[k] == ch) {
            val run = text.runLength(k, ch)
            if (run == length) return k
            k += run
        } else k++
    }
    return -1
}

/** Opening delimiters must be followed by non-space; underscores additionally need a word boundary before them. */
private fun canOpen(text: String, at: Int, length: Int, ch: Char): Boolean {
    val after = text.getOrNull(at + length) ?: return false
    if (after.isWhitespace()) return false
    if (ch == '_' && at > 0 && text[at - 1].isLetterOrDigit()) return false
    return true
}

private fun canClose(text: String, at: Int, length: Int, ch: Char): Boolean {
    val before = text.getOrNull(at - 1) ?: return false
    if (before.isWhitespace()) return false
    if (ch == '_' && text.getOrNull(at + length)?.isLetterOrDigit() == true) return false
    return true
}

private fun findDoubleClose(text: String, from: Int, ch: Char): Int {
    var k = from + 1
    while (k < text.length - 1) {
        if (text[k] == ch && text[k + 1] == ch) {
            // Prefer the last delimiter of a longer run so `***x***` closes as bold(italic(x)).
            var end = k
            while (end + 2 < text.length && text[end + 2] == ch) end++
            if (canClose(text, end, 2, ch)) return end
            k = end + 2
        } else k++
    }
    return -1
}

private fun findSingleClose(text: String, from: Int, ch: Char): Int {
    var k = from + 1
    while (k < text.length) {
        val c = text[k]
        when {
            c == '`' -> {
                val run = text.runLength(k, '`')
                val close = findRun(text, k + run, '`', run)
                k = if (close < 0) k + run else close + run
            }
            c == ch && text.getOrNull(k + 1) == ch -> k += text.runLength(k, ch)
            c == ch && canClose(text, k, 1, ch) -> return k
            else -> k++
        }
    }
    return -1
}

private class ParsedLink(val label: String, val url: String, val end: Int)

/** Parses `[label](url "title")` starting at the `[` at [open]. */
private fun parseLink(text: String, open: Int): ParsedLink? {
    var depth = 0
    var k = open
    var labelEnd = -1
    while (k < text.length) {
        when (text[k]) {
            '\\' -> k++
            '[' -> depth++
            ']' -> {
                depth--
                if (depth == 0) { labelEnd = k; break }
            }
        }
        k++
    }
    if (labelEnd < 0 || text.getOrNull(labelEnd + 1) != '(') return null
    var parens = 0
    k = labelEnd + 2
    var urlEnd = -1
    while (k < text.length) {
        when (text[k]) {
            '(' -> parens++
            ')' -> if (parens == 0) { urlEnd = k; break } else parens--
            '\n' -> return null
        }
        k++
    }
    if (urlEnd < 0) return null
    val target = text.substring(labelEnd + 2, urlEnd).trim()
    val url = target.substringBefore(' ').removePrefix("<").removeSuffix(">")
    if (url.isEmpty()) return null
    return ParsedLink(text.substring(open + 1, labelEnd), url, urlEnd + 1)
}
