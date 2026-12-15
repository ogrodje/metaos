package si.ogrodje.clipper

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Who's on screen and how the picture is cut: ported from podcast-clipper's video.py (track_edit, frames, crop; Frenk
 * Dragar, MIT, see NOTICE), but where it follows a face frame by frame, the clipper holds one crop for a whole shot,
 * which ffmpeg cuts out as it is, steady, and the push in over the clip is the only movement.
 */

/** Planning runs on a grid of this many frames a second, whatever the source's and the render's */
const val PLAN_FPS = 30
/** A shot shorter than this looks like a glitch: the shot before it holds instead (video.py's MIN_SHOT) */
const val MIN_SHOT = 0.35
/** A cutaway to someone who isn't talking, up to this long, holds the shot before it, which shows who is */
const val MAX_CUTAWAY_HOLD = 1.0
/** A wide shot is cut onto whoever talks when each part lasts at least this long (video.py's REFRAME_MIN) */
const val REFRAME_MIN = 1.5
/** A turn shorter than this, e.g. "ja", doesn't move the camera */
const val INTERJECTION = 0.8
/** A seat matched to a speaker with less confidence than this doesn't steer the camera (video.py's MIN_CONF) */
const val MIN_CONF = 0.2

/** Where a shot's crop sits in the source, px, even, and where the face lands in the format's frame */
data class Window(val x: Int, val y: Int, val w: Int, val h: Int, val face: Box)

/**
 * A shot of the clip: from [start] to [end], clip seconds, [speaker] the one it shows (a speaker label or a person),
 * how ([mode]: "on" them, "away" from them, as the angle has no seat of theirs, or "unknown"), the camera angle it is,
 * the face it's framed on (source px), and its crop in each format. [hold]: the shot doesn't play; the one before it
 * (or after it, for the first) holds its frame instead.
 */
data class Shot(
    val id: Int, val start: Double, val end: Double, val speaker: String?, val mode: String, val angle: String?,
    val face: Face, val found: Boolean, val windows: Map<Format, Window>, val hold: Hold? = null,
) {
    val duration get() = end - start
}

enum class Hold { PREVIOUS, NEXT }

/**
 * A stretch of the clip that plays one piece of the source in one shot: what ffmpeg trims out of the span and crops.
 * [before] and [after]: seconds of its first or last frame held, for a shot that doesn't play next to it.
 */
data class Segment(val piece: Int, val shot: Int, val sourceStart: Double, val sourceEnd: Double, val start: Double, val end: Double,
                   val before: Double = 0.0, val after: Double = 0.0) {
    val duration get() = end - start
}

class Plan(val edit: Edit, val words: List<Word>, val shots: List<Shot>, val segments: List<Segment>, val checks: List<ClipCheck>,
           val width: Int, val height: Int) {
    fun shotAt(t: Double): Shot = shots.firstOrNull { t < it.end } ?: shots.last()
}

/**
 * The plan of a clip: where its camera cuts are and where it cuts within a wide shot, who each shot shows, which of
 * the source's faces that is, and each shot's crop in each of [formats].
 */
