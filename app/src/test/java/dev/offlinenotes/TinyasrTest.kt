package dev.offlinenotes

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.GZIPOutputStream

class TinyasrTest {

    private fun word(text: String, start: Double, join: Boolean = false) =
        """{"text":"$text","start":$start,"end":${start + 0.2}${if (join) ""","join":true""" else ""}}"""

    @Test
    fun `each sentence gets the time of its first word`() {
        val json = "[${word("Dzień", 0.5)},${word("dobry.", 0.9)},${word("Wersja", 61.0)},${word("3.5", 61.4)},${word("działa.", 62.0)}]"
        assertEquals(
            "[00:02:00] Dzień dobry.\n[00:03:01] Wersja 3.5 działa.\n",
            TinyWord.lines(TinyWord.parse(JSONArray(json)), 120),
        )
    }

    @Test
    fun `a joined word has no space before it`() {
        val json = "[${word("5", 1.0)},${word("%", 1.2, join = true)}]"
        assertEquals("[00:00:01] 5%\n", TinyWord.lines(TinyWord.parse(JSONArray(json)), 0))
    }

    @Test
    fun `silence gives no lines`() {
        assertEquals("", TinyWord.lines(TinyWord.parse(JSONArray("[]")), 0))
    }

    @Test
    fun `a sentence split between two pieces of a file stays one line`() {
        val s = TinySentences()
        fun add(json: String, last: Boolean = false) = s.add(TinyWord.parse(JSONArray(json)), last)
        assertEquals(
            "[00:00:58] Tak.\n",
            add("[${word("Tak.", 58.0)},${word("Wracamy", 59.0)}]"),
        )
        assertEquals("", add("[]"))
        assertEquals("[00:00:59] Wracamy do tematu.\n", add("[${word("do", 60.1)},${word("tematu.", 60.4)},${word("Bez", 62.0)}]"))
        assertEquals("[00:01:02] Bez kropki\n", add("[${word("kropki", 62.5)}]", last = true))
        assertEquals("", add("[]", last = true))
    }

    @Test
    fun `live events build the transcript and keep the open words apart`() {
        val t = TinyLiveText()
        t.apply("""[{"type":"partial","open":[${word("Dzień", 0.5)}],"tail":[${word("dob", 0.9)}]}]""")
        assertEquals("Dzień dob", t.partial)
        assertEquals("", t.stamped.toString())

        t.apply(
            """[{"type":"eou","at":1.4,"p":0.93},{"type":"commit","words":[${word("Dzień", 0.5)},${word("dobry.", 0.9)}]},""" +
                """{"type":"partial","open":[],"tail":[${word("Zaczynamy", 2.0)}]}]""",
        )
        assertEquals("[00:00:00] Dzień dobry.", t.stamped.toString().trim())
        assertEquals("Zaczynamy", t.partial)

        t.apply("""[{"type":"commit","words":[${word("Zaczynamy.", 2.0)}]}]""")
        assertEquals("[00:00:00] Dzień dobry.\n[00:00:02] Zaczynamy.", t.stamped.toString().trim())
        assertEquals("", t.partial)
    }

    @Test
    fun `a gzip model is unpacked and its size checked`(@TempDir dir: File) {
        val gz = File(dir, "m.gz").apply { GZIPOutputStream(outputStream()).use { it.write(ByteArray(5000) { 7 }) } }
        assertEquals(5000, Models.unpack(gz, File(dir, "m"), 5000).length())
        assertThrows(IllegalStateException::class.java) { Models.unpack(gz, File(dir, "m2"), 4999) }
    }
}
