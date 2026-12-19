package dev.offlinenotes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class LlmTuningTest {

    @Test
    fun `a variant is batch, ubatch, threads and flash attention`() {
        assertEquals(LlmTuning(1024, 256, 8, 1), LlmTuning.parse(" 1024:256:8:1 "))
        assertEquals(-1, LlmTuning.parse("512:512:6:-1").flashAttn)
    }

    @Test
    fun `a short variant is rejected`() {
        assertThrows<IllegalArgumentException> { LlmTuning.parse("512:512") }
    }
}
