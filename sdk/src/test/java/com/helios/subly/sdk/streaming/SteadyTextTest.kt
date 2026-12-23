package com.helios.subly.sdk.streaming

import org.junit.Assert.assertEquals
import org.junit.Test

class SteadyTextTest {

    @Test
    fun `the word being written is left out`() {
        assertEquals("Tài liệu, theo tin", SteadyText.wholeWords("Tài liệu, theo tin r"))
        assertEquals("", SteadyText.wholeWords("T"))
        assertEquals("", SteadyText.wholeWords(""))
    }

    @Test
    fun `a word closed by punctuation is whole`() {
        assertEquals("Tài liệu,", SteadyText.wholeWords("Tài liệu,"))
    }

    @Test
    fun `every character of an unspaced script is whole`() {
        assertEquals("私はりん", SteadyText.wholeWords("私はりん"))
    }

    @Test
    fun `agreement ends at the last word both share`() {
        assertEquals("the man", SteadyText.agreedPrefix("the man who lives", "the man whose"))
        assertEquals("I don", SteadyText.agreedPrefix("I don", "I don"))
        assertEquals("I", SteadyText.agreedPrefix("I don't", "I don"))
        assertEquals("", SteadyText.agreedPrefix("the man", "a man"))
    }

    @Test
    fun `punctuation that comes and goes does not cost the word before it`() {
        assertEquals("the man", SteadyText.agreedPrefix("the man, who", "the man."))
    }

    @Test
    fun `unspaced scripts agree per character`() {
        assertEquals("私はり", SteadyText.agreedPrefix("私はりんご", "私はりす"))
    }
}
