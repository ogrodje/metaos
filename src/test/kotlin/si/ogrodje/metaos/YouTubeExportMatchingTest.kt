package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which of the channel's videos each file in Google's export is (YouTubeExportMatching.kt): never by a guess */
class YouTubeExportMatchingTest {

    private fun files(vararg named: Pair<String, Long>) = named.mapIndexed { index, (name, size) -> ExportFile(index, "Takeout/YouTube/videos/$name", size) }

    private fun List<ExportMatch>.said() = map { Triple(it.file.name.substringAfterLast('/'), it.videoId, it.by) }

    @Test
    fun `a file named after a video's title is that video, however a file name has the title`() {
        val matched = matchExport(
            files(
                "S05E08 Vres gams.mp4" to 100,
                "S05E09_ Svet umetne inteligence.mp4" to 200,
                "Šumniki – čšž (v živo).mov" to 300,
                "Something else.mp4" to 400,
            ),
            listOf(
                ExportedVideo("aaaaaaaaaa1", "S05E08: Vres/gams?"),
                ExportedVideo("bbbbbbbbbb2", "S05E09: Svet umetne inteligence"),
                ExportedVideo("ccccccccc3c", "ŠUMNIKI — ČŠŽ (v živo)"),
            ),
            emptyList(),
        )
        assertEquals(
            listOf(
                Triple("S05E08 Vres gams.mp4", "aaaaaaaaaa1", ExportMatchedBy.TITLE),
                Triple("S05E09_ Svet umetne inteligence.mp4", "bbbbbbbbbb2", ExportMatchedBy.TITLE),
                Triple("Šumniki – čšž (v živo).mov", "ccccccccc3c", ExportMatchedBy.TITLE),
                Triple("Something else.mp4", null, null),
            ),
            matched.said(),
        )
        assertEquals("neither its name nor its size is any video's the export or the channel lists", matched.last().why)
    }

    @Test
    fun `a video's ID in a file's name, or a long title cut short, is that video`() {
        val matched = matchExport(
            files(
                "dQw4w9WgXcQ.mp4" to 100,
                "Ogrodje - abcDEF_1234.mp4" to 200,
                "S04E12 Kako smo zgradili podatkovno platformo za.mp4" to 300,
                "S04E1.mp4" to 400,
            ),
            listOf(
                ExportedVideo("dQw4w9WgXcQ", "Never"),
                ExportedVideo("abcDEF_1234", "Ogrodje"),
                ExportedVideo("lllllllllll", "S04E12: Kako smo zgradili podatkovno platformo za celo državo in preživeli"),
                ExportedVideo("sssssssssss", "S04E12: Kratko"),
            ),
            emptyList(),
        )
        assertEquals(
            listOf(
                Triple("dQw4w9WgXcQ.mp4", "dQw4w9WgXcQ", ExportMatchedBy.ID),
                // Its ID and its title say the same
                Triple("Ogrodje - abcDEF_1234.mp4", "abcDEF_1234", ExportMatchedBy.ID),
                Triple("S04E12 Kako smo zgradili podatkovno platformo za.mp4", "lllllllllll", ExportMatchedBy.TITLE),
                // A short start isn't taken for a title's
                Triple("S04E1.mp4", null, null),
            ),
            matched.said(),
        )
    }

    @Test
    fun `two videos with the same title, or two files with the same name, are told apart by their sizes as uploaded, or not at all`() {
        val videos = listOf(ExportedVideo("aaaaaaaaaa1", "Napovednik"), ExportedVideo("bbbbbbbbbb2", "Napovednik"))
        val two = files("Napovednik.mp4" to 1000, "Napovednik(1).mp4" to 2000)
        val unsure = matchExport(two, videos, emptyList())
        assertEquals(listOf(null, null), unsure.map { it.videoId })
        assertEquals("another file in the export has the same name", unsure[0].why)

        val sure = matchExport(two, videos, listOf(OriginalUpload("aaaaaaaaaa1", "napovednik.mov", 2000), OriginalUpload("bbbbbbbbbb2", null, 1000)))
        assertEquals(
            listOf(Triple("Napovednik.mp4", "bbbbbbbbbb2", ExportMatchedBy.FILE_SIZE), Triple("Napovednik(1).mp4", "aaaaaaaaaa1", ExportMatchedBy.FILE_SIZE)),
            sure.said(),
        )

        // One file, two videos with its title
        val one = matchExport(files("Napovednik.mp4" to 3000), videos, emptyList()).single()
        assertNull(one.videoId)
        assertEquals("2 videos have that title", one.why)

        // Two files as big tell nothing by their size
        val big = matchExport(files("x.mp4" to 5000, "y.mp4" to 5000), emptyList(), listOf(OriginalUpload("aaaaaaaaaa1", null, 5000)))
        assertEquals(listOf("another file in the export is as big", "another file in the export is as big"), big.map { it.why })
    }

    @Test
    fun `a file named as it was uploaded is that video, and one the ways disagree on isn't any`() {
        val uploads = listOf(OriginalUpload("aaaaaaaaaa1", "C:\\Videos\\ogrodje_s5e8_final.mov", 123), OriginalUpload("bbbbbbbbbb2", "render.mp4", 999))
        val matched = matchExport(
            files("ogrodje_s5e8_final.mov" to 777, "S05E09 Svet.mp4" to 999),
            listOf(ExportedVideo("aaaaaaaaaa1", "S05E08: Vres gams"), ExportedVideo("cccccccccc3", "S05E09: Svet")),
            uploads,
        )
        assertEquals(Triple("ogrodje_s5e8_final.mov", "aaaaaaaaaa1", ExportMatchedBy.FILE_NAME), matched.said()[0])
        // Its name is one video's title, its size another's upload
        assertNull(matched[1].videoId)
        assertEquals("it could be 2 videos: bbbbbbbbbb2 by its size, as uploaded, cccccccccc3 by its name, the video's title", matched[1].why)
    }

    @Test
    fun `names and titles are compared by their words`() {
        assertEquals("s05e08 vres gams", exportTitle("S05E08: Vres/Gams?"))
        assertEquals("S05E08 Vres gams", exportBaseName("Takeout/YouTube/videos/S05E08 Vres gams.mp4"))
    }
}
