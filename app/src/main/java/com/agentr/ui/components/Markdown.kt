package com.agentr.ui.components

import android.content.ClipData
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Renders Markdown with Material typography. Text is selectable; links open through LocalUriHandler. */
@Composable
fun Markdown(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
) {
    val blocks = remember(text) { MarkdownParser.parse(text) }
    SelectionContainer(modifier) {
        MarkdownBlocks(blocks, style, depth = 0)
    }
}

@Composable
private fun rememberInlineStyles(): InlineStyles {
    val colors = MaterialTheme.colorScheme
    return remember(colors) {
        InlineStyles(
            code = SpanStyle(
                fontFamily = FontFamily.Monospace,
                background = colors.surfaceContainerHighest,
                color = colors.onSurface,
                fontSize = 0.9.em,
            ),
            link = TextLinkStyles(
                style = SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline),
                pressedStyle = SpanStyle(color = colors.primary, background = colors.primary.copy(alpha = 0.12f)),
            ),
            dirty = SpanStyle(background = com.agentr.ui.theme.DirtyColors.highlight),
        )
    }
}

@Composable
private fun inline(text: String): AnnotatedString {
    val styles = rememberInlineStyles()
    return remember(text, styles) { buildAnnotatedString { appendInline(text, styles) } }
}

@Composable
private fun MarkdownBlocks(blocks: List<MdBlock>, style: TextStyle, depth: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(if (depth == 0) 8.dp else 4.dp)) {
        blocks.forEach { block -> MarkdownBlock(block, style, depth) }
    }
}

@Composable
private fun MarkdownBlock(block: MdBlock, style: TextStyle, depth: Int) {
    val typography = MaterialTheme.typography
    when (block) {
        is MdBlock.Heading -> Text(
            text = inline(block.text),
            style = when (block.level) {
                1 -> typography.headlineSmall
                2 -> typography.titleLarge
                3 -> typography.titleMedium
                else -> typography.titleSmall
            }.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.padding(top = if (block.level <= 2) 8.dp else 4.dp),
        )

        is MdBlock.Paragraph -> Text(inline(block.text), style = style)
        is MdBlock.Code -> CodeBlock(block.language, block.code)
        is MdBlock.ListBlock -> MarkdownList(block, style, depth)
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
            )
            Spacer(Modifier.width(12.dp))
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                MarkdownBlocks(block.blocks, style, depth + 1)
            }
        }

        MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
        is MdBlock.Table -> MarkdownTable(block, style)
    }
}

@Composable
private fun MarkdownList(list: MdBlock.ListBlock, style: TextStyle, depth: Int) {
    val bullet = when (depth % 3) {
        0 -> "•"
        1 -> "◦"
        else -> "▪"
    }
    val markerWidth = if (list.ordered) (12 + 8 * (list.start + list.items.size - 1).toString().length).dp else 20.dp
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        list.items.forEachIndexed { index, item ->
            Row {
                Box(Modifier.width(markerWidth), contentAlignment = Alignment.TopStart) {
                    when {
                        item.checked != null -> Icon(
                            imageVector = if (item.checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                            contentDescription = if (item.checked) "Completada" else "Pendiente",
                            tint = if (item.checked) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                            modifier = Modifier.padding(top = 2.dp).size(18.dp),
                        )

                        list.ordered -> Text("${list.start + index}.", style = style)
                        else -> Text(bullet, style = style)
                    }
                }
                Box(Modifier.weight(1f)) {
                    MarkdownBlocks(item.blocks, style, depth + 1)
                }
            }
        }
    }
}

@Composable
private fun CodeBlock(language: String, code: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
            ) {
                Text(
                    text = language.ifBlank { "código" },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = {
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("código", code)))
                        copied = true
                    }
                }) {
                    AnimatedContent(copied, label = "copy") { done ->
                        Icon(
                            imageVector = if (done) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = if (done) "Copiado" else "Copiar código",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            Text(
                text = code,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp),
                softWrap = false,
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun MarkdownTable(table: MdBlock.Table, style: TextStyle) {
    val colors = MaterialTheme.colorScheme
    val columns = table.header.size
    val cellStyle = style.copy(fontSize = style.fontSize * 0.93f)
    val border = colors.outlineVariant
    Box(
        Modifier
            .horizontalScroll(rememberScrollState())
            .clip(MaterialTheme.shapes.small)
            .border(1.dp, border, MaterialTheme.shapes.small)
    ) {
        Layout(
            content = {
                table.header.forEachIndexed { c, cell ->
                    TableCell(cell, cellStyle.copy(fontWeight = FontWeight.SemiBold), table.alignments[c], colors.surfaceContainerHigh, border)
                }
                table.rows.forEach { row ->
                    row.forEachIndexed { c, cell ->
                        TableCell(cell, cellStyle, table.alignments[c], colors.surface.copy(alpha = 0f), border)
                    }
                }
            },
        ) { measurables, _ ->
            val rows = measurables.size / columns
            val maxCell = 260.dp.roundToPx()
            val widths = IntArray(columns) { c ->
                (0 until rows).maxOf { r -> measurables[r * columns + c].maxIntrinsicWidth(Constraints.Infinity).coerceAtMost(maxCell) }
            }
            val heights = IntArray(rows) { r ->
                (0 until columns).maxOf { c -> measurables[r * columns + c].minIntrinsicHeight(widths[c]) }
            }
            val placeables = measurables.mapIndexed { index, m ->
                m.measure(Constraints.fixed(widths[index % columns], heights[index / columns]))
            }
            layout(widths.sum(), heights.sum()) {
                var y = 0
                for (r in 0 until rows) {
                    var x = 0
                    for (c in 0 until columns) {
                        placeables[r * columns + c].place(x, y)
                        x += widths[c]
                    }
                    y += heights[r]
                }
            }
        }
    }
}

@Composable
private fun TableCell(
    text: String,
    style: TextStyle,
    align: androidx.compose.ui.text.style.TextAlign,
    background: androidx.compose.ui.graphics.Color,
    border: androidx.compose.ui.graphics.Color,
) {
    Box(
        Modifier
            .background(background)
            .border(0.5.dp, border)
            .widthIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(inline(text), style = style.copy(textAlign = align))
    }
}
