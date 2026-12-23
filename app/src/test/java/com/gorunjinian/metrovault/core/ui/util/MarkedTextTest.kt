package com.gorunjinian.metrovault.core.ui.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import com.gorunjinian.metrovault.core.ui.util.MarkedText.Part
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A text shown before it is signed marks everything in it that wouldn't show on screen (#110). */
class MarkedTextTest {

    private fun shown(text: String) = MarkedText.of(text).parts.joinToString("") { it.text }

    private fun assertUnmarked(text: String) {
        assertFalse(text, MarkedText.of(text).hasMarks)
        assertEquals(text, shown(text))
    }

    @Test
    fun ordinaryTextIsShownAsItIs() {
        assertUnmarked("")
        assertUnmarked("I control bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu as of block 870000.")
        assertUnmarked("First paragraph.\n\nSecond:\n  - indented\n    more")
        assertUnmarked("Ünïcödé, עברית, العربية, हिन्दी, 日本語, e\u0301")
        assertUnmarked("emoji 😀 ❤\uFE0F €")
    }

    @Test
    fun theIssuesExampleShowsItsLastLineAndTheOverride() {
        assertEquals(
            "Log in\n[12 line breaks]\nI transfer these coins to X[U+202E]",
            shown("Log in" + "\n".repeat(12) + "I transfer these coins to X\u202E")
        )
    }

    @Test
    fun charactersThatDontShowAreNamed() {
        val hidden = mapOf(
            "\u202E" to "U+202E", "\u2066" to "U+2066", "\u2069" to "U+2069",  // bidi
            "\u200B" to "U+200B", "\u200D" to "U+200D", "\uFEFF" to "U+FEFF",  // zero width
            "\u00AD" to "U+00AD", "\u0000" to "U+0000", "\u0085" to "U+0085",
            "\u00A0" to "U+00A0", "\u3000" to "U+3000", "\u2028" to "U+2028",  // spaces and separators
            "\u034F" to "U+034F", "\u3164" to "U+3164", "\uFFA0" to "U+FFA0",  // marks and letters
            "\u2800" to "U+2800", "\uE000" to "U+E000", "\uD800" to "U+D800",
            "\uDB40\uDC41" to "U+E0041", "\uDB40\uDD00" to "U+E0100",          // tags, variation selectors
            "\t" to "tab", "\r" to "CR",
        )
        for ((character, name) in hidden) assertEquals("a[$name]b", shown("a${character}b"))
        assertEquals("a[CR]\nb", shown("a\r\nb"))
    }

    @Test
    fun aVariationSelectorIsMarkedUnlessItDressesASymbol() {
        assertEquals("a[U+FE0F]", shown("a\uFE0F"))
        assertEquals("❤\uFE0F[U+FE0F]", shown("❤\uFE0F\uFE0F"))
        assertEquals("❤[U+FE01]", shown("❤\uFE01"))
    }

    @Test
    fun blankSpaceIsMarkedWhereItDoesntShow() {
        assertEquals("hello[space]", shown("hello "))
        assertEquals("[2 spaces]hello", shown("  hello"))
        assertEquals("a[3 spaces]\nb", shown("a   \nb"))
        assertEquals("a[space][CR]\nb", shown("a \r\nb"))
        assertEquals("a[line break]", shown("a\n"))
        assertEquals("a[2 line breaks]", shown("a\n\n"))
        assertEquals("[line break]\na", shown("\na"))
        assertEquals("[4 spaces]", shown("    "))
    }

    @Test
    fun aLongRunOfBlankSpaceIsCountedInsteadOfShown() {
        assertUnmarked("a" + " ".repeat(8) + "b")
        assertEquals("a[9 spaces]b", shown("a" + " ".repeat(9) + "b"))
        assertUnmarked("a\n\n\nb")
        assertEquals("a\n[4 line breaks]\nb", shown("a\n\n\n\nb"))
    }

    @Test
    fun aPileOfCombiningMarksIsCutShort() {
        assertUnmarked("a" + "\u0301".repeat(4) + "b")
        assertEquals("a" + "\u0301".repeat(4) + "[U+0301]b", shown("a" + "\u0301".repeat(5) + "b"))
    }

    @Test
    fun aMarkIsToldFromTheSameCharactersInTheText() {
        assertEquals(
            listOf(Part("say [U+202E]", isMark = false), Part("[U+202E]", isMark = true)),
            MarkedText.of("say [U+202E]\u202E").parts
        )
        val styled = MarkedText.of("say [U+202E]\u202E").annotated(SpanStyle(color = Color.Red)).single()
        assertEquals("say [U+202E][U+202E]", styled.text)
        assertEquals(listOf(12 to 20), styled.spanStyles.map { it.start to it.end })
        assertTrue(MarkedText.of("\u202E").hasMarks)
    }

    /** One very tall `Text` is cut off at its end, where a hidden sentence would be. */
    @Test
    fun aLongTextComesInPiecesThatLoseNothing() {
        fun pieces(text: String) = MarkedText.of(text).annotated(SpanStyle(color = Color.Red)).also { pieces ->
            assertTrue(pieces.all { it.length <= MarkedText.MAX_PIECE_LENGTH })
        }
        assertEquals(emptyList<Any>(), pieces(""))

        val lines = "a\n".repeat(4_999) + "I transfer"
        assertEquals("cut at line breaks only", lines, pieces(lines).joinToString("\n") { it.text })
        val gaps = "a\n\n\n".repeat(2_000) + "end"
        assertEquals("empty lines are kept", gaps, pieces(gaps).joinToString("\n") { it.text })

        val words = "word ".repeat(1_999) + "end"
        assertEquals(words, pieces(words).joinToString("") { it.text })
        assertTrue("cut between words", pieces(words).dropLast(1).all { it.text.endsWith("word ") })

        val emoji = "a" + "😀".repeat(3_000)
        assertEquals(emoji, pieces(emoji).joinToString("") { it.text })
        assertTrue("no emoji is cut in two", pieces(emoji).none { it.text.first().isLowSurrogate() })

        val hidden = pieces("\u202E".repeat(10_000))
        assertEquals("[U+202E]".repeat(10_000), hidden.joinToString("") { it.text })
        assertTrue("every mark keeps its style", hidden.all { piece -> piece.spanStyles.sumOf { it.end - it.start } == piece.length })
    }
}
