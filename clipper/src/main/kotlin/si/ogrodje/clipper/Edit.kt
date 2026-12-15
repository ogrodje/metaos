package si.ogrodje.clipper

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/*
 * The edit: which stretches of the source play, back to back, and the words said in them, in the clip's time. Ported
 * from podcast-clipper's words.py (Frenk Dragar, MIT; see NOTICE).
 */

/** A stretch of the source, seconds */
data class Piece(val start: Double, val end: Double) {
    val duration get() = end - start
}

/** A word in the clip's time; [speaker] is who's on screen for it: the transcript's label, or a `who` span's */
data class Word(val start: Double, val end: Double, val text: String, val speaker: String?)

/** The source's [pieces] played back to back */
class Edit(val pieces: List<Piece>) {
    val offsets: List<Double>
    val duration: Double

    init {
        require(pieces.isNotEmpty()) { "A clip needs a piece" }
        var t = 0.0
        offsets = pieces.map { p -> t.also { t += p.duration } }
        duration = t
    }

    /** The clip's time of a source time, or null when that moment was cut */
    fun clipTime(source: Double): Double? {
        pieces.forEachIndexed { i, p -> if (source >= p.start - 1e-3 && source <= p.end + 1e-3) return offsets[i] + source - p.start }
        return null
    }

    fun pieceAt(t: Double): Int = pieces.indices.firstOrNull { t < offsets[it] + pieces[it].duration } ?: pieces.lastIndex

    /** The source's time of a clip time */
    fun sourceTime(t: Double): Double = pieceAt(t).let { pieces[it].start + t - offsets[it] }

    /** The words said in the edit, in the clip's time, spelt as [fixes] say ([fixWord]); a word whose `who` span says
     *  who it is goes by that. A word belongs to the piece it starts in, give or take a little (words.py's) */
    fun words(all: List<ClipWord>, fixes: Map<String, String> = emptyMap(), who: List<WhoSpan> = emptyList()): List<Word> {
        val out = mutableListOf<Word>()
        for (w in all.sortedBy { it.start }) {
            val i = pieces.indices.firstOrNull { pieces[it].let { p -> w.start >= p.start - 0.08 && w.end <= p.end + 0.25 && w.start < p.end - 0.05 } }
                ?: continue
            val p = pieces[i]
            val o = offsets[i]
            val text = fixWord(w.text, fixes) ?: continue
            val speaker = who.firstOrNull { w.start >= it.from && w.start <= it.to }?.let { it.person ?: it.speaker } ?: w.speaker
            out += Word(max(0.0, o + w.start - p.start), min(o + p.duration, o + w.end - p.start), text, speaker)
        }
        return out
    }

    /** The last [seconds] of the edit, as an edit of its own */
    fun tail(seconds: Double): Edit {
        val from = duration - seconds
        return Edit(pieces.indices.filter { offsets[it] + pieces[it].duration > from }
            .map { Piece(pieces[it].start + max(0.0, from - offsets[it]), pieces[it].end) })
    }
}

/** Words that alone make no piece worth keeping (words.py's FILLERS) */
val FILLERS = setOf("in", "pol", "ja", "ok", "hm", "no", "pa", "zdaj")

/**
 * The pieces of [ranges] that have words in them, with pauses longer than [maxGap] cut out, and a lone filler word
 * dropped (words.py's tight): each piece starts [pad] before its first word and ends [pad] after its last; the last
 * runs on up to [endHold] after its last word, until just before the next, so the payoff lands.
 */
