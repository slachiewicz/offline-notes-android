package dev.offlinenotes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class StopGateTest {
    private val gate = StopGate()
    private var stops = 0
    private val stop = { stops++; Unit }

    @Test
    fun `a stop before the service has started waits for the start`() {
        gate.start {}
        gate.stop(stop)
        assertEquals(0, stops)
        gate.started(stop)
        assertEquals(1, stops)
    }

    @Test
    fun `a running service stops at once`() {
        gate.start {}
        gate.started(stop)
        assertEquals(0, stops)
        gate.stop(stop)
        assertEquals(1, stops)
    }

    @Test
    fun `a new job keeps the service that was about to stop`() {
        gate.start {}
        gate.stop(stop)
        gate.start {}
        gate.started(stop)
        gate.started(stop)
        assertEquals(0, stops)
    }

    @Test
    fun `a stop waits for the last of two starts`() {
        gate.start {}
        gate.started(stop)
        gate.start {}
        gate.stop(stop)
        assertEquals(0, stops)
        gate.started(stop)
        assertEquals(1, stops)
    }

    @Test
    fun `a refused start leaves nothing to wait for`() {
        assertThrows(IllegalStateException::class.java) { gate.start { error("refused") } }
        gate.stop(stop)
        assertEquals(1, stops)
    }
}
