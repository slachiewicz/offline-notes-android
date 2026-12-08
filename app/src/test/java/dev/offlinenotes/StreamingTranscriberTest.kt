package dev.offlinenotes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StreamingTranscriberTest {

    @Test
    fun `language tags are removed`() {
        assertEquals("Dzień dobry.", StreamingTranscriber.clean("Dzień dobry. <pl-PL>"))
        assertEquals("Hello.", StreamingTranscriber.clean("<en> Hello."))
    }

    @Test
    fun `angle brackets that are not a tag stay`() {
        assertEquals("a <b> c < d", StreamingTranscriber.clean("a <b> c < d"))
    }
}
