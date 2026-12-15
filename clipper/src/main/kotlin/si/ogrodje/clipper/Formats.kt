package si.ogrodje.clipper

/*
 * The formats a clip is rendered in and the styles it's drawn in. The vertical's layout and safe zones are
 * podcast-clipper's (brand.py, safezones.py; Frenk Dragar, MIT, see NOTICE); the square's are the clipper's own.
 */

/** A rectangle, px of the final frame: (x0, y0) its top left, (x1, y1) past its bottom right */
data class Box(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
    val width get() = x1 - x0
    val height get() = y1 - y0
    val cx get() = (x0 + x1) / 2
    val cy get() = (y0 + y1) / 2
    val area get() = width.coerceAtLeast(0.0) * height.coerceAtLeast(0.0)

    fun overlap(o: Box): Double =
        (minOf(x1, o.x1) - maxOf(x0, o.x0)).coerceAtLeast(0.0) * (minOf(y1, o.y1) - maxOf(y0, o.y0)).coerceAtLeast(0.0)

    fun scaled(k: Double) = Box(x0 * k, y0 * k, x1 * k, y1 * k)

    companion object {
        fun centred(cx: Double, cy: Double, w: Double, h: Double) = Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }
}

/** Where an app's own interface covers the frame: [what] it is, e.g. its top bar, and [box] */
data class Danger(val platform: String, val what: String, val box: Box)

/**
 * A format of the final clip: its size, where the face rests in it (fractions of the frame), where the captions go
 * (centred at [captionY], no wider than [captionWidth], [captionTop] the top of two lines), where the headline may go
 * ([safeTop] the highest), the [edge] round the frame nothing may go into on any app, and the apps' interface over it.
 */
enum class Format(
    val width: Int, val height: Int,
    val faceX: Double, val faceY: Double,
    val captionY: Double, val captionWidth: Double, val safeTop: Double,
    val edge: Box,
    val dangers: List<Danger>,
) {
    /**
     * 1080 x 1920, for Reels, Shorts, TikTok, LinkedIn and X: the captions clear of the apps' caption and username at
     * the bottom and narrow enough to stay off their like and comment rail (safezones.py's safe_width(1300, 1500))
     */
    VERTICAL(
        1080, 1920, 0.5, 0.36, captionY = 1400.0, captionWidth = 788.0, safeTop = 230.0,
        edge = Box(32.0, 110.0, 1080.0 - 32, 1920.0 - 90),
        dangers = listOf(
            // top bar, the bottom text block (username, caption, audio), the sides, and the action rail (from x, y)
            app("instagram", 1080, 1920, top = 220, bottom = 400, side = 40, railX = 950, railY = 1020),
            app("x", 1080, 1920, top = 190, bottom = 400, side = 40, railX = 960, railY = 1040),
            app("linkedin", 1080, 1920, top = 230, bottom = 390, side = 40, railX = 950, railY = 1020),
        ).flatten(),
    ),

    /**
     * 1080 x 1080, for the feeds: nothing of the apps' over the picture but the sound button in a corner and, on
     * LinkedIn and X, the player's bar along the bottom while it's touched. The face a little lower, as there's less
     * room above it.
     */
    SQUARE(
        1080, 1080, 0.5, 0.4, captionY = 840.0, captionWidth = 900.0, safeTop = 70.0,
        edge = Box(36.0, 36.0, 1080.0 - 36, 1080.0 - 36),
        dangers = listOf(
            Danger("instagram", "sound", Box(1080.0 - 130, 1080.0 - 130, 1080.0, 1080.0)),
            Danger("linkedin", "player", Box(0.0, 1080.0 - 110, 1080.0, 1080.0)),
            Danger("x", "player", Box(0.0, 1080.0 - 110, 1080.0, 1080.0)),
        ),
    );

    val box get() = Box(0.0, 0.0, width.toDouble(), height.toDouble())
    val aspect get() = width.toDouble() / height
    /** The top of the captions' two lines */
    val captionTop get() = captionY - 120

    companion object {
        fun of(name: String): Format = entries.firstOrNull { it.name == name.uppercase() }
            ?: throw ClipperRefused("No format $name: ${entries.joinToString(" or ")}")
    }
}

private fun app(name: String, w: Int, h: Int, top: Int, bottom: Int, side: Int, railX: Int, railY: Int) = listOf(
    Danger(name, "top bar", Box(0.0, 0.0, w.toDouble(), top.toDouble())),
    Danger(name, "caption and username", Box(0.0, (h - bottom).toDouble(), w.toDouble(), h.toDouble())),
    Danger(name, "edge", Box(0.0, 0.0, side.toDouble(), h.toDouble())),
    Danger(name, "edge", Box((w - side).toDouble(), 0.0, w.toDouble(), h.toDouble())),
    Danger(name, "action rail", Box(railX.toDouble(), railY.toDouble(), w.toDouble(), h.toDouble())),
)

/**
 * How a clip is drawn (podcast-clipper's templates chill.py and bold.py): its captions, how far the picture pushes in
 * over the clip, and whether it may have a sticker.
 */
enum class Style(
    val bold: Boolean,
    val captionSize: Float, val captionWords: Int, val captionChars: Int,
    val pushFrom: Double, val pushTo: Double,
) {
    /** A calm conversation: captions in white, the word being said in the accent, a slow push in */
    CHILL(false, 86f, 4, 22, 1.0, 1.08),
    /** Louder: captions in capitals, the word being said on the accent, a sticker, a little more push */
    BOLD(true, 90f, 3, 16, 1.02, 1.1);

    companion object {
        fun of(name: String): Style = entries.firstOrNull { it.name == name.uppercase() }
            ?: throw ClipperRefused("No style $name: ${entries.joinToString(" or ")}")
    }
}

/** The render's two qualities: a preview to look at, half the size at 15 frames a second, and the final */
enum class Quality(val scale: Double, val fps: Int) {
    PREVIEW(0.5, 15), FINAL(1.0, 30);

    companion object {
        fun of(name: String): Quality = entries.firstOrNull { it.name == name.uppercase() }
            ?: throw ClipperRefused("No quality $name: PREVIEW or FINAL")
    }
}
