package si.ogrodje.clipper

import io.temporal.common.converter.DataConverter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Crops, seats and speakers, and the contract's JSON */
class FramingTest {
    @Test
    fun `a crop puts the face at the format's point, even, inside the source`() {
        for (format in Format.entries) {
            for (face in listOf(Face(960.0, 400.0, 300.0, 0.9, null), Face(100.0, 200.0, 120.0, 0.9, null), Face(1880.0, 900.0, 200.0, 0.9, null))) {
                val w = window(face, format, 1920.0, 1080.0)
                assertTrue(w.x >= 0 && w.y >= 0 && w.x + w.w <= 1920 && w.y + w.h <= 1080, "$format $face: $w")
                assertTrue(w.x % 2 == 0 && w.y % 2 == 0 && w.w % 2 == 0 && w.h % 2 == 0, "$format $face: $w")
                assertEquals(format.width.toDouble() / format.height, w.w.toDouble() / w.h, 0.01)
            }
            // a face in the middle lands at the format's point
            val w = window(Face(960.0, 500.0, 220.0, 0.9, null), format, 1920.0, 1080.0)
            assertEquals(format.width * format.faceX, w.face.cx, 4.0)
        }
    }

    @Test
    fun `a small face is pushed in, up to 1_8 times`() {
        val far = window(Face(960.0, 400.0, 60.0, 0.9, null), Format.VERTICAL, 1920.0, 1080.0)
        assertEquals(600, far.h)
        val near = window(Face(960.0, 400.0, 400.0, 0.9, null), Format.VERTICAL, 1920.0, 1080.0)
        assertEquals(1080, near.h)
    }

    @Test
    fun `seats go to speakers one each, with how sure`() {
        val score = arrayOf(doubleArrayOf(0.1, 2.0), doubleArrayOf(1.5, 0.2), doubleArrayOf(0.3, 0.4))
        val match = bestMatch(score).sortedBy { it.first }
        assertEquals(listOf(0 to 1, 1 to 0), match.map { it.first to it.second })
        assertEquals(1.9, match[0].third, 1e-9)
        assertEquals(listOf("2", "1"), speakersOf(listOf(SpeakerTurn("1", 0.0, 10.0), SpeakerTurn("2", 10.0, 40.0), SpeakerTurn("3", 40.0, 40.5))))
        assertEquals(listOf(0, 3, 6, 9), spread((0..9).toList(), 4))
    }

    @Test
    fun `formats, styles and qualities it doesn't know are refused`() {
        assertEquals(Format.SQUARE, Format.of("square"))
        assertThrows<ClipperRefused> { Format.of("LANDSCAPE") }
        assertThrows<ClipperRefused> { Style.of("LOUD") }
        assertThrows<ClipperRefused> { Quality.of("DRAFT") }
    }

    @Test
    fun `the contract's types go through Temporal's converter as MetaOS sends them`() {
        val converter: DataConverter = WorkflowsConfig().temporalDataConverter()
        val request = RenderRequest(
            "c1", "PREVIEW", "https://storage/source.mp4",
            ClipSpec(listOf(listOf(10.0, 70.5)), style = "BOLD", formats = listOf("VERTICAL", "SQUARE"), headline = "Naslov",
                sticker = Sticker("Linux!", "linux"), who = listOf(WhoSpan(12.0, 14.0, speaker = "2")), fixes = mapOf("a" to "b")),
            listOf(ClipWord(10.1, 10.4, "Ena", "1")),
            listOf(CameraAngle("A1", 0.6, listOf(0.1, -0.2), listOf(Seat(1, 0.1, 0.2, 0.05, 0.09, "1", 0.8, "p1", manual = true)))),
            EpisodeInfo("S05E08", "Poletna vročica", "Ogrodje", mapOf("1" to "Ana")),
            listOf(FormatOutput("VERTICAL", Upload("https://u/v", mapOf("x-goog-resumable" to "start")), Upload("https://u/g"), null)),
        )
        val back = converter.fromPayload(converter.toPayload(request).get(), RenderRequest::class.java, RenderRequest::class.java)
        assertEquals(request, back)
        // MetaOS's Upload always has headers; a missing field takes its default
        val json = """{"duration":1.5,"formats":[{"format":"VERTICAL","width":540,"height":960,"size":10,"checks":[{"kind":"FROZEN","severity":"ISSUE","at":null,"message":"m","extra":1}]}]}"""
        val result = converter.fromPayload(io.temporal.api.common.v1.Payload.newBuilder()
            .putMetadata("encoding", com.google.protobuf.ByteString.copyFromUtf8("json/plain"))
            .setData(com.google.protobuf.ByteString.copyFromUtf8(json)).build(), RenderResult::class.java, RenderResult::class.java)
        assertEquals("FROZEN", result.formats[0].checks[0].kind)
    }
}
