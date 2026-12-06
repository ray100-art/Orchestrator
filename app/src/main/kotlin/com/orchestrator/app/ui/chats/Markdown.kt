package com.orchestrator.app.ui.chats

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** The parts of Markdown that chat replies use. Anything else shows as plain text. */
sealed interface MdBlock {
  data class Heading(val level: Int, val text: String) : MdBlock

  data class Paragraph(val text: String) : MdBlock

  data class ListItem(val marker: String, val text: String, val depth: Int) : MdBlock

  data class Quote(val text: String) : MdBlock

  data class Code(val language: String, val code: String) : MdBlock

  data object Rule : MdBlock
}

private val heading = Regex("^(#{1,6})\\s+(.*)$")
private val bullet = Regex("^(\\s*)[-*+]\\s+(.*)$")
private val numbered = Regex("^(\\s*)(\\d{1,9})[.)]\\s+(.*)$")
private val rule = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")

/** Splits Markdown into blocks. A code block still being streamed shows as code so far. */
fun parseMarkdown(text: String): List<MdBlock> {
  val blocks = mutableListOf<MdBlock>()
  val paragraph = mutableListOf<String>()
  fun flush() {
    if (paragraph.isNotEmpty()) blocks += MdBlock.Paragraph(paragraph.joinToString("\n"))
    paragraph.clear()
  }
  val lines = text.lines()
  var i = 0
  while (i < lines.size) {
    val line = lines[i]
    val trimmed = line.trimStart()
    when {
      trimmed.startsWith("```") -> {
        flush()
        val language = trimmed.removePrefix("```").trim()
        val code = mutableListOf<String>()
        i++
        while (i < lines.size && !lines[i].trimStart().startsWith("```")) code += lines[i++]
        blocks += MdBlock.Code(language, code.joinToString("\n"))
      }
      line.isBlank() -> flush()
      heading.matches(trimmed) -> {
        flush()
        val match = heading.find(trimmed)!!
        blocks += MdBlock.Heading(match.groupValues[1].length, match.groupValues[2].trimEnd('#', ' '))
      }
      rule.matches(line) -> {
        flush()
        blocks += MdBlock.Rule
      }
      bullet.matches(line) -> {
        flush()
        val match = bullet.find(line)!!
        blocks += MdBlock.ListItem("•", match.groupValues[2], match.groupValues[1].length / 2)
      }
      numbered.matches(line) -> {
        flush()
        val match = numbered.find(line)!!
        blocks += MdBlock.ListItem("${match.groupValues[2]}.", match.groupValues[3], match.groupValues[1].length / 2)
      }
      trimmed.startsWith(">") -> {
        flush()
        val quote = mutableListOf<String>()
        while (i < lines.size && lines[i].trimStart().startsWith(">")) {
          quote += lines[i].trimStart().removePrefix(">").removePrefix(" ")
          i++
        }
        blocks += MdBlock.Quote(quote.joinToString("\n"))
        continue
      }
      else -> paragraph += line.trim()
    }
    i++
  }
  flush()
  return blocks
}

/** The inline styles: bold, italic, code, strikethrough and links. */
fun inlineMarkdown(text: String, codeBackground: Color, linkColor: Color): AnnotatedString = buildAnnotatedString {
  var i = 0
  val plain = StringBuilder()
  fun flushPlain() {
    append(plain.toString())
    plain.clear()
  }
  fun closing(marker: String, from: Int): Int {
    val end = text.indexOf(marker, from)
    return if (end > from) end else -1
  }
  while (i < text.length) {
    val rest = text.substring(i)
    when {
      rest.startsWith("\\") && i + 1 < text.length -> {
        plain.append(text[i + 1])
        i += 2
      }
      rest.startsWith("`") && closing("`", i + 1) > 0 -> {
        val end = closing("`", i + 1)
        flushPlain()
        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground)) {
          append(text.substring(i + 1, end))
        }
        i = end + 1
      }
      (rest.startsWith("**") || rest.startsWith("__")) && closing(rest.take(2), i + 2) > 0 -> {
        val end = closing(rest.take(2), i + 2)
        flushPlain()
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
          append(inlineMarkdown(text.substring(i + 2, end), codeBackground, linkColor))
        }
        i = end + 2
      }
      rest.startsWith("~~") && closing("~~", i + 2) > 0 -> {
        val end = closing("~~", i + 2)
        flushPlain()
        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(text.substring(i + 2, end)) }
        i = end + 2
      }
      (rest.startsWith("*") || (rest.startsWith("_") && (i == 0 || !text[i - 1].isLetterOrDigit()))) &&
        rest.length > 1 && !rest[1].isWhitespace() && closing(rest.take(1), i + 1) > 0 -> {
        val end = closing(rest.take(1), i + 1)
        flushPlain()
        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
          append(inlineMarkdown(text.substring(i + 1, end), codeBackground, linkColor))
        }
        i = end + 1
      }
      rest.startsWith("[") && linkAt(text, i) != null -> {
        val (label, url, end) = linkAt(text, i)!!
        flushPlain()
        withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)))) {
          append(label)
        }
        i = end
      }
      else -> {
        plain.append(text[i])
        i++
      }
    }
  }
  flushPlain()
}

/** A `[label](https://…)` link at [start]: its label, address and where it ends. Only web links. */
internal fun linkAt(text: String, start: Int): Triple<String, String, Int>? {
  val labelEnd = text.indexOf("](", start)
  if (labelEnd < 0) return null
  val urlEnd = text.indexOf(')', labelEnd + 2)
  if (urlEnd < 0) return null
  val label = text.substring(start + 1, labelEnd)
  val url = text.substring(labelEnd + 2, urlEnd).trim()
  if ('\n' in label || !(url.startsWith("https://") || url.startsWith("http://")) || url.any { it.isWhitespace() }) {
    return null
  }
  return Triple(label, url, urlEnd + 1)
}

@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier) {
  val blocks = remember(text) { parseMarkdown(text) }
  val colors = MaterialTheme.colorScheme
  val typography = MaterialTheme.typography
  val codeBackground = colors.surfaceContainerHighest
  Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    blocks.forEach { block ->
      when (block) {
        is MdBlock.Heading ->
          Text(
            inlineMarkdown(block.text, codeBackground, colors.primary),
            style =
              when (block.level) {
                1 -> typography.titleLarge
                2 -> typography.titleMedium
                else -> typography.titleSmall
              },
          )
        is MdBlock.Paragraph ->
          Text(inlineMarkdown(block.text, codeBackground, colors.primary), style = typography.bodyMedium)
        is MdBlock.ListItem ->
          Row(Modifier.padding(start = (block.depth * 16).dp)) {
            Text(block.marker, style = typography.bodyMedium, modifier = Modifier.width(24.dp))
            Text(inlineMarkdown(block.text, codeBackground, colors.primary), style = typography.bodyMedium)
          }
        is MdBlock.Quote ->
          Surface(color = colors.surfaceContainerHigh, shape = RoundedCornerShape(8.dp)) {
            Text(
              inlineMarkdown(block.text, codeBackground, colors.primary),
              style = typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
              modifier = Modifier.fillMaxWidth().padding(10.dp),
            )
          }
        is MdBlock.Code ->
          Surface(color = codeBackground, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
            Text(
              block.code,
              style = typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              softWrap = false,
              modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
            )
          }
        MdBlock.Rule ->
          androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 4.dp))
      }
    }
  }
}
