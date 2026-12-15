package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What's made of an agent's moments (ClipSuggestions.kt), and of its answer (Agents.kt), without Spring */
class ClipSuggestionRulesTest {

    private val json = JsonMapper.builder().build()

    // A word a second from [from], each 0.8 s long
    private fun words(from: Double, count: Int, prefix: String = "w") =
        (0 until count).map { TranscriptWord(from + it, from + it + 0.8, "$prefix${(from + it).toInt()}") }

    // Two speakers taking turns of 18 words, 20 s apart, from 0:10
    private val said = (0 until 15).flatMap { words(10.0 + 20 * it, 18) }
    private val speakers = listOf(TranscriptSpeaker("1", "Maja Novak"), TranscriptSpeaker("2"))

    private fun moment(start: Double, end: Double, rank: Int, score: Int? = null, style: ClipStyle = ClipStyle.CHILL) =
        MomentCandidate(listOf(ClipPiece(start, end)), "Naslov", style, null, null, null, rank, score, "Zakaj")

    @Test
    fun `the agent's JSON, wherever it is in its answer`() {
        assertEquals("""{"moments": []}""", agentJson("""{"moments": []}"""))
        assertEquals("""{"moments": [1]}""", agentJson("Here they are:\n```json\n{\"moments\": [1]}\n```\nEnjoy."))
        assertEquals("""[{"a": 1}]""", agentJson("""The moments: [{"a": 1}] as asked"""))
        assertNull(agentJson("I couldn't find any."))
        assertNull(agentJson("""{"moments": [}"""))
        assertNull(agentJson("42"))
    }

    @Test
    fun `reads moments leniently, as a model writes them`() {
        val moments = momentsIn(
            json.readValue<Any>(
                """
                {"moments": [
                  {"start": 754, "end": "13:21.5", "headline": "  Ure  lažejo ", "style": "bold", "sticker": "Res?",
                   "stickerWord": "ure", "focus": "Speaker 2", "score": 91.6, "reason": "Presenetljivo."},
                  {"pieces": [[70, 80], {"start": 90, "end": 100}], "style": "loud"},
                  {"start": 10},
                  {"start": 20, "end": 15},
                  {"rank": 1, "start": "1:00", "end": "1:30", "score": 140}
                ]}
                """.trimIndent()
            )
        )
        assertEquals(3, moments.size)
        val first = moments[0]
        assertEquals(listOf(ClipPiece(754.0, 801.5)), first.pieces)
        assertEquals("Ure lažejo", first.headline)
        assertEquals(ClipStyle.BOLD, first.style)
        assertEquals(1, first.rank)
        assertEquals(92, first.score)
        assertEquals("Speaker 2", first.focus)
        // A style it doesn't know is CHILL; its rank its place in the list
        assertEquals(listOf(ClipPiece(70.0, 80.0), ClipPiece(90.0, 100.0)), moments[1].pieces)
        assertEquals(ClipStyle.CHILL, moments[1].style)
        assertEquals(2, moments[1].rank)
        assertEquals(100, moments[2].score)
        // The list itself, too
        assertEquals(1, momentsIn(json.readValue<Any>("""[{"start": 1, "end": 9}]""")).size)
        assertEquals(emptyList(), momentsIn(null))
    }

    @Test
    fun `cuts moments at the transcript's words`() {
        // From the second its stretch starts (0:30) to the word said before 1:00.3: 30.0 to 60.8
        assertEquals(listOf(ClipPiece(30.0, 60.8)), snapToWords(listOf(ClipPiece(29.6, 60.3)), said))
        // Inside a word, that word too
        assertEquals(listOf(ClipPiece(31.0, 34.8)), snapToWords(listOf(ClipPiece(31.5, 34.2)), said))
        // Pieces that run into each other once cut are one, as are those less than a second apart; those further apart not
        assertEquals(listOf(ClipPiece(30.0, 40.8)), snapToWords(listOf(ClipPiece(30.0, 35.0), ClipPiece(35.1, 40.5)), said))
        assertEquals(
            listOf(ClipPiece(30.0, 34.8), ClipPiece(37.0, 40.8)),
            snapToWords(listOf(ClipPiece(30.0, 35.0), ClipPiece(36.9, 40.5)), said),
        )
        // Where nobody speaks, none
        assertNull(snapToWords(listOf(ClipPiece(28.0, 29.9)), said))
        assertNull(snapToWords(listOf(ClipPiece(500.0, 600.0)), said))
    }

