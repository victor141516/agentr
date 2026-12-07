package com.agentr.core

private val FENCE = Regex("```[a-zA-Z0-9]*")
private val LINK = Regex("\\[([^]]*)]\\([^)]*\\)")
private val INLINE = Regex("[*~`]+")
private val BLOCK = Regex("[#>|]+|^\\s*[-+]\\s+", RegexOption.MULTILINE)

/** Plain-text version of Markdown for previews and notifications (keeps link labels). */
fun String.stripMarkdown(): String =
    replace(FENCE, " ").replace(LINK, "$1").replace(INLINE, "").replace(BLOCK, " ").trim()
