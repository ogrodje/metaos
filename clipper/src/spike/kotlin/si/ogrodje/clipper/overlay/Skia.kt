package si.ogrodje.clipper.overlay

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.CubicResampler
import org.jetbrains.skia.Data
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.FontHinting
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.PaintStrokeJoin
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.TextLine
import org.jetbrains.skia.Typeface
import java.util.concurrent.ConcurrentHashMap

/**
 * The overlays drawn with Skia, Chrome's and Compose's 2D library, through JetBrains' Skiko: text shaped by HarfBuzz
 * (kerning, ligatures), placed at subpixel positions and antialiased without hinting, as large text wants; a real
 * Gaussian blur; and pictures resampled bicubically. Phase 0's other renderer, which Java2D won (README.md): as
 * good, but its shaping takes milliseconds a line, and its natives need libGL and libX11, which distroless hasn't got.
 *
 * Skiko unpacks its native library to `skiko.data.path`, `~/.skiko` unless set.
 */
class SkiaRenderer : Renderer {
    override val name = "skia"
    private val fonts = ConcurrentHashMap<Pair<Face, Float>, Font>()

    internal fun font(face: Face, size: Float): Font = fonts.getOrPut(face to size) {
        Font(typeface(face), size).apply {
            edging = FontEdging.ANTI_ALIAS
            isSubpixel = true
            hinting = FontHinting.NONE
        }
    }

    internal fun line(text: String, face: Face, size: Float): TextLine = TextLine.make(text, font(face, size))

    override fun measure(text: String, face: Face, size: Float): TextBox {
        val font = font(face, size)
        val metrics = font.metrics
        return TextBox(if (text.isEmpty()) 0f else line(text, face, size).width, -metrics.ascent, metrics.descent)
    }

    override fun layer(width: Int, height: Int): Layer = SkiaLayer(this, Surface.makeRasterN32Premul(width, height))

    override fun image(bytes: ByteArray): Layer {
        val image = Image.makeFromEncoded(bytes)
        val layer = SkiaLayer(this, Surface.makeRasterN32Premul(image.width, image.height))
        layer.surface.canvas.drawImage(image, 0f, 0f)
        image.close()
        return layer
    }

    private companion object {
        val typefaces = ConcurrentHashMap<Face, Typeface>()

        fun typeface(face: Face): Typeface = typefaces.getOrPut(face) {
            requireNotNull(FontMgr.default.makeFromData(Data.makeFromBytes(face.bytes))) { "Skia can't read ${face.file}" }
        }
    }
}

private class SkiaLayer(private val r: SkiaRenderer, val surface: Surface) : Layer {
    override val width get() = surface.width
    override val height get() = surface.height

    override fun text(text: String, face: Face, size: Float, x: Float, baseline: Float, color: Int, stroke: Float, strokeColor: Int) {
        if (text.isEmpty()) return
        val line = r.line(text, face, size)
        if (stroke > 0) {
            Paint().use { p ->
                p.isAntiAlias = true
                p.color = strokeColor
                p.mode = PaintMode.STROKE_AND_FILL
                p.strokeWidth = stroke * 2
                p.strokeJoin = PaintStrokeJoin.ROUND
                surface.canvas.drawTextLine(line, x, baseline, p)
            }
        }
        Paint().use { p ->
            p.isAntiAlias = true
            p.color = color
            surface.canvas.drawTextLine(line, x, baseline, p)
        }
    }

    override fun roundRect(x: Float, y: Float, w: Float, h: Float, radius: Float, color: Int) {
        Paint().use { p ->
            p.isAntiAlias = true
            p.color = color
            surface.canvas.drawRRect(RRect.makeXYWH(x, y, w, h, radius), p)
        }
    }

    override fun draw(other: Layer, cx: Float, cy: Float, scale: Float, degrees: Float, alpha: Float) {
        if (alpha <= 0f || scale <= 0f) return
        other as SkiaLayer
        val image = other.surface.makeImageSnapshot()
        val canvas = surface.canvas
        canvas.save()
        canvas.translate(cx, cy)
        if (degrees != 0f) canvas.rotate(degrees)
        if (scale != 1f) canvas.scale(scale, scale)
        Paint().use { p ->
            p.isAntiAlias = true
            p.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
            canvas.drawImageRect(image, org.jetbrains.skia.Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                org.jetbrains.skia.Rect.makeXYWH(-other.width / 2f, -other.height / 2f, other.width.toFloat(), other.height.toFloat()),
                CubicResampler(1 / 3f, 1 / 3f), p, true)
        }
        canvas.restore()
        image.close()
    }

    override fun blurred(sigma: Float): Layer {
        val out = SkiaLayer(r, Surface.makeRasterN32Premul(width, height))
        val image = surface.makeImageSnapshot()
        Paint().use { p ->
            p.imageFilter = ImageFilter.makeBlur(sigma, sigma, FilterTileMode.DECAL)
            out.surface.canvas.drawImage(image, 0f, 0f, p)
        }
        image.close()
        return out
    }

    override fun rgba(): ByteArray {
        val bitmap = Bitmap()
        bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL))
        surface.readPixels(bitmap, 0, 0)
        val bytes = requireNotNull(bitmap.readPixels()) { "Skia gave no pixels" }
        bitmap.close()
        return bytes
    }

    override fun close() = surface.close()
}
