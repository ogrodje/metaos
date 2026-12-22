package si.ogrodje.clipper.overlay

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/*
 * The parts a clip's overlays are made of, ported from podcast-clipper's brand.py and fx.py (Frenk Dragar, MIT; see
 * NOTICE): the headline with its accent bar, the captions (the spoken word in the accent, or caps with it on a plate),
 * the sticker and the end card, in Ogrodje's look: Iosevka, the logo's pink (DESIGN.md's accent), white text with a
 * black outline over the video. Each is drawn into a layer of its own size; Overlays.kt places them.
 */

/** Ogrodje's look on a clip: DESIGN.md's accent, and the logo for the end card */
object Theme {
    val accent = rgb("#EC4870")
    /** Text on the accent: white, as the accent is dark enough (theme.py's readable_on) */
    val onAccent = WHITE
    val text = WHITE
    /** The end card's scrim, theme.py's ink */
    val ink = rgb("#0C0C0C")
    val muted = rgb("#DCDCDC")
    val logo: ByteArray by lazy {
        requireNotNull(Theme::class.java.getResourceAsStream("/brand/ogrodje.png")) { "No logo" }.use { it.readBytes() }
    }
}

// Easing, as draw.py's: x is 0..1 progress, clamped
fun clamp01(x: Double) = x.coerceIn(0.0, 1.0)
fun easeOut(x: Double) = 1 - (1 - clamp01(x)).pow(3)
fun easeInOut(x: Double) = clamp01(x).let { 3 * it * it - 2 * it * it * it }
fun backOut(x: Double, s: Double = 1.9): Double = (clamp01(x) - 1).let { it * it * ((s + 1) * it + s) + 1 }

/** [text] in lines no wider than [maxWidth], broken at spaces; '\n' breaks too */
fun wrap(r: Renderer, text: String, face: Face, size: Float, maxWidth: Float, stroke: Float = 0f): List<String> =
    text.split("\n").flatMap { para ->
        val lines = mutableListOf<String>()
        var line = ""
        for (word in para.split(" ").filter { it.isNotEmpty() }) {
            val candidate = if (line.isEmpty()) word else "$line $word"
            if (line.isNotEmpty() && r.measure(candidate, face, size).width + 2 * stroke > maxWidth) {
                lines += line
                line = word
            } else line = candidate
        }
        if (line.isNotEmpty() || lines.isEmpty()) lines += line
        lines
    }

/** [wrap] into as few lines, but as even as they go: the narrowest width that needs no more, so no word is left alone */
fun balanced(r: Renderer, text: String, face: Face, size: Float, maxWidth: Float): List<String> {
    val lines = wrap(r, text, face, size, maxWidth)
    if (lines.size < 2) return lines
    var lo = maxWidth / lines.size
    var hi = maxWidth
    while (hi - lo > 2) {
        val mid = (lo + hi) / 2
        if (wrap(r, text, face, size, mid).size <= lines.size) hi = mid else lo = mid
    }
    return wrap(r, text, face, size, hi)
}

enum class Align { LEFT, CENTER }

/** Lines of text as one layer: a line every [leading] x size, each as tall as the font's ascent and descent */
fun textBlock(
    r: Renderer, text: String, face: Face, size: Float, color: Int, maxWidth: Float, align: Align = Align.CENTER,
    leading: Float = 1.05f, stroke: Float = 0f,
): Layer {
    val lines = wrap(r, text, face, size, maxWidth, stroke)
    val boxes = lines.map { r.measure(it, face, size) }
    val lh = size * leading
    val w = (boxes.maxOf { it.width } + 2 * stroke + 2).roundToInt().coerceAtLeast(1)
    val h = (lh * (lines.size - 1) + boxes[0].height + 2 * stroke).roundToInt().coerceAtLeast(1)
    val out = r.layer(w, h)
    lines.forEachIndexed { i, line ->
        val x = if (align == Align.LEFT) stroke + 1 else (w - boxes[i].width) / 2
        out.text(line, face, size, x, stroke + boxes[i].ascent + i * lh, color, stroke)
    }
    return out
}

/** One line of text, as tight as its box and its outline */
fun textLine(r: Renderer, text: String, face: Face, size: Float, color: Int, stroke: Float = 0f): Layer {
    val box = r.measure(text, face, size)
    val out = r.layer((box.width + 2 * stroke + 2).roundToInt().coerceAtLeast(1), (box.height + 2 * stroke).roundToInt().coerceAtLeast(1))
    out.text(text, face, size, stroke + 1, stroke + box.ascent, color, stroke)
    return out
}

