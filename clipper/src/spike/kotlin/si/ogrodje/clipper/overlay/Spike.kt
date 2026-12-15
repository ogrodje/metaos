package si.ogrodje.clipper.overlay

import java.io.File
import si.ogrodje.clipper.f
import kotlin.system.measureNanoTime

/**
 * Phase 0's comparison of the two renderers: each style's parts drawn by both, side by side over a grey checker as
 * they'd be over video, and how long a minute's states take each (README.md has what it found):
 * `./gradlew -p clipper overlays --args='<out dir>'`
 */
fun main(args: Array<String>) {
    val dir = File(args.getOrNull(0) ?: "build/overlays").apply { mkdirs() }
    val renderers = listOf(SkiaRenderer(), Java2DRenderer())
    for (r in renderers) {
        // warm up: fonts, natives, the JIT
        repeat(3) { samples(r).forEach { (_, l) -> l.rgba(); l.close() } }
    }
    for (r in renderers) {
        for ((name, layer) in samples(r)) {
            File(dir, "${r.name}-$name.png").writeBytes(Png.bytes(onChecker(layer.rgba(), layer.width, layer.height), layer.width, layer.height))
            layer.close()
        }
    }
    // A minute's states, as a render draws them: 200 caption states, a headline, 54 sticker frames, 26 end card frames
    val words = "Zdaj se mi zdi pa, da je tako ful hilarije, ker čez šest žab".split(" ")
    for (r in renderers) {
        var encode = 0L
        val draw = measureNanoTime {
            repeat(200) { i ->
                val layer = caption(r, words.subList(i % 8, i % 8 + 4), i % 4, if (i % 2 == 0) CaptionStyle.CLEAN else CaptionStyle.BOLD, 86f, 788f)
                encode += measureNanoTime { Png.bytes(layer.rgba(), layer.width, layer.height) }
                layer.close()
            }
            headline(r, "Kdo se zdaj sploh še uči programirati?", 72f, "Ana Novak", 800f).use { encode += measureNanoTime { Png.bytes(it.rgba(), it.width, it.height) } }
            sticker(r, "Linux!", 60f).use { s ->
                repeat(54) { i ->
                    r.layer(420, 260).use { l ->
                        l.draw(s, 210f, 130f, 0.6f + 0.4f * backOut(i / 7.5).toFloat(), -6f + 4f * kotlin.math.sin(i / 4f), 1f)
                        encode += measureNanoTime { Png.bytes(l.rgba(), l.width, l.height) }
                    }
                }
            }
            repeat(26) { i ->
                endCard(r, 1080, 1920, i / 30.0, "Poletna vročica: zadnja epizoda pred počitnicami", "S05E08", "ogrodje.si", 1f, 788f).use {
                    encode += measureNanoTime { Png.bytes(it.rgba(), it.width, it.height) }
                }
            }
        }
        println("%-7s 200 captions, a headline, 54 sticker and 26 end card frames: %4d ms, of which PNG %4d ms".f(r.name, draw / 1_000_000, encode / 1_000_000))
    }
    println("Wrote ${dir.absolutePath}")
}

private fun samples(r: Renderer): List<Pair<String, Layer>> = listOf(
    "headline" to headline(r, "Kdo se zdaj sploh še uči programirati?", 72f, "Ana Novak", 800f),
    "caption-clean" to caption(r, "Čez šest žab že skačejo".split(" "), 2, CaptionStyle.CLEAN, 86f, 788f),
    "caption-bold" to caption(r, "Čez šest žab že skačejo".split(" "), 2, CaptionStyle.BOLD, 90f, 788f),
    "sticker" to r.layer(460, 300).also { l -> sticker(r, "Linux!", 60f).use { l.draw(it, 230f, 150f, 1f, -6f) } },
    "endcard" to endCard(r, 1080, 1920, 2.0, "Poletna vročica: zadnja epizoda pred počitnicami", "S05E08", "ogrodje.si", 1f, 788f),
)

/** The layer over a grey checker, to see its edges, outline and shade as they'd be over video */
fun onChecker(rgba: ByteArray, w: Int, h: Int): ByteArray {
    val out = ByteArray(rgba.size)
    for (y in 0 until h) for (x in 0 until w) {
        val o = (y * w + x) * 4
        val bg = if (((x / 24) + (y / 24)) % 2 == 0) 150 else 110
        val a = (rgba[o + 3].toInt() and 0xFF) / 255.0
        for (c in 0..2) out[o + c] = ((rgba[o + c].toInt() and 0xFF) * a + bg * (1 - a)).toInt().toByte()
        out[o + 3] = -1
    }
    return out
}
