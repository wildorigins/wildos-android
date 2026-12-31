package io.wildos.link

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle

/**
 * Agents write Markdown. This shows the little of it that turns up in a chat:
 * bold, code, headings, lists and links by their words. Anything else stays
 * as it was written.
 */
fun marked(text: String, code: Color): AnnotatedString = buildAnnotatedString {
    var fenced = false
    var first = true
    for (line in text.trim().lines()) {
        if (line.trimStart().startsWith("```")) {
            fenced = !fenced
            continue
        }
        if (!first) append('\n')
        first = false
        if (fenced) {
            withStyle(SpanStyle(fontFamily = Mono, background = code)) { append(line) }
            continue
        }
        val heading = HEADING.matchEntire(line)
        val bullet = BULLET.matchEntire(line)
        when {
            heading != null -> withStyle(SpanStyle(fontWeight = FontWeight(550))) { inline(heading.groupValues[1], code) }
            bullet != null -> {
                append(bullet.groupValues[1] + "\u2022 ")
                inline(bullet.groupValues[2], code)
            }
            else -> inline(line, code)
        }
    }
}

private fun AnnotatedString.Builder.inline(text: String, code: Color) {
    var at = 0
    for (found in INLINE.findAll(text)) {
        append(text.substring(at, found.range.first))
        val (mono, bold, link) = found.destructured
        when {
            mono.isNotEmpty() -> withStyle(SpanStyle(fontFamily = Mono, background = code)) { append(mono) }
            bold.isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight(550))) { append(bold) }
            else -> append(link)
        }
        at = found.range.last + 1
    }
    append(text.substring(at))
}

private val HEADING = Regex("^#{1,6} +(.*)$")
private val BULLET = Regex("^( *)[-*] +(.*)$")
private val INLINE = Regex("`([^`]+)`|\\*\\*([^*]+)\\*\\*|\\[([^]]+)]\\([^)]+\\)")
