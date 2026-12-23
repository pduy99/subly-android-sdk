package com.helios.subly.sdk.streaming

/**
 * Cuts a translation back to the words that are safe to put on screen.
 *
 * Both cuts fall between words, or between characters in a script without
 * spaces, so the reader never sees part of a word.
 */
internal object SteadyText {

    /**
     * [text] without the word still being written. A model writes a word in
     * several tokens, so the last one may be half of it ("Phầ" of "Phần").
     */
    fun wholeWords(text: String): String {
        var end = text.length
        while (end > 0 && isSpacedWord(text[end - 1])) end--
        return text.substring(0, end).trimEnd()
    }

    /** The words that [a] and [b] both start with. */
    fun agreedPrefix(a: String, b: String): String {
        var end = a.commonPrefixWith(b).length
        while (end > 0 && (splitsWord(a, end) || splitsWord(b, end))) end--
        return a.substring(0, end).trimEnd()
    }

    private fun splitsWord(text: String, at: Int): Boolean =
        at < text.length && isSpacedWord(text[at - 1]) && isSpacedWord(text[at])

    /** Part of a word in a script that puts spaces between words. */
    private fun isSpacedWord(ch: Char): Boolean =
        (ch.isLetterOrDigit() || ch in "'’-" || Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) &&
            !WaitKBuffer.isUnspacedScript(ch)
}
