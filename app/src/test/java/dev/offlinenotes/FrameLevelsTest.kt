package dev.offlinenotes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FrameLevelsTest {

    /** Frame RMS values cycling through [pattern], fed [count] times; returns the judgements. */
    private fun feed(levels: FrameLevels, pattern: List<Float>, count: Int) =
        (0 until count).map { levels.add(pattern[it % pattern.size]) }

    @Test
    fun `continuous talk without pauses still counts as voiced`() {
        // Levels measured on the 2026-12-09 recording: no silence, the 10th
        // percentile 0.054, the 10.4-16 s stretch at median 0.090, p90 0.117.
        val levels = FrameLevels()
        feed(levels, listOf(0.054f, 0.06f, 0.07f, 0.08f, 0.09f, 0.10f, 0.117f, 0.13f), 300)
        val stretch = feed(levels, listOf(0.09f, 0.10f, 0.117f, 0.085f), 56)
        assertTrue(stretch.count { it.voiced } >= 5, "voiced frames: ${stretch.count { it.voiced }}")
        // The pause bar stays where it was: these frames are not loud enough to block a cut.
        assertEquals(0, stretch.count { it.loud })
    }

    @Test
    fun `steady background noise is not voiced`() {
        val levels = FrameLevels()
        val noise = feed(levels, listOf(0.020f, 0.021f, 0.019f, 0.022f, 0.020f, 0.018f), 300)
        assertEquals(0, noise.drop(30).count { it.voiced })
    }

    @Test
    fun `near silence is never voiced`() {
        val levels = FrameLevels()
        assertEquals(0, feed(levels, listOf(0.001f, 0.004f, 0.0059f), 100).count { it.voiced || it.loud })
    }

    @Test
    fun `speech after a quiet room is loud and voiced`() {
        val levels = FrameLevels()
        feed(levels, listOf(0.003f), 100)
        val f = levels.add(0.05f)
        assertTrue(f.loud && f.voiced)
    }
}
