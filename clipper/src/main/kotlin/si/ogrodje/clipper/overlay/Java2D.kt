package si.ogrodje.clipper.overlay

import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextAttribute
import java.awt.geom.AffineTransform
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The overlays drawn with Java2D, the JDK's own: text laid out with kerning and ligatures (its HarfBuzz), drawn as
 * outlines, antialiased with fractional metrics, so a stroke and its fill line up; blur as three box blurs. The
 * spike's other renderer, kept for comparison and as a fallback without Skia's natives (`-Dclipper.renderer=java2d`).
 */
class Java2DRenderer : Renderer {
    override val name = "java2d"
    private val frc = FontRenderContext(null, true, true)
    private val fonts = ConcurrentHashMap<Pair<Face, Float>, Font>()

    private fun base(face: Face): Font = bases.getOrPut(face) { Font.createFont(Font.TRUETYPE_FONT, ByteArrayInputStream(face.bytes)) }

    internal fun font(face: Face, size: Float): Font = fonts.getOrPut(face to size) {
        base(face).deriveFont(mapOf(
            TextAttribute.SIZE to size,
            TextAttribute.KERNING to TextAttribute.KERNING_ON,
            TextAttribute.LIGATURES to TextAttribute.LIGATURES_ON,
        ))
    }

    internal fun glyphs(text: String, face: Face, size: Float) =
        font(face, size).layoutGlyphVector(frc, text.toCharArray(), 0, text.length, Font.LAYOUT_LEFT_TO_RIGHT)

    override fun measure(text: String, face: Face, size: Float): TextBox {
        val font = font(face, size)
        val metrics = font.getLineMetrics(text, frc)
        return TextBox(glyphs(text, face, size).logicalBounds.width.toFloat(), metrics.ascent, metrics.descent)
    }

    override fun layer(width: Int, height: Int): Layer = J2DLayer(this, BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE))

    override fun image(bytes: ByteArray): Layer {
        val read = requireNotNull(ImageIO.read(ByteArrayInputStream(bytes))) { "Not a picture" }
        val out = BufferedImage(read.width, read.height, BufferedImage.TYPE_INT_ARGB_PRE)
        out.createGraphics().apply { drawImage(read, 0, 0, null); dispose() }
        return J2DLayer(this, out)
    }

    private companion object {
        val bases = ConcurrentHashMap<Face, Font>()
    }
}

private class J2DLayer(private val r: Java2DRenderer, val image: BufferedImage) : Layer {
    override val width get() = image.width
    override val height get() = image.height

    private fun graphics(): Graphics2D = image.createGraphics().apply {
        changed()
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
        setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        setRenderingHint(RenderingHints.KEY_ALPHA_INTERPOLATION, RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY)
    }

    override fun text(text: String, face: Face, size: Float, x: Float, baseline: Float, color: Int, stroke: Float, strokeColor: Int) {
        if (text.isEmpty()) return
        val outline = r.glyphs(text, face, size).getOutline(x, baseline)
        val g = graphics()
        if (stroke > 0) {
            g.color = Color(strokeColor, true)
            g.stroke = BasicStroke(stroke * 2, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.draw(outline)
            g.fill(outline)
        }
        g.color = Color(color, true)
        g.fill(outline)
        g.dispose()
    }

    override fun roundRect(x: Float, y: Float, w: Float, h: Float, radius: Float, color: Int) {
        val g = graphics()
        g.color = Color(color, true)
        g.fill(RoundRectangle2D.Float(x, y, w, h, radius * 2, radius * 2))
        g.dispose()
    }

    override fun draw(other: Layer, cx: Float, cy: Float, scale: Float, degrees: Float, alpha: Float) {
        if (alpha <= 0f || scale <= 0f) return
        other as J2DLayer
        val g = graphics()
        g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha.coerceIn(0f, 1f))
        val t = AffineTransform()
        t.translate(cx.toDouble(), cy.toDouble())
        if (degrees != 0f) t.rotate(Math.toRadians(degrees.toDouble()))
        if (scale != 1f) t.scale(scale.toDouble(), scale.toDouble())
        // Java2D doesn't antialias a picture's own edges when it's turned or scaled, so a sticker's border would be
        // jagged where it meets its layer's edge: such a picture is drawn with a transparent margin, which takes them
        val image = if (degrees != 0f || scale != 1f) other.margined() else other.image
        t.translate(-image.width / 2.0, -image.height / 2.0)
        g.drawImage(image, t, null)
        g.dispose()
    }