/** The accent bar: a short vertical rule that marks a headline (style.py's bar) */
fun bar(r: Renderer, height: Float, width: Float): Layer =
    r.layer(width.roundToInt().coerceAtLeast(1), height.roundToInt().coerceAtLeast(1)).apply {
        roundRect(0f, 0f, width, height, width / 2, Theme.accent)
    }

/** The transparent margin round a headline, room for its soft shade (brand.py's HOOK_PAD) */
const val HOOK_PAD = 40

/**
 * The opening headline (brand.py's brand_hook): the accent bar on the left, the headline beside it, who's speaking
 * under it in the accent, on a soft dark shade. [k] (0..1) animates the way in: the bar grows, then the text comes
 * into focus; a clip's first frame is its cover, so it shows whole from the start.
 */
fun headline(r: Renderer, text: String, size: Float, who: String?, maxWidth: Float, k: Double = 1.0, shade: Double = 0.45): Layer {
    val parts = buildList {
        add(textBlock(r, text, Face.EXTRABOLD, size, Theme.text, maxWidth, Align.LEFT, leading = 1.12f))
        if (!who.isNullOrBlank()) add(textLine(r, who, Face.BOLD, size * 0.5f, Theme.accent))
    }
    val gap = size * 0.24f
    val iw = parts.maxOf { it.width }
    val ih = parts.sumOf { it.height } + gap * (parts.size - 1)
    val bh = ih + size * 0.3f
    val barW = max(6f, size * 0.11f)
    val pad = size * 0.4f
    val w = barW + pad + iw
    val p = HOOK_PAD.toFloat()
    val out = r.layer((w + 2 * p).roundToInt(), (bh + 2 * p).roundToInt())
    if (shade > 0) {
        r.layer(out.width, out.height).use { s ->
            s.roundRect(p - 24, p - 16, w + 48, bh + 32, 40f, faded(BLACK, shade * easeOut(min(1.0, k / 0.4))))
            s.blurred(28f).use { out.draw(it, out.width / 2f, out.height / 2f) }
        }
    }
    val grow = easeOut(clamp01(k / 0.35))
    // the bar grows from its middle
    if (grow > 0) {
        out.roundRect(p, p + bh * (1 - grow.toFloat()) / 2, barW, (bh * grow).toFloat().coerceAtLeast(1f), barW / 2, Theme.accent)
    }
    if (k > 0.25) {
        val body = r.layer(iw, ih.roundToInt())
        var y = 0f
        for (part in parts) {
            body.draw(part, part.width / 2f, y + part.height / 2f)
            y += part.height + gap
        }
        val e = clamp01((k - 0.25) / 0.75)
        fadeIn(r, body, e).use { out.draw(it, p + barW + pad + iw / 2f, p + bh / 2) }
        body.close()
    }
    parts.forEach { it.close() }
    return out
}

/** The way in for any element (style.py's fade_in): it comes into focus and fades up as [k] goes 0 -> 1 */
fun fadeIn(r: Renderer, layer: Layer, k: Double): Layer {
    val e = easeOut(k)
    if (e >= 0.999) return layer.blurred(0f)
    val blurred = layer.blurred((10 * (1 - e)).toFloat())
    val out = r.layer(layer.width, layer.height)
    out.draw(blurred, layer.width / 2f, layer.height / 2f, alpha = e.toFloat())
    blurred.close()
    return out
}

enum class CaptionStyle { CLEAN, BOLD }

/**
 * One caption chunk with its spoken word marked (brand.py's _caption_img): CLEAN in white with a black outline, the
 * spoken word in the accent; BOLD in caps, the spoken word on an accent plate. Lines no wider than [maxWidth], centred.
 */