fun plan(edit: Edit, words: List<Word>, spec: ClipSpec, angles: List<CameraAngle>, samples: Samples, probe: Probe, formats: List<Format>): Plan {
    val sw = probe.width.toDouble()
    val sh = probe.height.toDouble()
    val n = max(1, (edit.duration * PLAN_FPS).roundToInt())
    val checks = mutableListOf<ClipCheck>()

    // Each frame of the plan: its source time, its frame of the source, and whether a camera cut comes before it
    val source = DoubleArray(n) { edit.sourceTime((it + 0.5) / PLAN_FPS) }
    val frame = IntArray(n) { samples.frameAt(source[it]) }
    val camera = IntArray(n)
    // where the plan's frame i starts, clip seconds: on the grid, but a camera cut's exact, at its first frame, so no
    // frame of the next camera shows in the crop of the one before
    val startsAt = DoubleArray(n + 1) { if (it == n) edit.duration else it.toDouble() / PLAN_FPS }
    var shot = 0
    for (i in 1 until n) {
        val samePiece = edit.pieceAt((i + 0.5) / PLAN_FPS) == edit.pieceAt((i - 0.5) / PLAN_FPS)
        val a = frame[i - 1]; val b = frame[i]
        val cut = when {
            a < 0 || b < 0 || a == b -> null
            samePiece -> (a + 1..b).firstOrNull { dot(samples.prints[it], samples.prints[it - 1]) < SAME_SHOT }
            else -> b.takeIf { dot(samples.prints[a], samples.prints[b]) < SAME_SHOT }
        }
        if (cut != null) {
            shot++
            if (samePiece) edit.clipTime(samples.times[cut])?.let { startsAt[i] = it.coerceIn(startsAt[i - 1] + 1e-3, startsAt[i + 1] - 1e-3) }
        }
        camera[i] = shot
    }

    val focus = focusTimeline(spec, words, n)
    // Wide shots cut onto whoever talks, unless the spec keeps someone on screen
    val shots = if (spec.focus == null) reframe(camera, focus, samples, frame, angles) else camera

    val bounds = (listOf(0) + (1 until n).filter { shots[it] != shots[it - 1] } + listOf(n)).zipWithNext()
    val planned = mutableListOf<Shot>()
    var last: Face? = null
    for ((k, b) in bounds.withIndex()) {
        val (i0, i1) = b
        val idx = (i0 until i1)
        val prints = idx.step(5).mapNotNull { frame[it].takeIf { f -> f >= 0 }?.let { f -> samples.prints[f] } }
        val angle = classify(angles, prints)
        val votes = idx.mapNotNull { focus[it] }
        val who = votes.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        val seats = angle?.seats.orEmpty()
        val mine = seats.filter { who != null && it.matches(who) && (it.manual || (it.confidence ?: 1.0) >= MIN_CONF) }
        val target = mine.firstOrNull() ?: seats.maxByOrNull { it.w }
        val mode = when {
            mine.isNotEmpty() -> "on"
            target != null -> "away"
            else -> "unknown"
        }
        val seen = idx.mapNotNull { i -> samples.facesAt(source[i]) }
        val points = seen.mapNotNull { faces ->
            if (target != null) {
                val tx = (target.x + target.w / 2) * sw; val ty = (target.y + target.h / 2) * sh; val ts = target.w * sw
                faces.filter { abs(it.x - tx) < 0.8 * ts && abs(it.y - ty) < 0.8 * ts }.minByOrNull { abs(it.x - tx) + abs(it.y - ty) }
            } else faces.filter { it.y < sh * 0.5 }.maxByOrNull { it.size }
        }
        val face = when {
            points.isNotEmpty() -> Face(median(points.map { it.x }), median(points.map { it.y }), median(points.map { it.size }), 1.0)
            target != null -> Face((target.x + target.w / 2) * sw, (target.y + target.h / 2) * sh, target.w * sw, 0.0)
            else -> last ?: Face(sw * 0.5, sh * 0.3, sh * 0.2, 0.0)
        }
        if (points.isEmpty() && target == null && (i1 - i0) > PLAN_FPS) {
            checks += ClipCheck("NO FACE", "NOTE", i0.toDouble() / PLAN_FPS, "Nobody found in the shot at ${secs(i0)}: framed as the one before it")
        }
        last = face
        planned += Shot(k, startsAt[i0], startsAt[i1], who, mode, angle?.id, face, points.isNotEmpty(),
            formats.associateWith { window(face, it, sw, sh) })
    }
    if (angles.isEmpty()) checks += ClipCheck("NO CAMERAS", "NOTE", null, "The cameras weren't analysed: each shot is framed on its largest face")

    // Holds: a shot too short to read, and a short cutaway away from whoever is talking
    val held = planned.mapIndexed { k, s ->
        val hold = when {
            planned.size < 2 -> null
            s.duration < MIN_SHOT -> if (k > 0) Hold.PREVIOUS else Hold.NEXT
            k > 0 && s.mode == "away" && s.duration <= MAX_CUTAWAY_HOLD && planned[k - 1].mode == "on" -> Hold.PREVIOUS
            else -> null
        }
        s.copy(hold = hold)
    }.toMutableList()
    // The last two shots both too short: the second holds the first, which plays
    for (k in held.indices) if (held[k].hold == Hold.NEXT && held.getOrNull(k + 1)?.hold != null) held[k] = held[k].copy(hold = null)

    return Plan(edit, words, held, segments(edit, held), checks, probe.width, probe.height)
}

/** Each shot cut at the pieces' ends: what plays, and what's held over what doesn't */
private fun segments(edit: Edit, shots: List<Shot>): List<Segment> {
    val out = mutableListOf<Segment>()
    for (s in shots) {
        if (s.hold != null) continue
        edit.pieces.forEachIndexed { i, p ->
            val a = max(s.start, edit.offsets[i]); val b = min(s.end, edit.offsets[i] + p.duration)
            if (b - a > 1e-3) out += Segment(i, s.id, p.start + a - edit.offsets[i], p.start + b - edit.offsets[i], a, b)
        }
    }
    // A held shot's time goes to the frame next to it: the last of the segment before, or the first of the one after
    for (s in shots) {
        val hold = s.hold ?: continue
        if (hold == Hold.PREVIOUS) {
            val k = out.indexOfLast { it.end <= s.start + 1e-6 }
            if (k >= 0) out[k] = out[k].copy(after = out[k].after + s.duration)
        } else {
            val k = out.indexOfFirst { it.start >= s.end - 1e-6 }
            if (k >= 0) out[k] = out[k].copy(before = out[k].before + s.duration)
        }
    }
    return out
}

