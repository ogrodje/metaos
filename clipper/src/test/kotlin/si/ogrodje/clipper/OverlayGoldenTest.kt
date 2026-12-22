package si.ogrodje.clipper

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import si.ogrodje.clipper.overlay.CaptionStyle
import si.ogrodje.clipper.overlay.Face
import si.ogrodje.clipper.overlay.Java2DRenderer
import si.ogrodje.clipper.overlay.Layer
import si.ogrodje.clipper.overlay.Png
import si.ogrodje.clipper.overlay.caption
import si.ogrodje.clipper.overlay.endCard
import si.ogrodje.clipper.overlay.headline
import si.ogrodje.clipper.overlay.sticker
import java.awt.Font
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The overlays as they're drawn, against their golden images in src/test/resources/golden: Java2D fills glyphs'
 * outlines with its own rasteriser, whatever the platform's, so they agree to within antialiasing. A change to how
 * they look writes them again, to look at before it's committed: `./gradlew -p clipper test -Pgolden`.
 */
class OverlayGoldenTest {
    private val r = Java2DRenderer()
    private val update = System.getProperty("clipper.golden.update") != null
    private val dir = File(System.getProperty("clipper.golden.dir") ?: "src/test/resources/golden")

    private val parts: Map<String, () -> Layer> = mapOf(
        "headline" to { headline(r, "Bodo otroci spet\nprogramirali na Raspberry Pi?", 72f, "Ana Novak", Float.MAX_VALUE) },
        "caption-clean" to { caption(r, listOf("Čez", "žogo", "ŠČŽĆ", "starši"), 1, CaptionStyle.CLEAN, 86f, 788f) },
        "caption-bold" to { caption(r, listOf("ŠČŽĆ", "ŽE", "ĆEVAPČIČI"), 2, CaptionStyle.BOLD, 90f, 788f) },
        "sticker" to { sticker(r, "Linux!", 60f) },
        "endcard" to { endCard(r, 540, 960, 1.2, "Poletna vročica", "S05E08", "ogrodje.si", 0.5f, 394f) },
    )

    @Test
    fun `every face has Slovenian and Croatian letters`() {
        for (face in Face.entries) {
            val font = Font.createFont(Font.TRUETYPE_FONT, face.bytes.inputStream())
            assertTrue(font.canDisplayUpTo("ŠČŽĆšččžćđĐ") == -1, "$face lacks a letter")
            assertTrue(font.family.startsWith("Iosevka"), "$face is ${font.family}")
        }
    }

    @TestFactory
    fun overlays() = parts.map { (name, draw) ->
        DynamicTest.dynamicTest(name) {
            draw().use { layer ->
                val rgba = layer.rgba()
                val file = File(dir, "$name.png")
                if (update) {
                    dir.mkdirs()
                    file.writeBytes(Png.bytes(rgba, layer.width, layer.height))
                    return@dynamicTest
                }
                if (!file.exists()) fail("No golden image $file: ./gradlew -p clipper test -Pgolden writes it")
                val golden = ImageIO.read(file)
                assertEquals(golden.width to golden.height, layer.width to layer.height, "$name's size")
                var sum = 0L
                var worst = 0
                for (y in 0 until layer.height) for (x in 0 until layer.width) {
                    val g = golden.getRGB(x, y)
                    val i = (y * layer.width + x) * 4
                    val a = intArrayOf(rgba[i].toInt() and 0xFF, rgba[i + 1].toInt() and 0xFF, rgba[i + 2].toInt() and 0xFF, rgba[i + 3].toInt() and 0xFF)
                    val b = intArrayOf(g shr 16 and 0xFF, g shr 8 and 0xFF, g and 0xFF, g ushr 24)
                    // colour counts as much as it's seen
                    val d = (0..2).maxOf { abs(a[it] * a[3] - b[it] * b[3]) / 255 }.coerceAtLeast(abs(a[3] - b[3]))
                    sum += d
                    worst = maxOf(worst, d)
                }
                val mean = sum.toDouble() / (layer.width * layer.height)
                assertTrue(mean < 1.0, "$name differs from its golden image: %.2f on average, %d at most".f(mean, worst))
            }
        }
    }
}