fun tight(ranges: List<Piece>, words: List<ClipWord>, maxGap: Double = 0.45, pad: Double = 0.1, endHold: Double = 1.0): List<Piece> {
    val all = words.sortedBy { it.start }
    val pieces = mutableListOf<DoubleArray>()
    for (r in ranges) {
        var cur: DoubleArray? = null
        for (w in all) {
            if (w.start < r.start || w.start > r.end) continue
            if (cur != null && w.start - cur[1] <= maxGap) cur[1] = max(cur[1], w.end)
            else {
                cur?.let { pieces += it }
                cur = doubleArrayOf(w.start, w.end)
            }
        }
        cur?.let { pieces += it }
    }
    fun loneFiller(p: DoubleArray): Boolean {
        val inside = all.filter { p[0] - 1e-3 <= it.start && it.end <= p[1] + 1e-3 }
        return inside.size == 1 && inside[0].text.lowercase().replace(Regex("\\W"), "") in FILLERS
    }
    val out = mutableListOf<DoubleArray>()
    for (p in pieces.filterNot(::loneFiller)) {
        val s = if (out.isNotEmpty()) max(p[0] - pad, out.last()[1]) else p[0] - pad
        out += doubleArrayOf(max(0.0, s), p[1] + pad)
    }
    if (out.isNotEmpty() && endHold > 0) {
        val last = out.last()
        val next = all.map { it.start }.filter { it > last[1] - pad + 0.01 }.minOrNull() ?: (last[1] + endHold)
        last[1] = max(last[1], min(last[1] + endHold, next - 0.15))
    }
    return out.filter { it[1] - it[0] > 0.08 }.map { Piece(round3(it[0]), round3(it[1])) }
}

private fun round3(x: Double) = (x * 1000).roundToLong() / 1000.0

/** The pieces a spec plays: its own, made tight when it says so */
fun piecesOf(spec: ClipSpec, words: List<ClipWord>): List<Piece> {
    val ranges = spec.pieces.map {
        require(it.size == 2 && it[1] > it[0]) { "A piece is [start, end], start before end: $it" }
        Piece(it[0], it[1])
    }
    require(ranges.zipWithNext().all { (a, b) -> a.end <= b.start }) { "The pieces have to be in order and not overlap" }
    val tight = spec.tight?.let { gap -> tight(ranges, words, gap) }
    return if (tight.isNullOrEmpty()) ranges else tight
}

/**
 * A word as [fixes] spell it: a key is a word, matched whatever its case and the punctuation round it, which stays;
 * the word's case is kept where the fix is all lower case and the word starts a sentence. An empty fix drops the word
 * (null).
 */
fun fixWord(text: String, fixes: Map<String, String>): String? {
    if (fixes.isEmpty()) return text
    val m = WORD.matchEntire(text) ?: return text
    val (lead, core, trail) = m.destructured
    val fix = fixes.entries.firstOrNull { it.key.equals(core, ignoreCase = true) }?.value ?: return text
    if (fix.isEmpty()) return null
    val cased = if (fix == fix.lowercase() && core.firstOrNull()?.isUpperCase() == true) fix.replaceFirstChar { it.uppercase() } else fix
    return lead + cased + trail
}

private val WORD = Regex("^([^\\p{L}\\p{N}]*)(.*?)([^\\p{L}\\p{N}]*)$")

/** Caption chunks: a few words on screen together, from [start] to [end], clip seconds */
data class Chunk(val words: List<Word>, val start: Double, val end: Double)

/**
 * Words in caption chunks (words.py's chunk_words): a new chunk after a pause longer than [gap], at [maxWords] or
 * [maxChars], and after a word that ends a phrase; each stays until the next, at most 0.6 s past its last word.
 */
fun chunks(words: List<Word>, maxWords: Int, maxChars: Int, gap: Double = 0.45): List<Chunk> {
    val groups = mutableListOf<List<Word>>()
    var cur = mutableListOf<Word>()
    for (w in words) {
        if (cur.isNotEmpty() && (w.start - cur.last().end > gap || cur.size >= maxWords ||
                (cur + w).joinToString(" ") { it.text }.length > maxChars)) {
            groups += cur
            cur = mutableListOf()
        }
        cur += w
        if (PHRASE_END.containsMatchIn(w.text)) {
            groups += cur
            cur = mutableListOf()
        }
    }
    if (cur.isNotEmpty()) groups += cur
    return groups.mapIndexed { i, c ->
        val next = groups.getOrNull(i + 1)?.first()?.start ?: (c.last().end + 0.4)
        Chunk(c, c.first().start, min(next, c.last().end + 0.6))
    }
}

private val PHRASE_END = Regex("[.!?,:;\"»«]$")

/** A word as a caption shows it: without commas, quotes and a sentence's last stop (words.py's clean_word) */
fun cleanWord(text: String, upper: Boolean = false): String {
    val t = text.replace(Regex("[,\"»«“”„]"), "").replace(Regex("(\\.\\.\\.|…)$"), "").replace(Regex("[.;:]$"), "")
    return if (upper) t.uppercase() else t
}