    private var margined: BufferedImage? = null

    /** This layer with 2 px of transparency round it, kept until it's drawn on */
    fun margined(): BufferedImage = margined ?: BufferedImage(width + 4, height + 4, BufferedImage.TYPE_INT_ARGB_PRE).also {
        it.createGraphics().apply { drawImage(image, 2, 2, null); dispose() }
        margined = it
    }

    private fun changed() {
        margined = null
    }

    override fun blurred(sigma: Float): Layer {
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
        val src = (image.raster.dataBuffer as DataBufferInt).data
        val dst = (out.raster.dataBuffer as DataBufferInt).data
        src.copyInto(dst)
        boxBlur(dst, width, height, sigma)
        return J2DLayer(r, out)
    }

    override fun rgba(): ByteArray {
        val px = (image.raster.dataBuffer as DataBufferInt).data
        val out = ByteArray(px.size * 4)
        for (i in px.indices) {
            val p = px[i]
            val a = p ushr 24
            if (a == 0) continue
            val o = i * 4
            if (a == 255) {
                out[o] = (p shr 16).toByte(); out[o + 1] = (p shr 8).toByte(); out[o + 2] = p.toByte()
            } else {
                out[o] = ((((p shr 16) and 0xFF) * 255 + a / 2) / a).coerceAtMost(255).toByte()
                out[o + 1] = ((((p shr 8) and 0xFF) * 255 + a / 2) / a).coerceAtMost(255).toByte()
                out[o + 2] = (((p and 0xFF) * 255 + a / 2) / a).coerceAtMost(255).toByte()
            }
            out[o + 3] = a.toByte()
        }
        return out
    }

    override fun close() {}
}

/**
 * A Gaussian blur of [sigma] as three box blurs across and three down, on premultiplied ARGB in place (W3C's filter
 * effects and Pillow both do it so): time independent of the radius.
 */
internal fun boxBlur(px: IntArray, w: Int, h: Int, sigma: Float) {
    if (sigma < 0.5f) return
    val boxes = boxesFor(sigma, 3)
    val tmp = IntArray(px.size)
    for (b in boxes) {
        val r = (b - 1) / 2
        blurPass(px, tmp, w, h, r, horizontal = true)
        blurPass(tmp, px, w, h, r, horizontal = false)
    }
}

private fun boxesFor(sigma: Float, n: Int): IntArray {
    val ideal = sqrt(12.0 * sigma * sigma / n + 1)
    var wl = ideal.toInt()
    if (wl % 2 == 0) wl--
    val wu = wl + 2
    val m = ((12.0 * sigma * sigma - n * wl * wl - 4 * n * wl - 3 * n) / (-4 * wl - 4)).roundToInt()
    return IntArray(n) { if (it < m) wl else wu }
}

private fun blurPass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
    val lines = if (horizontal) h else w
    val len = if (horizontal) w else h
    val step = if (horizontal) 1 else w
    val div = 2 * r + 1
    for (line in 0 until lines) {
        val start = if (horizontal) line * w else line
        var a = 0; var rr = 0; var gg = 0; var bb = 0
        for (k in -r..r) {
            val p = src[start + k.coerceIn(0, len - 1) * step]
            a += p ushr 24; rr += (p shr 16) and 0xFF; gg += (p shr 8) and 0xFF; bb += p and 0xFF
        }
        for (i in 0 until len) {
            dst[start + i * step] = ((a / div) shl 24) or ((rr / div) shl 16) or ((gg / div) shl 8) or (bb / div)
            val out = src[start + (i - r).coerceIn(0, len - 1) * step]
            val inn = src[start + (i + r + 1).coerceIn(0, len - 1) * step]
            a += (inn ushr 24) - (out ushr 24)
            rr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
            gg += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
            bb += (inn and 0xFF) - (out and 0xFF)
        }
    }
}
