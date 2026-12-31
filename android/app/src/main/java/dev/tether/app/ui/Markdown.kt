package dev.tether.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em

/** The subset of Markdown that Claude's replies use. Anything else is shown as it was written. */
sealed interface Block {
    data class Heading(val level: Int, val text: String) : Block
    data class Paragraph(val text: String) : Block
    data class Code(val text: String) : Block
    data class ListItem(val depth: Int, val marker: String, val text: String) : Block
    data class Quote(val text: String) : Block
    data class Table(val rows: List<List<String>>) : Block
    data object Rule : Block
}

private val heading = Regex("""^(#{1,6})\s+(.+?)\s*#*$""")
private val listItem = Regex("""^(\s*)([-*+]|\d{1,3}[.)])\s+(.*)$""")
private val rule = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
private val tableDivider = Regex("""^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$""")
private val fence = Regex("""^\s*(`{3,}|~{3,})(.*)$""")

fun parseMarkdown(source: String): List<Block> {
    val lines = source.replace("\r\n", "\n").split('\n')
    val blocks = mutableListOf<Block>()
    val paragraph = mutableListOf<String>()
    fun flush() {
        if (paragraph.isNotEmpty()) blocks += Block.Paragraph(paragraph.joinToString("\n"))
        paragraph.clear()
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val open = fence.find(line)
        val head = heading.find(line)
        val item = listItem.find(line)
        when {
            open != null -> {
                flush()
                val mark = open.groupValues[1]
                val body = mutableListOf<String>()
                i++
                // While a reply is still arriving its last block has no closing fence yet.
                while (i < lines.size && !(lines[i].trim().startsWith(mark) && lines[i].trim().all { it == mark[0] })) body += lines[i++]
                blocks += Block.Code(body.joinToString("\n").trimIndent())
            }

            line.isBlank() -> flush()

            head != null -> {
                flush()
                blocks += Block.Heading(head.groupValues[1].length, head.groupValues[2])
            }

            rule.matches(line) -> {
                flush()
                blocks += Block.Rule
            }

            item != null -> {
                flush()
                val (indent, marker, text) = item.destructured
                val label = if (marker[0].isDigit()) marker.dropLast(1) + "." else "•"
                blocks += Block.ListItem((indent.replace("\t", "    ").length / 2).coerceAtMost(4), label, text)
            }

            line.trimStart().startsWith(">") -> {
                flush()
                val body = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) body += lines[i++].trimStart().removePrefix(">").trim()
                blocks += Block.Quote(body.joinToString("\n"))
                i--
            }

            '|' in line && i + 1 < lines.size && '|' in lines[i + 1] && tableDivider.matches(lines[i + 1]) -> {
                flush()
                val rows = mutableListOf(cells(line))
                i += 2
                while (i < lines.size && '|' in lines[i]) rows += cells(lines[i++])
                blocks += Block.Table(rows)
                i--
            }

            // An indented line right under a list item carries that item on.
            paragraph.isEmpty() && line.startsWith("  ") && blocks.lastOrNull() is Block.ListItem && lines[i - 1].isNotBlank() -> {
                val last = blocks.removeAt(blocks.lastIndex) as Block.ListItem
                blocks += last.copy(text = last.text + "\n" + line.trim())
            }

            else -> paragraph += line
        }
        i++
    }
    flush()
    return blocks
}

