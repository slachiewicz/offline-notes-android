package dev.offlinenotes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NotePipelineTest {

    @Test
    fun `misspelled heading becomes the expected one`() {
        val note = "## Streszczenie\nTest.\n\n## Zadnienia\n| Kto | Co | Do kiedy |"
        assertEquals(
            "## Streszczenie\nTest.\n\n## Zadania\n| Kto | Co | Do kiedy |",
            NotePipeline.normalizeHeadings(note, Language.PL),
        )
    }

    @Test
    fun `bold and colon headings are normalised too`() {
        assertEquals("## Ustalenia", NotePipeline.normalizeHeadings("### **Ustalenia:**", Language.PL))
        assertEquals("## Action items", NotePipeline.normalizeHeadings("## Action Items", Language.EN))
    }

    @Test
    fun `other headings and body text stay as they are`() {
        val note = "## Transkrypcja\nZadania na jutro omówimy później."
        assertEquals(note, NotePipeline.normalizeHeadings(note, Language.PL))
    }

    @Test
    fun `invented role in the Who column is reported`() {
        val note = "## Zadania\n| Kto | Co | Do kiedy |\n|---|---|---|\n| Użytkownik | Oglądać aplikację | nieustalony |"
        val warnings = NotePipeline.unsupportedNames(note, "zobaczmy czy działa moja pierwsza aplikacja", Language.PL)
        assertEquals(1, warnings.size)
        assertTrue("Użytkownik" in warnings[0])
    }

    @Test
    fun `names from the transcript and placeholders pass`() {
        val note = "## Zadania\n| Kto | Co | Do kiedy |\n|---|---|---|\n| Ania | Lista testów | środa |\n| nieustalony | Raport | nieustalony |"
        assertEquals(emptyList<String>(), NotePipeline.unsupportedNames(note, "ania przygotuje listę testów do środy", Language.PL))
    }

    @Test
    fun `no action items means no warnings`() {
        val note = "## Zadania\nBrak zadań."
        assertEquals(emptyList<String>(), NotePipeline.unsupportedNames(note, "krótka rozmowa", Language.PL))
    }
}
