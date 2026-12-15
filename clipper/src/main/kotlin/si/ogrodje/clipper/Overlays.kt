package si.ogrodje.clipper

import si.ogrodje.clipper.overlay.CaptionStyle
import si.ogrodje.clipper.overlay.HOOK_PAD
import si.ogrodje.clipper.overlay.Layer
import si.ogrodje.clipper.overlay.Png
import si.ogrodje.clipper.overlay.Renderer
import si.ogrodje.clipper.overlay.backOut
import si.ogrodje.clipper.overlay.caption
import si.ogrodje.clipper.overlay.easeInOut
import si.ogrodje.clipper.overlay.endCard
import si.ogrodje.clipper.overlay.headline
import si.ogrodje.clipper.overlay.sticker
import java.io.File
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * The overlays of one format: each drawn once for each state it's in (a caption a word, the sticker a frame while it
 * pops and wobbles), as transparent pictures of one size, which ffmpeg lays over the video from a list that says how
 * long each stays (the concat demuxer's). Placed as podcast-clipper's brand.py places them (Frenk Dragar, MIT; see
 * NOTICE): clear of the face, the apps' interface and each other.
 */

/** How long the headline stays, and fades out over (brand.py's) */
const val HEADLINE_UNTIL = 2.6
const val HEADLINE_OUT = 0.3
/** The headline's size and width where it's wide (brand.py's brand_hook) */
const val HEADLINE_SIZE = 72f
const val HEADLINE_WIDTH = 800f
/** The end card, after the clip */
const val END_CARD = 1.8
/** The sticker's life, its pop and its fade */
const val STICKER_FOR = 1.8
const val STICKER_POP = 0.25

/**
 * A layer for ffmpeg: [input], its arguments for ffmpeg's input (a concat list of pictures of [width] x [height] and
 * how long each stays, or a picture looped), laid at ([x], [y]) of the frame; [fadeOut]: from when and for how long it
 * fades out (ffmpeg's fade, on a looped picture).
 */
class OverlayLayer(val name: String, val input: List<String>, val x: Int, val y: Int, val width: Int, val height: Int,
                   val fadeOut: Pair<Double, Double>? = null) {
    companion object {
        fun list(name: String, list: File, x: Int, y: Int, width: Int, height: Int) =
            OverlayLayer(name, listOf("-f", "concat", "-safe", "0", "-i", list.absolutePath), x, y, width, height)
    }
}

/** Where an overlay was on screen, px of the final frame, and when, clip seconds: what the checks look at */
data class Placed(val what: String, val box: Box, val from: Double, val to: Double)

class Overlays(val layers: List<OverlayLayer>, val placed: List<Placed>, val duration: Double)

/** The push in at clip time [t]: from the style's first zoom to its last over the clip, eased, still over the end card */
fun push(style: Style, t: Double, duration: Double): Double =
    style.pushFrom + (style.pushTo - style.pushFrom) * easeInOut(min(1.0, t / max(duration, 0.1)))

/** The head's box at clip time [t] in [format]'s frame, the push in taken into account */
fun headAt(plan: Plan, format: Format, style: Style, t: Double): Box {
    val b = plan.shotAt(min(t, plan.edit.duration - 1e-3)).windows.getValue(format).face
    val z = push(style, t, plan.edit.duration)
    val cx = format.width * format.faceX
    val cy = format.height * format.faceY
    return Box(cx + (b.x0 - cx) * z, cy + (b.y0 - cy) * z, cx + (b.x1 - cx) * z, cy + (b.y1 - cy) * z)
}

/**
 * Draws a clip's overlays in [format] for [quality] into [dir]: the headline, the captions, the sticker and the end
 * card, as the spec asks.
 */
fun drawOverlays(
    r: Renderer, plan: Plan, spec: ClipSpec, style: Style, format: Format, quality: Quality, episode: EpisodeInfo,
    dir: File, work: Work?,
): Overlays {
    dir.mkdirs()
    val s = quality.scale
    val fps = quality.fps
    val W = (format.width * s).roundToInt()
    val H = (format.height * s).roundToInt()
    val clip = plan.edit.duration
    val total = clip + if (spec.endCard) END_CARD else 0.0
    val layers = mutableListOf<OverlayLayer>()
    val placed = mutableListOf<Placed>()
    fun grid(t: Double) = (t * fps).roundToInt().toDouble() / fps
    var n = 0
    fun png(layer: Layer, name: String): File = File(dir, "%s-%05d.png".f(name, n++)).also {
        it.writeBytes(Png.bytes(layer.rgba(), layer.width, layer.height))
    }

    // The headline, whole from the first frame, which is the clip's cover, until HEADLINE_UNTIL
    var captionsFrom = 0.0
    val text = spec.headline?.trim().orEmpty()
    if (text.isNotEmpty()) {
        val until = min(HEADLINE_UNTIL, clip * 0.6)
        val firstSpeaker = plan.words.firstOrNull()?.speaker
        val who = firstSpeaker?.let { episode.people[it] }
        val heads = (0..((until + HEADLINE_OUT) * 4).toInt()).map { headAt(plan, format, style, it / 4.0) }
        // Wide above the head, where it may be; lower down narrowed to keep off the apps' rail, in two lines if it can
        // (brand.py's intro)
        val railTop = format.dangers.filter { it.what == "action rail" }.minOfOrNull { it.box.y0 } ?: Double.MAX_VALUE
        val wide = headline(r, text, HEADLINE_SIZE, who, HEADLINE_WIDTH)
        val wideSlot = headlineSlot(format, heads, wide.height.toDouble())
        val isWide = wideSlot.y + (wide.height - 2 * HOOK_PAD) / 2.0 < railTop
        wide.close()
        val maxWidth = if (isWide) HEADLINE_WIDTH else (format.captionWidth - 170).toFloat()
        val size = if (isWide) HEADLINE_SIZE else fitHeadline(r, text, who, maxWidth)
        val slot = if (isWide) wideSlot else headline(r, text, size, who, maxWidth).use { headlineSlot(format, heads, it.height.toDouble()) }
        // wrapped once, at its full size, so it keeps its lines however small it's drawn
        val lines = si.ogrodje.clipper.overlay.balanced(r, text, si.ogrodje.clipper.overlay.Face.EXTRABOLD, size, maxWidth).joinToString("\n")
        val layer = headline(r, lines, (size * slot.scale * s).toFloat(), who, Float.MAX_VALUE)
        val file = png(layer, "headline")
        val x = (W / 2.0 - layer.width / 2.0).roundToInt()
        val y = (slot.y * s - layer.height / 2.0).roundToInt()
        val input = listOf("-loop", "1", "-framerate", "$fps", "-t", "%.3f".f(until + HEADLINE_OUT), "-i", file.absolutePath)
        layers += OverlayLayer("headline", input, x, y, layer.width, layer.height, until to HEADLINE_OUT)
        val pad = HOOK_PAD * slot.scale
        placed += Placed("headline", Box(x / s + pad, y / s + pad, (x + layer.width) / s - pad, (y + layer.height) / s - pad), 0.0, until)
        layer.close()
        if (slot.overCaptions) captionsFrom = until + HEADLINE_OUT
    }
    work?.check()

    // The captions, a state a word, in a band of their own round the format's caption line
    val chunks = chunks(plan.words.filter { it.end > captionsFrom }, style.captionWords, style.captionChars)
    if (chunks.isNotEmpty()) {
        val size = (style.captionSize * s).toFloat()
        val bandW = W
        val bandH = (style.captionSize * 3.2 * s).roundToInt()
        val bandY = (format.captionY * s - bandH / 2.0).roundToInt()
        val entries = mutableListOf<Pair<File, Double>>()
        val blank = png(r.layer(bandW, bandH), "blank")
        var at = 0.0
        val bold = if (style.bold) CaptionStyle.BOLD else CaptionStyle.CLEAN
        for (c in chunks) {
            val shown = c.words.map { cleanWord(it.text) }
            for ((k, w) in c.words.withIndex()) {
                val from = max(at, grid(max(if (k == 0) c.start else w.start, captionsFrom)))
                val to = grid(min(if (k == c.words.lastIndex) c.end else c.words[k + 1].start, clip))
                if (to <= from) continue
                if (from > at) entries += blank to (from - at)
                val drawn = caption(r, shown, k, bold, size, (format.captionWidth * s).toFloat())
                val band = r.layer(bandW, bandH)
                band.draw(drawn, bandW / 2f, bandH / 2f)
                entries += png(band, "caption") to (to - from)
                val box = Box.centred(format.width / 2.0, format.captionY, drawn.width / s, drawn.height / s)
                placed += Placed("captions", box, from, to)
                drawn.close(); band.close()
                at = to
                work?.check()
            }
        }
        if (at < total) entries += blank to (total - at)
        layers += OverlayLayer.list("captions", concat(dir, "captions", entries), 0, bandY, bandW, bandH)
    }

    // The sticker (BOLD's), popping in beside the face when its word is said, else at 45% of the clip
    val st = spec.sticker?.takeIf { style.bold && it.text.isNotBlank() }
    if (st != null && clip > 2.0) {
        val said = st.word?.let { word -> plan.words.firstOrNull { sameWord(it.text, word) }?.start }
        val from = grid(min(said ?: (clip * 0.45), clip - STICKER_FOR).coerceAtLeast(0.0))
        val sticker = sticker(r, st.text, (60 * s).toFloat())
        val side = (ceil(maxOf(sticker.width, sticker.height) * 1.25) / 2).toInt() * 2
        val head = headAt(plan, format, style, from + STICKER_POP)
        // by its own size, as brand.py's beside_face, give or take its turn: its layer's room for that would leave it
        // no side of a close-up
        val (cx, cy) = besideFace(format, head, 1.05 * sticker.width / s, 1.05 * sticker.height / s)
        val x = (cx * s - side / 2.0).roundToInt()
        val y = (cy * s - side / 2.0).roundToInt()
        val entries = mutableListOf<Pair<File, Double>>()
        val frames = (STICKER_FOR * fps).roundToInt()
        if (from > 0) entries += png(r.layer(side, side), "blank") to from
        for (i in 0 until frames) {
            val dt = i.toDouble() / fps
            val pop = if (dt < STICKER_POP) 0.6 + 0.4 * backOut(dt / STICKER_POP) else 1.0
            val turn = -6 + 4 * sin(2 * PI * 1.3 * dt)
            val alpha = min(1.0, (STICKER_FOR - dt) / 0.25)
            r.layer(side, side).use { l ->
                l.draw(sticker, side / 2f, side / 2f, pop.toFloat(), turn.toFloat(), alpha.toFloat())
                entries += png(l, "sticker") to 1.0 / fps
            }
        }
        entries += png(r.layer(side, side), "blank") to max(1.0 / fps, total - from - STICKER_FOR)
        layers += OverlayLayer.list("sticker", concat(dir, "sticker", entries), x, y, side, side)
        placed += Placed("sticker", Box.centred(cx, cy, sticker.width / s, sticker.height / s), from, from + STICKER_FOR)
        sticker.close()
    }
    work?.check()

    // The end card, over the clip's last frame: it comes in over 0.9 s, then stays
    if (spec.endCard) {
        val entries = mutableListOf<Pair<File, Double>>()
        entries += png(r.layer(W, H), "blank") to clip
        val coming = (0.9 * fps).roundToInt()
        for (i in 0..coming) {
            endCard(r, W, H, i.toDouble() / fps, episode.title, episode.code, END_LINE, s.toFloat(), (format.captionWidth * s).toFloat()).use {
                entries += png(it, "end") to if (i < coming) 1.0 / fps else END_CARD - 0.9
            }
            work?.check()
        }
        layers += OverlayLayer.list("end", concat(dir, "end", entries), 0, 0, W, H)
    }
    return Overlays(layers, placed, total)
}

/** Where the whole episode is, under the end card's title: the same in every language */
const val END_LINE = "ogrodje.si"

/** The largest size, 72 down to 48, at which the headline fits two lines (brand.py's _narrow_size) */
private fun fitHeadline(r: Renderer, text: String, who: String?, maxWidth: Float): Float {
    for (size in HEADLINE_SIZE.toInt() downTo 48 step 2) {
        val lines = si.ogrodje.clipper.overlay.wrap(r, text, si.ogrodje.clipper.overlay.Face.EXTRABOLD, size.toFloat(), maxWidth)
        if (lines.size <= 2) return size.toFloat()
    }
    return 48f
}

/** Where the headline goes and how large: [y] its centre, [scale] of its size; [overCaptions]: the captions wait */
data class Slot(val y: Double, val scale: Double, val overCaptions: Boolean)

/**
 * The headline's one place while it's up (brand.py's _hook_slot), from the head's boxes meanwhile: just above the
 * captions, under the chin, where the eye already is, if it fits there without shrinking much; else above the head;
 * else over the chest, in the captions' place, which then wait until it's gone.
 */
fun headlineSlot(format: Format, heads: List<Box>, height: Double): Slot {
    val vis = height - 2 * HOOK_PAD + 40
    val top = heads.minOf { it.y0 }
    val bottom = heads.maxOf { it.y1 }
    val headTop = top + 0.12 * heads.map { it.height }.average()
    val above = headTop - format.safeTop - 16
    val below = format.captionTop - bottom - 24
    return when {
        below >= 0.8 * vis -> min(1.0, below / vis).let { Slot(format.captionTop - 24 - vis * it / 2, it, false) }
        above >= 0.6 * vis -> min(1.0, above / vis).let { Slot(format.safeTop + 6 + vis * it / 2, it, false) }
        else -> Slot(format.captionY, 0.92, true)
    }
}

/**
 * The centre of something [w] x [h] next to the head (brand.py's beside_face): beside it on the side with more room,
 * else above it, else under the chin, above the captions; off the apps' rail.
 */
fun besideFace(format: Format, head: Box, w: Double, h: Double): Pair<Double, Double> {
    val fs = head.width / 1.5
    val fx = head.cx
    val fy = head.y0 + 0.95 * fs
    val left = 56.0
    val right = (format.dangers.filter { it.what == "action rail" }.minOfOrNull { it.box.x0 } ?: (format.width - 40.0)) - 16
    val roomR = right - (fx + fs * 0.9)
    val roomL = (fx - fs * 0.9) - left
    val above = fy - fs * 1.1 - h / 2
    return when {
        max(roomR, roomL) >= w -> (if (roomR >= roomL) fx + fs * 0.9 + w / 2 + 8 else fx - fs * 0.9 - w / 2 - 8) to fy
        above >= format.safeTop + h / 2 + 16 -> format.width / 2.0 to above
        else -> format.width / 2.0 to min(fy + fs * 1.05 + h / 2, format.captionTop - h / 2 - 16)
    }
}

private fun sameWord(a: String, b: String) = norm(a) == norm(b)
private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

/**
 * A concat list (ffconcat) of [entries], each picture for its seconds; the last is named twice, as the demuxer takes
 * the last one's duration only from an entry after it.
 */
private fun concat(dir: File, name: String, entries: List<Pair<File, Double>>): File {
    val f = File(dir, "$name.ffconcat")
    f.bufferedWriter().use { out ->
        out.write("ffconcat version 1.0\n")
        for ((file, d) in entries) out.write("file '${file.name}'\nduration %.6f\n".f(d))
        entries.lastOrNull()?.let { out.write("file '${it.first.name}'\n") }
    }
    return f
}
