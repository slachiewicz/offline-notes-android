package dev.offlinenotes

/**
 * The meeting language, chosen by the user before recording or importing. It
 * fixes the Whisper language and picks the note model: Bielik for Polish,
 * Gemma for English.
 */
enum class Language(
    val whisperCode: String,
    val label: String,
    val llm: ModelFile,
    val nCtx: Int,
) {
    PL("pl", "Polski", Models.bielik, nCtx = 8192),
    EN("en", "English", Models.gemma, nCtx = 8192);

    val system: String
        get() = when (this) {
            PL -> """
                Jesteś asystentem, który pisze notatki ze spotkań na podstawie transkrypcji.
                Zasady:
                - Pisz wyłącznie to, co wynika z transkrypcji. Niczego nie dopowiadaj.
                - Nie wymyślaj imion ani nazwisk. Używaj tylko tych, które padły w transkrypcji.
                - Jeśli ktoś mówi „ja zrobię”, a nie wiadomo kto to, napisz „mówca (nieustalony)”.
                - Jeśli termin nie padł, napisz „termin nieustalony”.
                - Transkrypcja może zawierać błędy rozpoznawania mowy; nie poprawiaj sensu wypowiedzi.
                Odpowiadaj po polsku, w formacie Markdown.
            """.trimIndent()
            EN -> """
                You write meeting notes from a transcript.
                Rules:
                - Write only what the transcript supports. Do not add anything.
                - Never invent names. Use only names that appear in the transcript.
                - If someone says "I'll do it" and the speaker is unknown, write "speaker (unknown)".
                - If no deadline was stated, write "no deadline set".
                - The transcript may contain speech-recognition errors; do not change what was meant.
                Answer in English, in Markdown.
            """.trimIndent()
        }

    // The text is inserted after trimIndent(): its lines start at column 0, so
    // interpolating it first would leave nothing to trim and the layout below
    // would reach the model indented like a code block.
    fun notePrompt(transcript: String): String = when (this) {
        PL -> """
            Transkrypcja spotkania:
            ---
            %TEXT%
            ---
            Napisz notatkę w dokładnie tym układzie:

            ## Streszczenie
            (3–6 zdań)

            ## Ustalenia
            - (każda decyzja w osobnym punkcie)

            ## Zadania
            | Kto | Co | Do kiedy |
            |---|---|---|
        """.trimIndent()
        EN -> """
            Meeting transcript:
            ---
            %TEXT%
            ---
            Write the note in exactly this layout:

            ## Summary
            (3–6 sentences)

            ## Decisions
            - (one decision per bullet)

            ## Action items
            | Who | What | Due |
            |---|---|---|
        """.trimIndent()
    }.replace("%TEXT%", transcript.trim())

    /** Merges notes written for consecutive parts of a long meeting into one. */
    fun mergePrompt(partNotes: List<String>): String {
        val joined = partNotes.withIndex().joinToString("\n\n") { (i, n) ->
            (if (this == PL) "### Część ${i + 1}\n" else "### Part ${i + 1}\n") + n
        }
        return when (this) {
            PL -> """
                Poniżej są notatki z kolejnych części jednego długiego spotkania.
                ---
                %TEXT%
                ---
                Połącz je w jedną notatkę w tym samym układzie (Streszczenie, Ustalenia, Zadania).
                Usuń powtórzenia. Nie dodawaj niczego, czego nie ma w notatkach częściowych.
            """.trimIndent()
            EN -> """
                Below are notes from consecutive parts of one long meeting.
                ---
                %TEXT%
                ---
                Merge them into one note with the same layout (Summary, Decisions, Action items).
                Remove duplicates. Do not add anything that is not in the partial notes.
            """.trimIndent()
        }.replace("%TEXT%", joined)
    }
}