private fun Seat.matches(who: String) = speaker == who || personId == who

/**
 * Who to keep on screen at each frame of the plan (video.py's _focus_timeline): the spec's focus, else whoever is
 * talking (a `who` span's person or speaker, else the transcript's), the last one through a pause, and a turn shorter
 * than [INTERJECTION] going to the one around it.
 */
fun focusTimeline(spec: ClipSpec, words: List<Word>, n: Int): Array<String?> {
    spec.focus?.let { f -> return Array(n) { f } }
    val sp = arrayOfNulls<String>(n)
    for (w in words) for (i in (w.start * PLAN_FPS).toInt() until min(n, (w.end * PLAN_FPS).toInt() + 1)) if (w.speaker != null) sp[i] = w.speaker
    var cur = sp.firstOrNull { it != null }
    for (i in 0 until n) {
        cur = sp[i] ?: cur
        sp[i] = cur
    }
    val runs = mutableListOf<Triple<String?, Int, Int>>()
    var i = 0
    while (i < n) {
        var j = i
        while (j < n && sp[j] == sp[i]) j++
        runs += Triple(sp[i], i, j)
        i = j
    }
    val fixed = runs.mapIndexed { k, r ->
        if (r.third - r.second < INTERJECTION * PLAN_FPS && runs.size > 1) r.copy(first = if (k > 0) runs[k - 1].first else runs[k + 1].first) else r
    }
    val out = arrayOfNulls<String>(n)
    for (r in fixed) for (x in r.second until r.third) out[x] = r.first
    return out
}

/**
 * A wide shot (several seats) split where the talker changes, so a conversation cuts to whoever is talking rather than
 * staying on one seat (video.py's _reframe): a part too short to cut to stays with the one before it.
 */
private fun reframe(camera: IntArray, focus: Array<String?>, samples: Samples, frame: IntArray, angles: List<CameraAngle>): IntArray {
    val out = IntArray(camera.size)
    var id = -1
    var i = 0
    while (i < camera.size) {
        var j = i
        while (j < camera.size && camera[j] == camera[i]) j++
        val prints = (i until j step 5).mapNotNull { frame[it].takeIf { f -> f >= 0 }?.let { f -> samples.prints[f] } }
        val angle = classify(angles, prints)
        val cuts = mutableSetOf<Int>()
        if (angle != null && angle.seats.size > 1) {
            val merged = mutableListOf<IntArray>()
            var k = i
            while (k < j) {
                var m = k
                while (m < j && focus[m] == focus[k]) m++
                if (merged.isNotEmpty() && (m - k < REFRAME_MIN * PLAN_FPS || merged.last()[1] - merged.last()[0] < REFRAME_MIN * PLAN_FPS)) {
                    merged.last()[1] = m
                } else merged += intArrayOf(k, m)
                k = m
            }
            merged.drop(1).forEach { cuts += it[0] }
        }
        id++
        for (x in i until j) {
            if (x in cuts) id++
            out[x] = id
        }
        i = j
    }
    return out
}

/**
 * Where [face] lands in [format]'s frame (video.py's crop): at the format's face point, pushed in on a small face so
 * the person reads like a close-up, up to 1.8 x (2.4 x at most), never past the source's edges; even, for ffmpeg's
 * 4:2:0 crop.
 */
fun window(face: Face, format: Format, sw: Double, sh: Double): Window {
    var zoom = 1.0
    if (face.size > 0) zoom = min(1.8, max(1.0, 0.2 * sh / face.size)).coerceAtMost(2.4)
    var ch = sh / zoom
    var cw = ch * format.aspect
    if (cw > sw) {
        cw = sw
        ch = sw / format.aspect
    }
    val w = (cw / 2).toInt() * 2
    val h = (ch / 2).toInt() * 2
    val x = ((face.x - w * format.faceX).coerceIn(0.0, sw - w) / 2).toInt() * 2
    val y = ((face.y - h * format.faceY).coerceIn(0.0, sh - h) / 2).toInt() * 2
    val k = format.width.toDouble() / w
    val fx = (face.x - x) * k
    val fy = (face.y - y) * format.height.toDouble() / h
    val fs = face.size * k
    // the head, hair to chin (video.py's face_rect)
    return Window(x, y, w, h, Box(fx - fs * 0.75, fy - fs * 0.95, fx + fs * 0.75, fy + fs * 0.8))
}

fun median(xs: List<Double>): Double = xs.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

fun secs(frame: Int) = "%.1f s".f(frame.toDouble() / PLAN_FPS)
