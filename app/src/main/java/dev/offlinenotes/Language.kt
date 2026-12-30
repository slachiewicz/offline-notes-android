package dev.offlinenotes

/**
 * The meeting language, chosen by the user before recording or importing. It
 * fixes the language of the transcript and picks the note model: Bielik for Polish,
 * Gemma for English.
 */
enum class Language(
    val code: String,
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
                - Pisz wyłącznie to, co padło w transkrypcji. Niczego nie dopowiadaj i nie zgaduj.
                - Krótka albo luźna rozmowa daje krótką notatkę. Lepiej napisać mniej, niż coś wymyślić.
                - Ustalenie to decyzja, na którą rozmówcy się zgodzili. Jeśli żadnej nie było, napisz „Brak ustaleń.”.
                - Zadanie wpisz tylko wtedy, gdy ktoś wyraźnie zobowiązał się coś zrobić albo ktoś mu to zlecił. Uwagi, pytania i życzenia nie są zadaniami. Jeśli zadań nie było, napisz „Brak zadań.” zamiast tabeli.
                - W kolumnie Kto wpisz imię, które padło w transkrypcji. Jeśli nie wiadomo kto, wpisz „nieustalony”. Nie używaj określeń takich jak użytkownik, uczestnik, osoba prowadząca.
                - W kolumnie Do kiedy wpisz termin tylko wtedy, gdy padł. Inaczej wpisz „nieustalony”.
                - Nagłówki przepisz dokładnie tak, jak w podanym układzie.
                - Transkrypcja może zawierać błędy rozpoznawania mowy; nie poprawiaj sensu wypowiedzi.
                Odpowiadaj po polsku, w formacie Markdown.
            """.trimIndent()
            EN -> """
                You write meeting notes from a transcript.
                Rules:
                - Write only what was said in the transcript. Do not add or guess anything.
                - A short or casual conversation gives a short note. Writing less is better than inventing.
                - A decision is something the speakers agreed on. If there was none, write "No decisions.".
                - Add an action item only when someone clearly committed to do something or was asked to. Remarks, questions and wishes are not action items. If there were none, write "No action items." instead of the table.
                - In the Who column write a name said in the transcript. If it is not known who, write "unknown". Do not use labels such as user, participant or host.
                - In the Due column write a date only if one was said. Otherwise write "unknown".
                - Copy the headings exactly as in the given layout.
                - The transcript may contain speech-recognition errors; do not change what was meant.
                Answer in English, in Markdown.
            """.trimIndent()
        }

    /** The note's section headings, in order; the model's spelling is corrected to these. */
    val headings: List<String>
        get() = when (this) {
            PL -> listOf("Streszczenie", "Ustalenia", "Zadania")
            EN -> listOf("Summary", "Decisions", "Action items")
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
            (od 1 do 5 zdań o tym, o czym była rozmowa)

            ## Ustalenia
            - (każda decyzja w osobnym punkcie albo „Brak ustaleń.”)

            ## Zadania
            | Kto | Co | Do kiedy |
            |---|---|---|
            (albo „Brak zadań.” zamiast tabeli)
        """.trimIndent()
        EN -> """
            Meeting transcript:
            ---
            %TEXT%
            ---
            Write the note in exactly this layout:

            ## Summary
            (1 to 5 sentences on what was discussed)

            ## Decisions
            - (one decision per bullet, or "No decisions.")

            ## Action items
            | Who | What | Due |
            |---|---|---|
            (or "No action items." instead of the table)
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
                Połącz je w jedną notatkę z nagłówkami „## Streszczenie”, „## Ustalenia” i „## Zadania”.
                Usuń powtórzenia. Nie dodawaj niczego, czego nie ma w notatkach częściowych.
                Jeśli w żadnej części nie było zadań, napisz „Brak zadań.”.
            """.trimIndent()
            EN -> """
                Below are notes from consecutive parts of one long meeting.
                ---
                %TEXT%
                ---
                Merge them into one note with the headings "## Summary", "## Decisions" and "## Action items".
                Remove duplicates. Do not add anything that is not in the partial notes.
                If no part had action items, write "No action items.".
            """.trimIndent()
        }.replace("%TEXT%", joined)
    }
}