    @Test
    fun `keeps the best moments that hold up, ranked again`() {
        val picked = pickMoments(
            listOf(
                moment(250.0, 275.0, rank = 4),
                moment(29.6, 60.3, rank = 1, score = 90),
                // The same moment as the first, more or less
                moment(31.0, 58.0, rank = 2, score = 95),
                // A clip's moment, or a dismissed suggestion's
                moment(198.0, 228.0, rank = 2, score = 80),
                // Too short, and too long
                moment(100.0, 102.0, rank = 2),
                moment(10.0, 260.0, rank = 2),
                // The same moment as the one before it, which scored higher
                moment(120.0, 150.0, rank = 3, score = 40),
                moment(110.0, 140.0, rank = 3, score = 60),
            ),
            said, speakers, taken = listOf(listOf(ClipPiece(200.0, 230.0))), count = 3, duration = 3600.0,
        )
        assertEquals(listOf(1, 2, 3), picked.map { it.rank })
        assertEquals(
            listOf(listOf(ClipPiece(30.0, 60.8)), listOf(ClipPiece(110.0, 139.8)), listOf(ClipPiece(250.0, 274.8))),
            picked.map { it.spec.pieces },
        )
        assertEquals(90, picked.first().score)
        // Past the video's end, none
        assertEquals(emptyList(), pickMoments(listOf(moment(29.6, 60.3, 1)), said, speakers, emptyList(), 3, duration = 45.0))
    }

    @Test
    fun `fits what's on a moment to it`() {
        val long = "Zakaj so ure, ki jih nosimo na zapestju, vedno malo narobe in kaj o tem pravi fizika, ki jo je " +
            "razložil gost te epizode v dolgem pogovoru"
        val bold = MomentCandidate(listOf(ClipPiece(30.0, 50.0)), long, ClipStyle.BOLD, "Res?", "W35.", "Maja Novak", 1, 80, "Zakaj")
        val spec = pickMoments(listOf(bold), said, speakers, emptyList(), 1, null).single().spec
        assertTrue(spec.headline!!.length <= 120 && spec.headline.endsWith("…"), spec.headline)
        // The sticker at the word as it was said, whoever's on screen by their label
        assertEquals(ClipSticker("Res?", "w35"), spec.sticker)
        assertEquals("1", spec.focus)
        // A sticker only on a BOLD one, at a word said in it; nobody the transcript has, whoever speaks
        val chill = bold.copy(style = ClipStyle.CHILL, focus = "Speaker 3")
        val plain = pickMoments(listOf(chill), said, speakers, emptyList(), 1, null).single().spec
        assertNull(plain.sticker)
        assertNull(plain.focus)
        assertEquals(
            ClipSticker("Res?", null),
            pickMoments(listOf(bold.copy(stickerWord = "w99")), said, speakers, emptyList(), 1, null).single().spec.sticker,
        )
        assertEquals("2", focusOf("2", speakers))
        assertEquals("2", focusOf("speaker 2", speakers))
    }

    @Test
    fun `cuts text at a word`() {
        assertEquals("Kratko", shortened("Kratko", 10))
        assertEquals("Ena dva…", shortened("Ena dva tri štiri", 12))
        assertEquals(10.0, overlap(listOf(ClipPiece(0.0, 20.0)), listOf(ClipPiece(10.0, 30.0))))
    }
}
