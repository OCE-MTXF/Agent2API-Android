package com.agent2api.core

/**
 * Immutable result of cleaning a plugin output string.
 *
 * @property text cleaned text. Never longer than the requested `maxLen` (measured in UTF-16
 *   code units, the same unit as [String.length]); a surrogate pair at the cut boundary is left
 *   whole, so in that rare case the result can be one code unit shorter than `maxLen`.
 * @property truncated `true` iff [text] was cut because the cleaned content exceeded `maxLen`.
 * @property removed `true` iff cleaning (before any truncation) dropped at least one character:
 *   a BOM, a zero-width character, a control character, or whitespace that was collapsed or
 *   trimmed. Truncation alone never sets this flag; `false` for both flags means [text] is
 *   byte-for-byte identical to the input.
 */
data class SanitizeResult(
    val text: String,
    val truncated: Boolean,
    val removed: Boolean,
)

/** Default maximum output length in UTF-16 code units (65 536). */
const val DEFAULT_PLUGIN_OUTPUT_MAX_LEN: Int = 65_536

/**
 * Clean an untrusted plugin output string before it is shown, stored or forwarded.
 *
 * Pure and deterministic; the input string is never mutated. The pipeline runs in this order:
 *
 * 1. **Drop invisible / control characters.** Removed wherever they occur:
 *    - BOM / zero-width / directional marks: U+FEFF (BOM), U+200B (ZWSP), U+200C (ZWNJ),
 *      U+200D (ZWJ), U+200E (LRM), U+200F (RLM), U+2060 (word joiner), U+180E (Mongolian
 *      vowel separator);
 *    - C0 controls U+0000–U+001F and C1 controls U+007F–U+009F, **except** `\t` (U+0009),
 *      `\n` (U+000A) and `\r` (U+000D).
 *
 *    Dropping is a deletion, not a space: `"he\u200Bllo"` becomes `"hello"`.
 * 2. **Collapse whitespace.** Every run of whitespace (ASCII space, `\t`, `\n`, `\r`, and
 *    Unicode whitespace such as U+00A0 / U+3000) becomes a single ASCII space U+0020, and
 *    leading/trailing whitespace is trimmed. Whitespace-only input yields `""`. Because `\t`,
 *    `\n` and `\r` survive step 1 only to take part in this step, the output is always a
 *    single line.
 * 3. **Truncate.** If the cleaned text is longer than [maxLen] UTF-16 code units it is cut to
 *    [maxLen] units without splitting a surrogate pair. Cleaning runs before truncation, so
 *    invisible characters never consume the length budget.
 *
 * Idempotent: `sanitizePluginOutput(sanitizePluginOutput(x)) == sanitizePluginOutput(x)`.
 *
 * @param text raw plugin output.
 * @param maxLen maximum retained length in UTF-16 code units; must be `>= 0`.
 * @return the cleaned text (same as `sanitizePluginOutputResult(text, maxLen).text`).
 * @throws IllegalArgumentException if [maxLen] is negative.
 */
fun sanitizePluginOutput(
    text: String,
    maxLen: Int = DEFAULT_PLUGIN_OUTPUT_MAX_LEN,
): String = sanitizeOutput(text, maxLen).text

/**
 * Same pipeline as [sanitizePluginOutput], but also reports whether characters were removed
 * and whether the result was truncated. See [sanitizePluginOutput] for the exact rules.
 *
 * @throws IllegalArgumentException if [maxLen] is negative.
 */
fun sanitizePluginOutputResult(
    text: String,
    maxLen: Int = DEFAULT_PLUGIN_OUTPUT_MAX_LEN,
): SanitizeResult = sanitizeOutput(text, maxLen)

/** Object facade so callers can use either `PluginSanitize.sanitizePluginOutput(...)` or the top-level function. */
object PluginSanitize {
    /** Default maximum output length in UTF-16 code units (65 536). */
    const val DEFAULT_MAX_LEN: Int = DEFAULT_PLUGIN_OUTPUT_MAX_LEN

    /** See [sanitizePluginOutput]. */
    fun sanitizePluginOutput(text: String, maxLen: Int = DEFAULT_MAX_LEN): String =
        sanitizeOutput(text, maxLen).text

    /** See [sanitizePluginOutputResult]. */
    fun sanitizePluginOutputResult(text: String, maxLen: Int = DEFAULT_MAX_LEN): SanitizeResult =
        sanitizeOutput(text, maxLen)
}

private fun sanitizeOutput(text: String, maxLen: Int): SanitizeResult {
    require(maxLen >= 0) { "maxLen must be >= 0, was $maxLen" }
    if (text.isEmpty()) return SanitizeResult(text = "", truncated = false, removed = false)

    val out = StringBuilder(text.length.coerceAtMost(maxLen))
    var pendingSpace = false
    var index = 0
    val length = text.length
    while (index < length) {
        val cp = text.codePointAt(index)
        index += Character.charCount(cp)
        if (isDroppedCodePoint(cp)) continue
        if (isWhitespaceCodePoint(cp)) {
            // Leading whitespace is dropped; whitespace after content becomes a single pending space
            // that is only emitted if another visible character follows (so trailing whitespace is trimmed).
            if (out.isNotEmpty()) pendingSpace = true
            continue
        }
        if (pendingSpace) {
            out.append(' ')
            pendingSpace = false
        }
        out.appendCodePoint(cp)
    }

    val cleaned = out.toString()
    // "removed" covers step 1 and step 2 only (dropped invisibles/controls, collapsed/trimmed whitespace).
    val removed = cleaned != text
    if (cleaned.length <= maxLen) {
        return SanitizeResult(text = cleaned, truncated = false, removed = removed)
    }
    return SanitizeResult(
        text = cutWithoutSplittingSurrogatePair(cleaned, maxLen),
        truncated = true,
        removed = removed,
    )
}

/**
 * BOM / zero-width / directional marks and C0/C1 control characters, keeping `\t`, `\n` and `\r`.
 * Supplementary code points are never control characters (Unicode category Cc is BMP-only).
 */
private fun isDroppedCodePoint(cp: Int): Boolean {
    if (cp == '\t'.code || cp == '\n'.code || cp == '\r'.code) return false
    return when (cp) {
        0xFEFF, // BOM / zero width no-break space
        0x200B, // zero width space
        0x200C, // zero width non-joiner
        0x200D, // zero width joiner
        0x200E, // left-to-right mark
        0x200F, // right-to-left mark
        0x2060, // word joiner
        0x180E, // Mongolian vowel separator
        -> true
        else -> cp in 0x00..0x1F || cp in 0x7F..0x9F
    }
}

/** ASCII and Unicode whitespace, including no-break spaces (NBSP U+00A0, U+3000, …). */
private fun isWhitespaceCodePoint(cp: Int): Boolean =
    Character.isWhitespace(cp) || Character.isSpaceChar(cp)

/**
 * Cut [text] to at most [maxLen] UTF-16 code units. If the cut would fall between the high and
 * low halves of a surrogate pair, step back one unit so the result never ends in a lone high
 * surrogate. Requires `0 <= maxLen < text.length`.
 */
private fun cutWithoutSplittingSurrogatePair(text: String, maxLen: Int): String {
    if (maxLen == 0) return ""
    var end = maxLen
    if (Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) {
        end -= 1
    }
    return text.substring(0, end)
}
