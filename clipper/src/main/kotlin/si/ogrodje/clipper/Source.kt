package si.ogrodje.clipper

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A stretch of the source a render needs, copied to scratch as it is (no decoding, so in about the time it takes to
 * download), so everything after reads it locally rather than over range requests: the pieces it covers, give or take a
 * second, and how its time maps to the source's: its own time (as ffmpeg's filters see it, from 0) is the source's
 * plus [offset].
 */
class Span(val file: File, val from: Double, val to: Double, val offset: Double, val pieces: List<Int>)

/** What the render knows of the pictures it plays, source seconds: every frame's fingerprint, and the faces 6 times a
 *  second */
class Samples(val times: DoubleArray, val prints: List<FloatArray>, val faceTimes: DoubleArray, val faces: List<List<Face>>) {
    /** The frame at or just before source time [t] */
    fun frameAt(t: Double): Int {
        var lo = 0; var hi = times.size - 1
        if (hi < 0) return -1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (times[mid] <= t + 1e-4) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** The faces sampled within half a sample of source time [t], or null when none was sampled then */
    fun facesAt(t: Double): List<Face>? {
        if (faceTimes.isEmpty()) return null
        var lo = 0; var hi = faceTimes.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (faceTimes[mid] < t) lo = mid + 1 else hi = mid
        }
        val i = listOf(lo - 1, lo).filter { it in faceTimes.indices }.minBy { kotlin.math.abs(faceTimes[it] - t) }
        return faces[i].takeIf { kotlin.math.abs(faceTimes[i] - t) <= 0.5 / FACES_PER_SECOND + 1e-3 }
    }

    companion object {
        fun merge(all: List<Samples>): Samples {
            val frames = all.flatMap { s -> s.times.indices.map { s.times[it] to s.prints[it] } }.sortedBy { it.first }
            val faces = all.flatMap { s -> s.faceTimes.indices.map { s.faceTimes[it] to s.faces[it] } }.sortedBy { it.first }
            return Samples(frames.map { it.first }.toDoubleArray(), frames.map { it.second },
                faces.map { it.first }.toDoubleArray(), faces.map { it.second })
        }
    }
}

/** Faces looked for this many times a second (video.py's DET_STEP) */
const val FACES_PER_SECOND = 6
/** The width faces are looked for at (faces.py's WORK_W) */
const val FACES_WIDTH = 960

/**
 * The source's stretches a render needs: pieces closer than [join] seconds are one stretch, as fetching the bit
 * between them costs less than starting again.
 */
fun spansOf(pieces: List<Piece>, join: Double = 8.0): List<Pair<Piece, List<Int>>> {
    val out = mutableListOf<Pair<Piece, MutableList<Int>>>()
    pieces.forEachIndexed { i, p ->
        val last = out.lastOrNull()
        if (last != null && p.start - last.first.end <= join) {
            out[out.lastIndex] = Piece(last.first.start, max(last.first.end, p.end)) to last.second.apply { add(i) }
        } else out += Piece(max(0.0, p.start - 1), p.end + 1) to mutableListOf(i)
    }
    return out.map { (p, ids) -> Piece(p.start, p.end + 1) to ids.toList() }
}

/**
 * Copies [range] of [source] (a path or an https URL; its start time [sourceStart], as ffprobe says) to [into], its
 * streams as they are, from the keyframe before it, keeping their timestamps, which say where in the source it is.
 */
fun fetchSpan(tools: Tools, source: String, sourceStart: Double, range: Piece, pieces: List<Int>, into: File, work: Work?): Span {
    val from = max(0.0, range.start - 2)
    tools.ffmpeg(listOf(
        "-v", "error", "-y", "-ss", "%.3f".f(from), "-t", "%.3f".f(range.end - from + 1),
        *Tools.network(source), "-copyts", "-i", source,
        "-map", "0:v:0", "-map", "0:a:0?", "-c", "copy", "-avoid_negative_ts", "disabled", "-f", "matroska", into.absolutePath,
    ), work)
    val probe = tools.probe(into.absolutePath, work)
    // ffmpeg's filters see the span's time from its start: the source's time t is the span's t + sourceStart - its start
    return Span(into, range.start, range.end, sourceStart - probe.start, pieces)
}

/**
 * Every frame's fingerprint and faces [FACES_PER_SECOND] times a second, from a span, in one decode: ffmpeg scales
 * each frame to a 64 x 36 thumbnail, to a file, and, at 6 a second, to [FACES_WIDTH] wide, which YuNet reads as it
 * comes. The source's width over that is [scale], for the faces in the source's pixels.
 */
fun sample(tools: Tools, span: Span, probe: Probe, scratch: File, work: Work?): Samples {
    val fw = FACES_WIDTH
    val fh = (probe.height * fw.toDouble() / probe.width / 2).roundToInt() * 2
    val thumbs = File(scratch, span.file.nameWithoutExtension + ".gray")
    val thumbTimes = mutableListOf<Double>()
    val faceTimes = mutableListOf<Double>()
    val faces = mutableListOf<List<Face>>()
    val scale = probe.width.toDouble() / fw
    tools.ffmpeg(listOf(
        "-v", "info", "-y", "-i", span.file.absolutePath, "-filter_complex",
        "[0:v:0]split=2[a][b];" +
            "[a]scale=$THUMB_W:$THUMB_H:flags=area,format=gray,showinfo@thumbs[t];" +
            "[b]fps=$FACES_PER_SECOND,scale=$fw:$fh:flags=area,format=bgr24,showinfo@faces[f]",
        "-map", "[t]", "-fps_mode", "passthrough", "-f", "rawvideo", thumbs.absolutePath,
        "-map", "[f]", "-f", "rawvideo", "pipe:1",
    ), work, stderr = { line ->
        val at = PTS_TIME.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
        if (at != null) when {
            line.startsWith("[showinfo@thumbs") -> synchronized(thumbTimes) { thumbTimes += at }
            line.startsWith("[showinfo@faces") -> synchronized(faceTimes) { faceTimes += at }
        }
    }) { out ->
        val input = DataInputStream(out.buffered(1 shl 20))
        val frame = ByteArray(fw * fh * 3)
        while (true) {
            try {
                input.readFully(frame)
            } catch (_: EOFException) {
                break
            }
            work?.check()
            faces += Faces.detect(frame, fw, fh, scale)
        }
    }
    val gray = thumbs.readBytes()
    thumbs.delete()
    val n = minOf(gray.size / (THUMB_W * THUMB_H), thumbTimes.size)
    val prints = (0 until n).map { fingerprint(gray, it * THUMB_W * THUMB_H) }
    val m = minOf(faces.size, faceTimes.size)
    return Samples(
        DoubleArray(n) { thumbTimes[it] - span.offset }, prints,
        DoubleArray(m) { faceTimes[it] - span.offset }, faces.subList(0, m).toList(),
    )
}

private val PTS_TIME = Regex("pts_time:\\s*(-?[0-9.]+)")
