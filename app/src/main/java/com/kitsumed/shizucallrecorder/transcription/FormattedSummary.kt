package com.kitsumed.shizucallrecorder.transcription

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text as MarkdownText
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

private val summaryParser = Parser.builder().maxOpenBlockParsers(32).build()
private val paddedBoldHeading =
    Regex("""(?m)^([ ]{0,3}(?:#{1,6}[ \t]+)?)\*\*([^*\r\n]+?)\*\*([:\t ]*)$""")

@Composable
internal fun FormattedSummary(text: String) {
    val document = remember(text) {
        // Gemini sometimes pads standalone bold titles with spaces inside the markers.
        summaryParser.parse(paddedBoldHeading.replace(text) {
            val (prefix, title, suffix) = it.destructured
            "$prefix**${title.trim()}**$suffix"
        })
    }
    SummaryBlocks(document)
}

@Composable
private fun SummaryBlocks(parent: Node, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (block in parent.children()) {
            when (block) {
                is Heading -> {
                    val style = if (block.level <= 2) MaterialTheme.typography.titleLarge
                        else MaterialTheme.typography.titleMedium
                    Text(remember(block) { block.inlineText() }, Modifier.semantics { heading() },
                        style = style, fontWeight = FontWeight.SemiBold)
                }
                is Paragraph -> Text(remember(block) { block.inlineText() }, style = MaterialTheme.typography.bodyLarge)
                is ListBlock -> SummaryList(block)
                is BlockQuote -> SummaryBlocks(block, Modifier.padding(start = 12.dp))
                is ThematicBreak -> HorizontalDivider()
                is FencedCodeBlock -> Text(block.literal.trimEnd(), fontFamily = FontFamily.Monospace)
                is IndentedCodeBlock -> Text(block.literal.trimEnd(), fontFamily = FontFamily.Monospace)
                is HtmlBlock -> Text(block.literal.trimEnd(), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun SummaryList(list: ListBlock) {
    val startNumber = (list as? OrderedList)?.markerStartNumber
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for ((index, item) in list.children().filterIsInstance<ListItem>().withIndex()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (startNumber == null) "•" else "${startNumber + index}.",
                    style = MaterialTheme.typography.bodyLarge)
                SummaryBlocks(item, Modifier.weight(1f))
            }
        }
    }
}

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

private fun Node.inlineText(): AnnotatedString = buildAnnotatedString { appendChildren(this@inlineText) }

private fun AnnotatedString.Builder.appendChildren(parent: Node) {
    for (node in parent.children()) {
        when (node) {
            is MarkdownText -> append(node.literal)
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendChildren(node) }
            is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendChildren(node) }
            is Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(node.literal) }
            is HardLineBreak, is SoftLineBreak -> append('\n')
            is HtmlInline -> append(node.literal)
            else -> appendChildren(node)
        }
    }
}
