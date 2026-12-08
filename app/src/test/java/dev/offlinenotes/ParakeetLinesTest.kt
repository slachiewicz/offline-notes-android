package dev.offlinenotes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ParakeetLinesTest {

    private fun lines(tokens: List<String>, times: List<Float>, offset: Long = 0) =
        ParakeetAsr.toLines(tokens.joinToString(""), tokens.toTypedArray(), times.toFloatArray(), offset)

    @Test
    fun `each sentence gets the time of its first word`() {
        val out = lines(
            listOf(" Dzień", " dobry", ".", " Zaczy", "namy", " o", " 10", "?"),
            listOf(0.2f, 0.5f, 0.8f, 61.0f, 61.3f, 61.6f, 62.0f, 62.4f),
            offset = 120,
        )
        assertEquals("[00:02:00] Dzień dobry.\n[00:03:01] Zaczynamy o 10?\n", out)
    }

    @Test
    fun `a dot inside a number does not end the sentence`() {
        val out = lines(listOf(" Wersja", " 3", ".", "5", " gotowa", "."), listOf(0f, 1f, 1.2f, 1.3f, 2f, 2.5f))
        assertEquals("[00:00:00] Wersja 3.5 gotowa.\n", out)
    }

    @Test
    fun `word markers become spaces`() {
        assertEquals("[00:00:01] Hello world.\n", lines(listOf("▁Hello", "▁world", "."), listOf(1f, 1.5f, 2f)))
    }

    @Test
    fun `without timestamps the whole text is one line at the offset`() {
        assertEquals("[01:00:00] Tak.\n", ParakeetAsr.toLines(" Tak.", emptyArray(), FloatArray(0), 3600))
    }

    @Test
    fun `silence gives no lines`() {
        assertEquals("", ParakeetAsr.toLines("", emptyArray(), FloatArray(0), 0))
    }
}
