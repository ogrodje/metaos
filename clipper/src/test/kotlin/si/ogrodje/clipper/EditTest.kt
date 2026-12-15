package si.ogrodje.clipper

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The cut by words, captions' chunks and spelling, as podcast-clipper's words.py has them */
class EditTest {
    private fun w(start: Double, end: Double, text: String, speaker: String? = "1") = ClipWord(start, end, text, speaker)

    @Test
    fun `a long pause is cut out and each piece is padded`() {
        val words = listOf(w(10.0, 10.4, "Ena"), w(10.5, 10.9, "dva"), w(13.0, 13.4, "tri"), w(13.5, 13.9, "štiri."))
        val pieces = tight(listOf(Piece(9.0, 20.0)), words)
        assertEquals(2, pieces.size)
        assertEquals(9.9, pieces[0].start, 1e-6)
        assertEquals(11.0, pieces[0].end, 1e-6)
        assertEquals(12.9, pieces[1].start, 1e-6)
        // the last runs on after its last word, the payoff's hold, as words.py has it
        assertEquals(14.85, pieces[1].end, 1e-6)
    }

    @Test
    fun `a lone filler isn't a piece`() {
        val words = listOf(w(10.0, 10.4, "Ena"), w(10.5, 10.9, "dva"), w(12.0, 12.2, "ja"), w(14.0, 14.4, "tri"))
        val pieces = tight(listOf(Piece(9.0, 20.0)), words, endHold = 0.0)
        assertEquals(listOf(Piece(9.9, 11.0), Piece(13.9, 14.5)), pieces)
    }

    @Test
    fun `the last piece stops before the next word`() {
        val words = listOf(w(10.0, 10.4, "Ena"), w(10.5, 10.9, "dva"), w(11.3, 11.6, "naprej"))
        val pieces = tight(listOf(Piece(9.0, 11.0)), words)
        assertEquals(1, pieces.size)
        assertEquals(11.15, pieces[0].end, 1e-6)
    }

    @Test
    fun `a spec's pieces are checked and kept without tight`() {
        val words = listOf(w(10.0, 10.4, "Ena"))
        assertEquals(listOf(Piece(5.0, 12.0)), piecesOf(ClipSpec(listOf(listOf(5.0, 12.0)), tight = null), words))
        assertThrows<IllegalArgumentException> { piecesOf(ClipSpec(listOf(listOf(12.0, 5.0))), words) }
        assertThrows<IllegalArgumentException> { piecesOf(ClipSpec(listOf(listOf(1.0, 5.0), listOf(4.0, 8.0))), words) }
    }

    @Test
    fun `the edit maps clip time to source time across pieces`() {
        val edit = Edit(listOf(Piece(10.0, 12.0), Piece(20.0, 23.0)))
        assertEquals(5.0, edit.duration, 1e-9)
        assertEquals(11.0, edit.sourceTime(1.0), 1e-9)
        assertEquals(21.0, edit.sourceTime(3.0), 1e-9)
        assertEquals(3.0, edit.clipTime(21.0)!!, 1e-9)
        assertNull(edit.clipTime(15.0))
        val words = edit.words(listOf(w(10.5, 10.8, "ena"), w(15.0, 15.3, "ven"), w(20.2, 20.5, "bošjaku,")), mapOf("bošjaku" to "bolšjaku"))
        assertEquals(listOf("ena", "bolšjaku,"), words.map { it.text })
        assertEquals(2.2, words[1].start, 1e-9)
    }

    @Test
    fun `fixes keep the punctuation and a sentence's capital`() {
        val fixes = mapOf("raspberry" to "Raspberry", "scancelat" to "skenslat", "eee" to "")
        assertEquals("Raspberry?", fixWord("raspberry?", fixes))
        assertEquals("Skenslat,", fixWord("Scancelat,", fixes))
        assertNull(fixWord("eee", fixes))
        assertEquals("drugo", fixWord("drugo", fixes))
    }

    @Test
    fun `captions break at pauses, phrases and their length`() {
        val words = listOf(
            Word(0.0, 0.3, "Zdaj", "1"), Word(0.35, 0.6, "pa", "1"), Word(0.65, 0.9, "res,", "1"),
            Word(0.95, 1.2, "ker", "1"), Word(1.25, 1.5, "je", "1"), Word(1.55, 1.8, "tako", "1"), Word(1.85, 2.1, "ful", "1"),
            Word(3.0, 3.3, "konec.", "1"),
        )
        val chunks = chunks(words, maxWords = 3, maxChars = 22)
        assertEquals(listOf(listOf("Zdaj", "pa", "res,"), listOf("ker", "je", "tako"), listOf("ful"), listOf("konec.")),
            chunks.map { c -> c.words.map { it.text } })
        assertEquals(2.7, chunks[2].end, 1e-9)
        assertEquals("res", cleanWord("res,"))
        assertEquals("KONEC", cleanWord("konec.", upper = true))
    }
}