fun caption(r: Renderer, words: List<String>, active: Int, style: CaptionStyle, size: Float, maxWidth: Float): Layer {
    val bold = style == CaptionStyle.BOLD
    val stroke = size * 8f / 86f
    val pieces = words.mapIndexed { i, w ->
        val text = if (bold) w.uppercase() else w
        when {
            bold && i == active -> {
                val t = textLine(r, text, Face.BLACK, size, Theme.onAccent)
                val px = size * 0.18f
                val py = size * 0.06f
                r.layer((t.width + 2 * px).roundToInt(), (t.height + 2 * py).roundToInt()).apply {
                    roundRect(0f, 0f, width.toFloat(), height.toFloat(), size * 0.16f, Theme.accent)
                    draw(t, width / 2f, height / 2f)
                    t.close()
                }
            }
            else -> textLine(r, text, Face.BLACK, size, if (!bold && i == active) Theme.accent else Theme.text, stroke)
        }
    }
    val space = size * (if (bold) 0.22f else 0.28f)
    val lines = mutableListOf<MutableList<Layer>>()
    var width = 0f
    for (p in pieces) {
        if (lines.isNotEmpty() && lines.last().isNotEmpty() && width + space + p.width > maxWidth) {
            lines += mutableListOf<Layer>()
            width = 0f
        }
        if (lines.isEmpty()) lines += mutableListOf<Layer>()
        width += (if (lines.last().isEmpty()) 0f else space) + p.width
        lines.last() += p
    }
    val lh = size * (if (bold) 1.22f else 1.08f)
    val widths = lines.map { l -> l.sumOf { it.width } + space * (l.size - 1) }
    val out = r.layer(widths.max().roundToInt().coerceAtLeast(1), (lh * lines.size + size * 0.4f).roundToInt())
    lines.forEachIndexed { li, line ->
        var x = (out.width - widths[li]) / 2
        for (p in line) {
            out.draw(p, x + p.width / 2f, li * lh + lh / 2 + size * 0.2f)
            x += p.width + space
        }
    }
    pieces.forEach { it.close() }
    return out
}

/**
 * A sticker (fx.py's sticker): a word or two in caps on an accent plate, with a white border and a hard drop shadow.
 * Turned and popped in where it's placed.
 */
fun sticker(r: Renderer, text: String, size: Float): Layer {
    textLine(r, text.uppercase(), Face.BLACK, size, Theme.onAccent).use { t ->
        val px = size * 0.45f
        val py = size * 0.22f
        val b = max(5f, size / 9)
        val w = t.width + 2 * px + 2 * b
        val h = t.height + 2 * py + 2 * b
        val out = r.layer((w + 14).roundToInt(), (h + 14).roundToInt())
        out.roundRect(14f, 14f, w, h, 12f, withAlpha(BLACK, 200))
        out.roundRect(0f, 0f, w, h, 12f, WHITE)
        out.roundRect(b, b, w - 2 * b, h - 2 * b, 8f, Theme.accent)
        out.draw(t, w / 2, h / 2)
        return out
    }
}

/**
 * The end card over the clip's last frame (brand.py's end_card), [t] seconds into it: a dark scrim, the logo, the
 * episode's title ("Guest:" on its own line), its code in the accent, and where the whole episode is.
 */
fun endCard(r: Renderer, width: Int, height: Int, t: Double, title: String?, code: String?, line: String?, scale: Float, textWidth: Float): Layer {
    val out = r.layer(width, height)
    val a = easeOut(t / 0.3)
    out.roundRect(0f, 0f, width.toFloat(), height.toFloat(), 0f, faded(withAlpha(Theme.ink, 238), a))
    var y = height * (if (height > width) 0.40f else 0.34f)
    r.image(Theme.logo).use { logo ->
        val k = min(1f, min(560f * scale / logo.width, 300f * scale / logo.height))
        val lw = logo.width * k
        val lh = logo.height * k
        r.layer(lw.roundToInt(), lh.roundToInt()).use { small ->
            small.draw(logo, lw / 2, lh / 2, k)
            fadeIn(r, small, clamp01((t - 0.05) / 0.45)).use { out.draw(it, width / 2f, y, alpha = a.toFloat()) }
        }
        y += lh / 2 + 70 * scale
    }
    if (!title.isNullOrBlank()) {
        val text = title.replace(EMOJI, "").trim().replaceFirst(": ", ":\n")
        textBlock(r, text, Face.EXTRABOLD, 56 * scale, Theme.text, textWidth, Align.CENTER, leading = 1.12f).use {
            out.draw(it, width / 2f, y + it.height / 2f, alpha = easeOut((t - 0.35) / 0.3).toFloat())
            y += it.height + 24 * scale
        }
    }
    if (!code.isNullOrBlank()) {
        textLine(r, code, Face.BOLD, 44 * scale, Theme.accent).use {
            out.draw(it, width / 2f, y + 26 * scale, alpha = easeOut((t - 0.45) / 0.3).toFloat())
            y += 76 * scale
        }
    }
    if (!line.isNullOrBlank()) {
        textLine(r, line, Face.SEMIBOLD, 42 * scale, Theme.muted).use {
            out.draw(it, width / 2f, y + 26 * scale, alpha = easeOut((t - 0.55) / 0.3).toFloat())
        }
    }
    return out
}

private val EMOJI = Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{FE0F}]")
