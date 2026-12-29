package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the pure plugin-output sanitizer ([sanitizePluginOutput] / [sanitizePluginOutputResult]).
 *
 * Pipeline under test: drop BOM / zero-width / control characters (keeping \t \n \r) -> collapse
 * whitespace to single ASCII spaces and trim -> truncate to maxLen without splitting surrogate pairs.
 */
class PluginSanitizeTest {

    // 1
    @Test
    fun plainTextIsUnchangedAndFlagsAreFalse() {
        val input = "Hello plugin, 100% done!"

        val result = sanitizePluginOutputResult(input)

        assertEquals("Hello plugin, 100% done!", result.text)
        assertFalse(result.truncated)
        assertFalse(result.removed)
        assertEquals(input, sanitizePluginOutput(input))
    }

    // 2
    @Test
    fun bomIsRemovedWhereverItAppears() {
        val result = sanitizePluginOutputResult("\uFEFFhello\uFEFF world\uFEFF")

        assertEquals("hello world", result.text)
        assertFalse(result.truncated)
        assertTrue(result.removed)
    }

    // 3
    @Test
    fun zeroWidthAndDirectionalMarksAreRemoved() {
        // ZWSP, ZWNJ, ZWJ, WORD JOINER, MONGOLIAN VOWEL SEPARATOR, LRM, RLM.
        val input = "he\u200Bll\u200Co\u200D\u2060wo\u180Er\u200E\u200Fld"

        val result = sanitizePluginOutputResult(input)

        // Removing the seven marks leaves "he"+"ll"+"o"+"wo"+"r"+"ld".
        assertEquals("helloworld", result.text)
        assertTrue(result.removed)
        assertFalse(result.truncated)
    }

    // 4
    @Test
    fun c0AndC1ControlCharactersAreRemoved() {
        // NUL, BEL, BS, DEL, NEL (C1), APC (C1).
        val result = sanitizePluginOutputResult("\u0000\u0007he\u0008llo\u007F\u0085\u009F")

        assertEquals("hello", result.text)
        assertTrue(result.removed)
        assertFalse(result.truncated)
    }

    // 5
    @Test
    fun tabLfAndCrSurviveTheControlFilterButCollapseAsWhitespace() {
        // \t, \n, \r are not deleted as controls; they participate in whitespace folding instead.
        val result = sanitizePluginOutputResult("line1\r\n\tline2\n\n line3\rline4\t\tline5")

        assertEquals("line1 line2 line3 line4 line5", result.text)
        assertTrue(result.removed)
        assertFalse(result.truncated)
    }

    // 6
    @Test
    fun consecutiveWhitespaceCollapsesToOneAsciiSpaceAndIsTrimmed() {
        val result = sanitizePluginOutputResult("   a \t\t  b \n\n c   ")

        assertEquals("a b c", result.text)
        assertFalse(result.truncated)
        assertTrue(result.removed)
    }

    // 7
    @Test
    fun unicodeWhitespaceIsCollapsedAndTrimmedToo() {
        // NBSP (U+00A0) and IDEOGRAPHIC SPACE (U+3000) around the text and between words.
        val result = sanitizePluginOutputResult("\u00A0\u3000a\u00A0\u00A0b\u3000\u00A0")

        assertEquals("a b", result.text)
        assertTrue(result.removed)
        assertFalse(result.truncated)
    }

    // 8
    @Test
    fun whitespaceOnlyInputBecomesEmptyTextWithoutTruncation() {
        listOf(" ", "   ", "\t", "\n", "\r\n", " \t\n\r\u00A0\u3000 ").forEach { blank ->
            val result = sanitizePluginOutputResult(blank)
            assertEquals("", result.text)
            assertFalse("blank input must not count as truncated: ${blank.escapeForMessage()}", result.truncated)
            assertTrue("blank input lost characters: ${blank.escapeForMessage()}", result.removed)
        }
    }

    // 9
    @Test
    fun emptyInputReturnsEmptyWithoutFlags() {
        assertEquals(SanitizeResult(text = "", truncated = false, removed = false), sanitizePluginOutputResult(""))
        assertEquals("", sanitizePluginOutput(""))
    }

