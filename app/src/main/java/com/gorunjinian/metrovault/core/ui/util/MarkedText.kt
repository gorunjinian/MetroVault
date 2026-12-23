package com.gorunjinian.metrovault.core.ui.util

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle

/**
 * A text for reading before it is signed, with whatever wouldn't show on screen written out as a
 * mark: `[U+202E]` for a right-to-left override, `[2 spaces]` at the end of a line, `[12 line breaks]`
 * in place of a screen of nothing. For display only: what is signed is the text itself.
 *
 * Nothing is refused for being invisible, since honest text has such characters too (the joiners in
 * emoji and Persian). No toString: the text may be anything.
 */
class MarkedText private constructor(val parts: List<Part>) {

    /** @property isMark Whether [text] stands for something that wouldn't show, or is the text's own */
    data class Part(val text: String, val isMark: Boolean)

    /** Whether the text holds anything that wouldn't show. */
    val hasMarks: Boolean get() = parts.any { it.isMark }

    /**
     * The text with its marks in [markStyle], which tells them from the same characters in the text.
     *
     * It comes in pieces to draw one under the other, each in its own `Text`: Compose cuts a single one
     * off at 262,142 pixels without a word, and thousands of short lines are taller than that.
     */
    fun annotated(markStyle: SpanStyle): List<AnnotatedString> {
        val whole = buildAnnotatedString {
            for (part in parts) {
                if (part.isMark) withStyle(markStyle) { append(part.text) } else append(part.text)
            }
        }
        val pieces = mutableListOf<AnnotatedString>()
        var start = 0
        while (start < whole.length) {
            val end = pieceEnd(whole.text, start)
            // The line break a piece ends at is what starting the next one draws
            val isAtLineBreak = end < whole.length && whole.text[end - 1] == '\n'
            pieces += whole.subSequence(start, if (isAtLineBreak) end - 1 else end)
            start = end
        }
        return pieces
    }

    private class Builder {
        val parts = mutableListOf<Part>()
        private val shown = StringBuilder()

        fun show(text: String) {
            shown.append(text)
        }

        fun mark(text: String) {
            flush()
            parts += Part("[$text]", isMark = true)
        }

        fun flush() {
            if (shown.isNotEmpty()) parts += Part(shown.toString(), isMark = false)
            shown.clear()
        }
    }

    companion object {
        /** Line breaks in a row shown as they are: up to two empty lines. */
        private const val MAX_LINE_BREAKS = 3

        /** Spaces in a row shown as they are. */
        private const val MAX_SPACES = 8

        /** Combining marks shown on one character; more can cover the text around it. */
        private const val MAX_COMBINING = 4

        /** The most characters, and so the most lines, in one piece of [annotated]. */
        internal const val MAX_PIECE_LENGTH = 1_000

        /** Where the piece from [start] ends: after a line break if it has one, else a space, else anywhere. */
        private fun pieceEnd(text: String, start: Int): Int {
            val limit = start + MAX_PIECE_LENGTH
            if (limit >= text.length) return text.length
            for (separator in charArrayOf('\n', ' ')) {
                val last = text.lastIndexOf(separator, limit - 1)
                if (last >= start) return last + 1
            }
            return if (text[limit].isLowSurrogate()) limit - 1 else limit
        }

        fun of(text: String): MarkedText {
            val out = Builder()
            var combining = 0
            var i = 0
            while (i < text.length) {
                val codePoint = text.codePointAt(i)
                if (codePoint == '\n'.code || codePoint == ' '.code) {
                    val end = runEnd(text, i)
                    if (codePoint == ' '.code) spaces(out, text, i, end) else lineBreaks(out, text, i, end)
                    combining = 0
                    i = end
                    continue
                }
                val name = hiddenName(codePoint)
                // An emoji often ends in a selector asking for its text or color form
                val isEmojiForm = codePoint in 0xFE0E..0xFE0F && i > 0 && isSymbol(text.codePointBefore(i))
                combining = if (isCombining(codePoint)) combining + 1 else 0
                when {
                    name != null && !isEmojiForm -> out.mark(name)
                    combining > MAX_COMBINING -> out.mark(codeOf(codePoint))
                    else -> out.show(String(Character.toChars(codePoint)))
                }
                i += Character.charCount(codePoint)
            }
            out.flush()
            return MarkedText(out.parts)
        }

        private fun runEnd(text: String, start: Int): Int {
            var end = start
            while (end < text.length && text[end] == text[start]) end++
            return end
        }

        /** Spaces show only between other characters: not at either end of the text, or ending a line. */
        private fun spaces(out: Builder, text: String, start: Int, end: Int) {
            val count = end - start
            val isAtAnEdge = start == 0 || end == text.length || text[end] == '\n' || text[end] == '\r'
            when {
                isAtAnEdge || count > MAX_SPACES -> out.mark(if (count == 1) "space" else "$count spaces")
                else -> out.show(" ".repeat(count))
            }
        }

        /** Breaks at either end of the text show as nothing, and a long run of them pushes the rest out of sight. */
        private fun lineBreaks(out: Builder, text: String, start: Int, end: Int) {
            val count = end - start
            val name = if (count == 1) "line break" else "$count line breaks"
            when {
                end == text.length -> out.mark(name)
                start == 0 -> {
                    out.mark(name)
                    out.show("\n")
                }
                count > MAX_LINE_BREAKS -> {
                    out.show("\n")
                    out.mark(name)
                    out.show("\n")
                }
                else -> out.show("\n".repeat(count))
            }
        }

        /** What [codePoint] is called in a mark, or null when it can be seen. */
        private fun hiddenName(codePoint: Int): String? = when {
            codePoint == '\t'.code -> "tab"
            codePoint == '\r'.code -> "CR"
            isHidden(codePoint) -> codeOf(codePoint)
            else -> null
        }

        private fun codeOf(codePoint: Int): String = "U+%04X".format(codePoint)

        private fun isHidden(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE, Character.UNASSIGNED,
            Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            // Every one but the plain space, which never gets here: a no-break space, a hair space
            Character.SPACE_SEPARATOR -> true
            else -> INVISIBLE.any { codePoint in it }
        }

        /**
         * Characters Unicode counts as letters, marks or symbols although nothing is drawn: the rest
         * of its Default_Ignorable_Code_Point list, the blank Braille pattern and the null notehead.
         */
        private val INVISIBLE = listOf(
            0x034F..0x034F, 0x115F..0x1160, 0x17B4..0x17B5, 0x180B..0x180F, 0x2800..0x2800, 0x3164..0x3164,
            0xFE00..0xFE0F, 0xFFA0..0xFFA0, 0x1D159..0x1D159, 0xE0100..0xE01EF
        )

        private fun isSymbol(codePoint: Int): Boolean =
            Character.getType(codePoint).toByte().let { it == Character.OTHER_SYMBOL || it == Character.MATH_SYMBOL }

        private fun isCombining(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
            Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK -> true
            else -> false
        }
    }
}
