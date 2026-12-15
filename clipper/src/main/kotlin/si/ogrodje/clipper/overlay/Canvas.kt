package si.ogrodje.clipper.overlay

/**
 * What the overlays are drawn with: the headline, captions, sticker and end card (Parts.kt) are drawn against this,
 * by Java2D (Java2D.kt), which phase 0 chose over Skia, the same parts drawn through Skiko (src/spike, README.md).
 * Each part is a transparent picture of its own, a [Layer], which ffmpeg lays over the video.
 */
interface Renderer {
    val name: String

    /** A transparent layer of this size */
    fun layer(width: Int, height: Int): Layer

    /** A picture (PNG, JPEG) as a layer of its own size */
    fun image(bytes: ByteArray): Layer

    /** One line of [text]'s box: its advance, and how far it reaches above and below its baseline */
    fun measure(text: String, face: Face, size: Float): TextBox
}

data class TextBox(val width: Float, val ascent: Float, val descent: Float) {
    val height get() = ascent + descent
}

interface Layer : AutoCloseable {
    val width: Int
    val height: Int

    /** One line, its advance's left at [x], on [baseline]; [stroke] px of [strokeColor] around each glyph, under it */
    fun text(text: String, face: Face, size: Float, x: Float, baseline: Float, color: Int, stroke: Float = 0f, strokeColor: Int = BLACK)

    fun roundRect(x: Float, y: Float, w: Float, h: Float, radius: Float, color: Int)

    /** [other] with its centre at ([cx], [cy]), scaled, turned clockwise by [degrees] and faded by [alpha] */
    fun draw(other: Layer, cx: Float, cy: Float, scale: Float = 1f, degrees: Float = 0f, alpha: Float = 1f)

    /** A copy of this, blurred as a Gaussian of [sigma] px would (Pillow's GaussianBlur(radius) is its sigma) */
    fun blurred(sigma: Float): Layer

    /** Its pixels: RGBA, alpha not premultiplied, a row after another */
    fun rgba(): ByteArray
}

/** The weights of Inter the overlays use, its Display cut, drawn for large sizes (resources/fonts, SIL OFL) */
enum class Face(val file: String) {
    BLACK("InterDisplay-Black.ttf"),
    EXTRABOLD("InterDisplay-ExtraBold.ttf"),
    BOLD("InterDisplay-Bold.ttf"),
    SEMIBOLD("InterDisplay-SemiBold.ttf");

    val bytes: ByteArray by lazy {
        requireNotNull(Face::class.java.getResourceAsStream("/fonts/$file")) { "No font $file" }.use { it.readBytes() }
    }
}

const val BLACK = 0xFF000000.toInt()
const val WHITE = 0xFFFFFFFF.toInt()

fun rgb(hex: String): Int = (0xFF000000 or hex.removePrefix("#").toLong(16)).toInt()

/** [color] with its alpha times [k] */
fun faded(color: Int, k: Double): Int {
    val a = ((color ushr 24) * k.coerceIn(0.0, 1.0)).toInt()
    return (a shl 24) or (color and 0xFFFFFF)
}

fun withAlpha(color: Int, alpha: Int): Int = (alpha.coerceIn(0, 255) shl 24) or (color and 0xFFFFFF)

