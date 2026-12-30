package dev.offlinenotes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class NotePipelineTest {

    private val transcript = NoteResult("[00:00:01] Dzień dobry.\n[00:00:03] Zaczynamy.", File("t.md"), Language.PL)

    @Test
    fun `a transcript is saved without a note`() {
        assertEquals(
            "## Transkrypcja\n\n[00:00:01] Dzień dobry.\n[00:00:03] Zaczynamy.\n",
            NotePipeline.markdown(transcript),
        )
    }

    @Test
    fun `a note goes above the transcript with its warnings`() {
        assertEquals(
            "## Streszczenie\nTest.\n\n> ⚠ Uwaga\n\n## Transkrypcja\n\n[00:00:01] Dzień dobry.\n[00:00:03] Zaczynamy.\n",
            NotePipeline.markdown(transcript.copy(note = "## Streszczenie\nTest.", warnings = listOf("Uwaga"))),
        )
    }

    @Test
    fun `the note model reads the transcript without timestamps`() {
        assertEquals("Dzień dobry.\nZaczynamy.", NotePipeline.plainText(transcript.transcript))
    }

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