private fun cells(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split(Regex("""(?<!\\)\|""")).map { it.trim().replace("\\|", "|") }

private val inline = Regex(
    """(`+)(.+?)\1(?!`)""" + // 1-2: code
        """|\*\*(?=\S)(.+?)(?<=\S)\*\*""" + // 3: bold
        """|(?<![\w*])\*(?=[^\s*])(.+?)(?<=[^\s*])\*(?![\w*])""" + // 4: italic
        """|(?<!\w)_(?=[^\s_])(.+?)(?<=[^\s_])_(?!\w)""" + // 5: italic
        """|~~(.+?)~~""" + // 6: struck out
        """|\[([^\[\]]+)]\(([^()\s]+)\)""" + // 7-8: link
        """|(https?://[^\s<>()]+[^\s<>().,;:!?'"])""", // 9: bare link
    RegexOption.DOT_MATCHES_ALL,
)

fun inlineMarkdown(text: String, code: SpanStyle, link: SpanStyle): AnnotatedString = buildAnnotatedString {
    fun AnnotatedString.Builder.add(part: String) {
        var from = 0
        for (match in inline.findAll(part)) {
            append(part.substring(from, match.range.first))
            from = match.range.last + 1
            val g = match.groupValues
            when {
                g[1].isNotEmpty() -> withStyle(code) { append(g[2].trim()) }
                g[3].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { add(g[3]) }
                g[4].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { add(g[4]) }
                g[5].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { add(g[5]) }
                g[6].isNotEmpty() -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { add(g[6]) }
                g[7].isNotEmpty() -> {
                    val isWeb = g[8].startsWith("https://") || g[8].startsWith("http://")
                    // Links to files on the computer lead nowhere on a phone, so they are plain names here.
                    if (isWeb) withLink(LinkAnnotation.Url(g[8], TextLinkStyles(link))) { append(g[7]) } else withStyle(code) { append(g[7].trim('`')) }
                }

                else -> withLink(LinkAnnotation.Url(g[9], TextLinkStyles(link))) { append(g[9]) }
            }
        }
        append(part.substring(from))
    }
    add(text)
}

@Composable
fun Markdown(source: String, modifier: Modifier = Modifier) {
    val blocks = remember(source) { parseMarkdown(source) }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val code = SpanStyle(fontFamily = Mono, fontSize = 0.92.em, background = colors.surfaceContainerHighest.copy(alpha = 0.7f))
    val link = SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline)

    @Composable
    fun styled(text: String) = remember(text, colors) { inlineMarkdown(text, code, link) }

    Column(modifier) {
        blocks.forEachIndexed { index, block ->
            val gap = when {
                index == 0 -> 0.dp
                block is Block.ListItem && blocks[index - 1] is Block.ListItem -> 4.dp
                block is Block.Heading -> 18.dp
                else -> 10.dp
            }
            Box(Modifier.padding(top = gap)) {
                when (block) {
                    is Block.Heading -> Text(styled(block.text), style = if (block.level <= 2) type.titleLarge else type.titleMedium)
                    is Block.Paragraph -> Text(styled(block.text), style = type.bodyLarge)
                    is Block.Code -> CodeBox(block.text)
                    is Block.Rule -> HorizontalDivider(color = colors.outlineVariant)
                    is Block.ListItem -> Row(Modifier.padding(start = (block.depth * 16).dp)) {
                        Text(block.marker, Modifier.widthIn(min = 20.dp), style = type.bodyLarge, color = colors.onSurfaceVariant)
                        Text(styled(block.text), style = type.bodyLarge)
                    }

                    is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                        Box(Modifier.width(2.dp).fillMaxHeight().background(colors.outlineVariant))
                        Text(styled(block.text), Modifier.padding(start = 12.dp), style = type.bodyLarge, color = colors.onSurfaceVariant)
                    }

                    is Block.Table -> Table(block) { styled(it) }
                }
            }
        }
    }
}

@Composable
private fun Table(table: Block.Table, styled: @Composable (String) -> AnnotatedString) {
    val columns = table.rows.maxOf { it.size }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        // Laid out by column, so each is as wide as its longest cell.
        repeat(columns) { column ->
            Column(Modifier.width(IntrinsicSize.Max)) {
                table.rows.forEachIndexed { index, row ->
                    Text(
                        styled(row.getOrElse(column) { "" }),
                        Modifier.padding(vertical = 6.dp),
                        style = if (index == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

/** Preformatted text that scrolls sideways instead of wrapping. */
@Composable
fun CodeBox(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurface) {
    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), color = color, softWrap = false)
    }
}
