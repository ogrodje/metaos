package si.ogrodje.clipper

import kotlin.math.abs
import kotlin.math.max

/*
 * What a render checks of itself, per format, as podcast-clipper's qa.py and safezones.py did (Frenk Dragar, MIT; see
 * NOTICE): an ISSUE is wrong and worth fixing before it goes out; a NOTE is worth a look.
 */

/** Of a head, more than this under an overlay is covering it */
private const val COVERS = 0.15
/** Into the band round the screen's edge, more than this many px of an overlay is wrong on every app (safezones.py) */
private const val EDGE_PX = 400.0
/** Under an app's top or bottom bar, more than this share of an overlay is a note; the captions may sit lower */
private const val UNDER_UI = 0.12
private const val CAPTIONS_UNDER_UI = 0.45
/** A picture held longer than this while someone talks looks frozen (qa.py's FROZEN) */
private const val FROZEN = 1.3
/** A crop enlarged more than this to fill the format looks soft in a final */
private const val ENLARGED = 2.5

fun checks(plan: Plan, format: Format, style: Style, overlays: Overlays): List<ClipCheck> {
    val out = mutableListOf<ClipCheck>()
    val clip = plan.edit.duration
    fun at(t: Double) = "%.1f s".f(t)

    for (p in overlays.placed) {
        // Covering the face, looked at four times a second while it's up
        var t = p.from
        while (t < p.to && t < clip) {
            val head = headAt(plan, format, style, t)
            if (p.box.overlap(head) > COVERS * head.area) {
                out += ClipCheck("COVERS FACE", "ISSUE", t, "The ${p.what} cover the face at ${at(t)}".fixVerb(p.what))
                break
            }
            t += 0.25
        }
        // Over the edge of the screen, where every app has its notch, corners and home bar
        val inside = p.box.overlap(format.edge)
        if (p.box.area - inside > EDGE_PX) {
            out += ClipCheck("AT EDGE", "ISSUE", p.from, "The ${p.what} reach the screen's edge at ${at(p.from)}".fixVerb(p.what))
        }
        // Under an app's own interface
        val frac = if (p.what == "captions") CAPTIONS_UNDER_UI else UNDER_UI
        val under = format.dangers.filter { d ->
            val ix = p.box.overlap(d.box)
            ix > 1500 && (ix > frac * p.box.area || d.what in setOf("action rail", "edge"))
        }.map { it.platform }.distinct()
        if (under.isNotEmpty()) {
            out += ClipCheck("UNDER APP UI", "NOTE", p.from,
                "The ${p.what} at ${at(p.from)} go under ${under.joinToString(", ") { PLATFORM_NAMES[it] ?: it }}'s buttons".fixVerb(p.what))
        }
    }
    // Overlays on top of each other
    val shown = overlays.placed
    for (i in shown.indices) for (j in i + 1 until shown.size) {
        val a = shown[i]; val b = shown[j]
        if (a.what == b.what || a.to <= b.from || b.to <= a.from) continue
        if (a.box.overlap(b.box) > 0.1 * minOf(a.box.area, b.box.area)) {
            out += ClipCheck("OVERLAP", "ISSUE", max(a.from, b.from), "The ${a.what} and the ${b.what} overlap at ${at(max(a.from, b.from))}")
        }
    }
    // A cut within a camera shot that barely moves the picture reads as a glitch
    for ((a, b) in plan.shots.filter { it.hold == null }.zipWithNext()) {
        if (a.angle == null || a.angle != b.angle || abs(a.end - b.start) > 1e-3) continue
        val wa = a.windows.getValue(format); val wb = b.windows.getValue(format)
        val moved = max(abs(wa.x - wb.x), abs(wa.y - wb.y)).toDouble()
        if (moved > 0 && moved < 0.15 * wa.w && wa.w == wb.w) {
            out += ClipCheck("CROP JUMP", "NOTE", b.start, "The picture jumps a little at ${at(b.start)}, from one seat to the next")
        }
    }
    // A seat far back in a wide shot, enlarged so much the final looks soft
    for (shot in plan.shots.filter { it.hold == null }) {
        val enlarged = format.width.toDouble() / shot.windows.getValue(format).w
        if (enlarged > ENLARGED) {
            out += ClipCheck("SOFT", "NOTE", shot.start, "The picture at ${at(shot.start)} is enlarged %.1f times and may look soft".f(enlarged))
        }
    }
    // Held pictures while someone talks
    for (seg in plan.segments) {
        val holds = listOf(seg.start - seg.before to seg.before, seg.end to seg.after).filter { it.second > FROZEN }
        for ((from, d) in holds) {
            if (plan.words.any { it.start < from + d && it.end > from }) {
                out += ClipCheck("FROZEN", "ISSUE", from, "The picture stands still for %.1f s at ${at(from)} while someone talks".f(d))
            }
        }
    }
    return (plan.checks + out).sortedBy { it.at ?: -1.0 }
}

private val PLATFORM_NAMES = mapOf("instagram" to "Instagram", "x" to "X", "linkedin" to "LinkedIn")

/** "The headline cover" -> "The headline covers": the captions are plural, the rest one thing */
private fun String.fixVerb(what: String): String = if (what == "captions") this else
    replace(" cover ", " covers ").replace(" reach ", " reaches ").replace(" go under ", " goes under ")