    // 10
    @Test
    fun droppedInvisibleAndControlCharactersDoNotActAsWordSeparators() {
        val result = sanitizePluginOutputResult("he\u200Bllo\u0000wor\uFEFFld")

        assertEquals("helloworld", result.text)
        assertTrue(result.removed)
        assertFalse(result.truncated)
    }

    // 11
    @Test
    fun truncationHappensAfterCleaning() {
        // Whitespace is trimmed first, so the 4 retained units are "abcd", not "  ab".
        val trimmed = sanitizePluginOutputResult("  abcdefghij  ", maxLen = 4)
        assertEquals("abcd", trimmed.text)
        assertTrue(trimmed.truncated)
        assertTrue(trimmed.removed)

        // Exactly at the limit: no truncation flag.
        val exact = sanitizePluginOutputResult("abcd", maxLen = 4)
        assertEquals("abcd", exact.text)
        assertFalse(exact.truncated)
        assertFalse(exact.removed)

        // Plain overlong text: only truncation.
        val overlong = sanitizePluginOutputResult("abcdefghij", maxLen = 4)
        assertEquals("abcd", overlong.text)
        assertTrue(overlong.truncated)
        assertFalse(overlong.removed)
    }

    // 12
    @Test
    fun invisibleCharactersDoNotConsumeTheLengthBudget() {
        // Raw input is 10 code units; after dropping BOM/ZWSP/NUL it is "abcdef" (6 units).
        val result = sanitizePluginOutputResult("\uFEFFa\u200Bb\u0000cdef", maxLen = 3)

        assertEquals("abc", result.text)
        assertTrue(result.truncated)
        assertTrue(result.removed)
        assertEquals(3, sanitizePluginOutput("\uFEFFa\u200Bb\u0000cdef", maxLen = 3).length)
    }

    // 13
    @Test
    fun truncationDoesNotSplitASurrogatePair() {
        // "a" + U+1F600 (GRINNING FACE, two UTF-16 units) + "b" = 4 code units.
        val input = "a\uD83D\uDE00b"

        val atPairStart = sanitizePluginOutputResult(input, maxLen = 2)
        // Cut after "a": keeping the lone high surrogate would corrupt the string.
        assertEquals("a", atPairStart.text)
        assertTrue(atPairStart.truncated)
        assertFalse(atPairStart.removed)

        val afterPair = sanitizePluginOutputResult(input, maxLen = 3)
        assertEquals("a\uD83D\uDE00", afterPair.text)
        assertTrue(afterPair.truncated)
        assertFalse(afterPair.removed)

        val wholePair = sanitizePluginOutputResult(input, maxLen = 1)
        assertEquals("a", wholePair.text)
        assertTrue(wholePair.truncated)

        val full = sanitizePluginOutputResult(input, maxLen = 4)
        assertEquals(input, full.text)
        assertFalse(full.truncated)
        assertFalse(full.removed)
        // No result may end in a dangling high surrogate.
        listOf(atPairStart, afterPair, wholePair, full).forEach { r ->
            assertFalse(
                "result ends with a lone high surrogate: ${r.text.escapeForMessage()}",
                r.text.isNotEmpty() && Character.isHighSurrogate(r.text[r.text.length - 1]),
            )
        }
    }

    // 14
    @Test
    fun zeroMaxLenProducesEmptyTextAndReportsTruncationOnlyWhenThereWasContent() {
        val cut = sanitizePluginOutputResult("abc", maxLen = 0)
        assertEquals("", cut.text)
        assertTrue(cut.truncated)
        assertFalse(cut.removed)

        val blank = sanitizePluginOutputResult("  \t ", maxLen = 0)
        assertEquals("", blank.text)
        assertFalse(blank.truncated)
        assertTrue(blank.removed)

        val empty = sanitizePluginOutputResult("", maxLen = 0)
        assertEquals(SanitizeResult("", truncated = false, removed = false), empty)
    }

    // 15
    @Test
    fun negativeMaxLenIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { sanitizePluginOutput("x", maxLen = -1) }
        assertThrows(IllegalArgumentException::class.java) { sanitizePluginOutputResult("x", maxLen = -2) }
        assertThrows(IllegalArgumentException::class.java) { PluginSanitize.sanitizePluginOutput("", maxLen = -1) }
    }

    // 16
    @Test
    fun removedFlagCoversWhitespaceNormalizationButNotTruncationAlone() {
        val normalized = sanitizePluginOutputResult(" a  b ")
        assertEquals("a b", normalized.text)
        assertTrue(normalized.removed)
        assertFalse(normalized.truncated)

        val truncated = sanitizePluginOutputResult("abcdef", maxLen = 3)
        assertEquals("abc", truncated.text)
        assertTrue(truncated.truncated)
        assertFalse(truncated.removed)
        // Invariant: removed == false and truncated == false means the result equals the input.
        val untouched = sanitizePluginOutputResult("abcdef")
        assertFalse(untouched.removed)
        assertFalse(untouched.truncated)
        assertEquals("abcdef", untouched.text)
    }

    // 17
    @Test
    fun defaultMaxLenIs65536CodeUnits() {
        assertEquals(65_536, DEFAULT_PLUGIN_OUTPUT_MAX_LEN)
        assertEquals(65_536, PluginSanitize.DEFAULT_MAX_LEN)

        val atLimit = "x".repeat(65_536)
        val unchanged = sanitizePluginOutputResult(atLimit)
        assertEquals(65_536, unchanged.text.length)
        assertFalse(unchanged.truncated)
        assertFalse(unchanged.removed)

        val overLimit = "y".repeat(70_000)
        val cut = sanitizePluginOutputResult(overLimit)
        assertEquals(65_536, cut.text.length)
        assertEquals("y".repeat(65_536), cut.text)
        assertTrue(cut.truncated)
        assertFalse(cut.removed)
        assertEquals("y".repeat(65_536), sanitizePluginOutput(overLimit))
    }

    // 18
    @Test
    fun sanitizerIsIdempotent() {
        val samples = listOf(
            " \uFEFF He\u200Bllo \u0000\t\n world  \u200F ",
            "plain text",
            "a\uD83D\uDE00\uD83D\uDE00b  c",
            "\r\n\r\n",
            "x".repeat(100) + "   " + "y".repeat(100),
        )
        samples.forEach { sample ->
            val first = sanitizePluginOutputResult(sample, maxLen = 40)
            val second = sanitizePluginOutputResult(first.text, maxLen = 40)
            assertEquals("second pass changed text for ${sample.escapeForMessage()}", first.text, second.text)
            assertFalse("second pass reported truncation", second.truncated)
            assertFalse("second pass reported removal", second.removed)
        }
    }

    // 19
    @Test
    fun objectFacadeMatchesTopLevelFunctionsAndResultIsAnImmutableValue() {
        val messy = "\uFEFF ok\u200B\t done \u0007"
        assertEquals(sanitizePluginOutput(messy, 20), PluginSanitize.sanitizePluginOutput(messy, 20))
        assertEquals(sanitizePluginOutputResult(messy, 20), PluginSanitize.sanitizePluginOutputResult(messy, 20))
        assertEquals("ok done", PluginSanitize.sanitizePluginOutput(messy))

        val result = PluginSanitize.sanitizePluginOutputResult(messy)
        assertEquals(SanitizeResult(text = "ok done", truncated = false, removed = true), result)
        val copy = result.copy(text = "changed")
        assertEquals("ok done", result.text) // copy does not mutate the original value
        assertEquals("changed", copy.text)
        assertEquals(result, result.copy())
    }

    // Keeps assertion messages readable when the sample contains invisible characters.
    private fun String.escapeForMessage(): String = buildString {
        this@escapeForMessage.forEach { ch ->
            when {
                ch == '\n' -> append("\\n")
                ch == '\t' -> append("\\t")
                ch == '\r' -> append("\\r")
                ch.code < 0x20 || ch.code == 0x7F || ch.code in 0x80..0x9F || ch.code == 0xFEFF ||
                    ch.code in 0x200B..0x200F || ch.code == 0x2060 || ch.code == 0x180E || ch.code == 0x00A0 || ch.code == 0x3000 ->
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else -> append(ch)
            }
        }
    }
}
