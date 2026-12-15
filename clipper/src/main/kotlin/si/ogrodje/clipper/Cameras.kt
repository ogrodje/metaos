package si.ogrodje.clipper

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfDouble
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.slf4j.LoggerFactory
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.util.concurrent.Executors
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * A video's camera angles, who sits where in each, and which of the transcript's speakers each seat is: ported from
 * podcast-clipper's angles.py (Frenk Dragar, MIT; see NOTICE). Once a video, as MetaOS asks; renders use what it found.
 */

/** Seat matches under this are only guesses, marked (?) on the contact sheet */
private const val SURE = 0.4
/** Frames a seat is looked for in, per angle, and moments a seat's mouth is watched in */
private const val SEAT_FRAMES = 10
private const val MOUTH_MOMENTS = 36
private const val WORK_W = 960

class Cameras(private val tools: Tools, private val transfers: Transfers = Transfers(), private val threads: Int = 2) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** A seat as it's found: where (source px), how it looks and how sharp it is; then who it is */
    private class Found(val x: Double, val y: Double, val size: Double, val look: FloatArray?, val sharp: Double) {
        var speaker: String? = null
        var confidence: Double? = null
        var byLook = false
    }

    private class Angle(val id: String, val share: Double, val signature: FloatArray, val times: List<Double>) {
        var seats: List<Found> = emptyList()
        var score: Array<DoubleArray>? = null
    }

    /** The analysis of [request]'s video, and its contact sheet, written to [sheet] */
    fun analyse(request: CameraAnalysisRequest, scratch: File, sheet: File, work: Work): CameraAnalysisResult {
        Faces.loaded
        scratch.mkdirs()
        val source = if (request.sourceUrl.startsWith("http")) {
            work.progress(0, "FETCHING")
            File(scratch, "source").also { f ->
                transfers.download(request.sourceUrl, f, work) { done, total ->
                    if (total > 0) work.progress((30 * done / total).toInt())
                }
            }.absolutePath
        } else request.sourceUrl
        val probe = tools.probe(source, work)
        work.progress(30, "SAMPLING")
        val (times, thumbs) = keyframes(source, probe, work)
        if (times.isEmpty()) throw ClipperRefused("No frames to look at in the video")
        val keep = times.indices.filter { informative(thumbs, it * THUMB_W * THUMB_H) }
        val prints = keep.map { fingerprint(thumbs, it * THUMB_W * THUMB_H) }
        val sampleTimes = keep.map { times[it] }
        val (labels, centroids) = cluster(prints)
        val order = centroids.indices.sortedByDescending { k -> labels.count { it == k } }
        val angles = order.mapIndexed { rank, k ->
            val mine = sampleTimes.indices.filter { labels[it] == k }.map { sampleTimes[it] }
            Angle("A${rank + 1}", mine.size.toDouble() / sampleTimes.size, centroids[k], mine)
        }.filter { it.share >= MIN_SHARE }
        log.info("Media {}: {} samples, {} angles", request.mediaId, sampleTimes.size, angles.size)

        work.progress(45, "SEATS")
        val sw = probe.width.toDouble()
        val sh = probe.height.toDouble()
        for ((i, a) in angles.withIndex()) {
            a.seats = seats(source, probe, spread(a.times, SEAT_FRAMES), work)
            work.progress(45 + 20 * (i + 1) / angles.size)
        }

        work.progress(65, "SPEAKERS")
        val speakers = speakersOf(request.turns)
        if (speakers.isNotEmpty()) assign(source, probe, angles, sampleTimes, request.turns, speakers, work)

        work.progress(90, "SHEET")
        contactSheet(source, probe, angles, sheet, work)
        return CameraAnalysisResult(probe.width, probe.height, angles.map { a ->
            CameraAngle(a.id, round(a.share, 4), a.signature.map { round(it.toDouble(), 5) }, a.seats.mapIndexed { i, s ->
                Seat(i + 1, round((s.x - s.size / 2) / sw, 4), round((s.y - s.size / 2) / sh, 4), round(s.size / sw, 4), round(s.size / sh, 4),
                    s.speaker, s.confidence?.let { round(it, 2) })
            })
        })
    }

    /**
     * 64 x 36 thumbnails of the keyframes, at most about one a second, and their times (angles.py's _samples): decoding
     * only keyframes reads a long video in the time it takes to read it. A video with few keyframes is sampled once a
     * second instead.
     */
    private fun keyframes(source: String, probe: Probe, work: Work): Pair<List<Double>, ByteArray> {
        fun run(keyOnly: Boolean): Pair<List<Double>, ByteArray> {
            val times = mutableListOf<Double>()
            val bytes = java.io.ByteArrayOutputStream()
            tools.ffmpeg(listOf("-v", "info", *(if (keyOnly) arrayOf("-skip_frame", "nokey") else emptyArray()), "-i", source,
                "-map", "0:v:0", "-vf", (if (keyOnly) "" else "fps=1,") + "scale=$THUMB_W:$THUMB_H:flags=area,format=gray,showinfo@k",
                "-fps_mode", "passthrough", "-f", "rawvideo", "pipe:1"), work,
                progress = { t -> if (probe.duration > 0) work.progress(30 + (15 * t / probe.duration).toInt().coerceIn(0, 15)) },
                stderr = { line -> if (line.startsWith("[showinfo@k")) PTS.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let { synchronized(times) { times += it } } },
            ) { out -> out.transferTo(bytes) }
            val all = bytes.toByteArray()
            val n = min(times.size, all.size / (THUMB_W * THUMB_H))
            // about one a second
            val keep = mutableListOf<Int>()
            var last = -9.0
            for (i in 0 until n) if (times[i] - last >= 0.9) { keep += i; last = times[i] }
            val out = ByteArray(keep.size * THUMB_W * THUMB_H)
            keep.forEachIndexed { j, i -> System.arraycopy(all, i * THUMB_W * THUMB_H, out, j * THUMB_W * THUMB_H, THUMB_W * THUMB_H) }
            return keep.map { times[it] } to out
        }
        val keys = run(true)
        return if (keys.first.size >= max(20.0, probe.duration / 12)) keys else run(false)
    }

    /** One frame at [t], [width] wide, BGR */
    private fun frame(source: String, probe: Probe, t: Double, width: Int = WORK_W, work: Work? = null): Pair<ByteArray, Int>? {
        val h = (probe.height * width.toDouble() / probe.width / 2).roundToInt() * 2
        var bytes: ByteArray? = null
        tools.ffmpeg(listOf("-v", "error", "-ss", "%.3f".f(t), "-i", source, "-frames:v", "1", "-vf", "scale=$width:$h:flags=area",
            "-f", "rawvideo", "-pix_fmt", "bgr24", "pipe:1"), work) { out -> bytes = out.readAllBytes() }
        return bytes?.takeIf { it.size == width * h * 3 }?.let { it to h }
    }

    /**
     * The seats of an angle (angles.py's _slots): faces in the same place in at least ~30% of its frames, but none in
     * the bottom third (hands, mics, knees), right under a bigger face (a logo on a shirt), or about as big as the
     * sharpest but far softer (a shoulder or head in the foreground). Left to right.
     */
    private fun seats(source: String, probe: Probe, times: List<Double>, work: Work): List<Found> {
        val k = WORK_W / probe.width.toDouble()
        class Hit(val face: Face, val look: FloatArray?, val sharp: Double)
        class Slot(val x: Double, val y: Double, val size: Double, val hits: MutableList<Hit> = mutableListOf())
        val frames = times.mapNotNull { t -> frame(source, probe, t, work = work) }
        val slots = mutableListOf<Slot>()
        val hits = frames.flatMap { (bgr, h) ->
            val mat = Mat(h, WORK_W, CvType.CV_8UC3).apply { put(0, 0, bgr) }
            val found = Faces.detect(bgr, WORK_W, h, 1 / k).map { f -> Hit(f, look(mat, f, k), sharpness(mat, f, k)) }
            mat.release()
            found
        }
        for (hit in hits.sortedByDescending { it.face.size }) {
            val s = slots.firstOrNull { abs(hit.face.x - it.x) < 0.7 * it.size && abs(hit.face.y - it.y) < 0.7 * it.size }
            if (s != null) s.hits += hit else slots += Slot(hit.face.x, hit.face.y, hit.face.size, mutableListOf(hit))
        }
        val sh = probe.height.toDouble()
        var out = slots.filter { it.hits.size >= max(min(2, frames.size).toDouble(), 0.3 * frames.size) }.map { s ->
            val looks = s.hits.mapNotNull { it.look }
            Found(median(s.hits.map { it.face.x }), median(s.hits.map { it.face.y }), median(s.hits.map { it.face.size }),
                if (looks.isEmpty()) null else unit(FloatArray(looks[0].size) { d -> looks.sumOf { it[d].toDouble() }.toFloat() }),
                median(s.hits.map { it.sharp }))
        }
        out = out.filter { s ->
            s.y < 0.66 * sh && out.none { o -> o !== s && o.size >= 0.8 * s.size && abs(o.x - s.x) < 0.9 * o.size && s.y - o.y in 0.0..(3.0 * o.size) && s.y > o.y }
        }
        // A face that small is soft at 96 x 96 because it's small, not out of focus: only one about as big as the sharpest
        // goes (angles.py dropped any, and with them the far seats of a wide shot)
        val sharpest = out.maxByOrNull { it.sharp } ?: return emptyList()
        return out.filter { it.sharp >= 0.25 * sharpest.sharp || it.size < 0.8 * sharpest.size }.sortedBy { it.x }
    }

    /** Who's in which seat (angles.py's _assign): mouths that move while someone talks, then looks */
    private fun assign(source: String, probe: Probe, angles: List<Angle>, samples: List<Double>, turns: List<SpeakerTurn>,
                       speakers: List<String>, work: Work) {
        val sorted = turns.sortedBy { it.start }
        fun talker(t: Double): String? = sorted.filter { it.start - 0.15 <= t && t <= it.end + 0.15 }.map { it.speaker }.distinct().singleOrNull()
        val total = speakers.associateWith { sp -> samples.count { talker(it) == sp } }
        val base = speakers.associateWith { (total.getValue(it) + 1.0) / (total.values.sum() + speakers.size) }
        val pool = Executors.newFixedThreadPool(threads)
        try {
            for ((ai, a) in angles.withIndex()) {
                if (a.seats.isEmpty()) continue
                val talk = a.times.filter { talker(it) in speakers }
                val pick = spread(talk, MOUTH_MOMENTS)
                val acts = pick.map { t -> pool.submit<List<Double?>?> { mouths(source, probe, t, a.seats, work) } }.map { it.get() }
                val n = a.seats.size; val m = speakers.size
                val votes = Array(n) { DoubleArray(m) }; val sums = Array(n) { DoubleArray(m) }; val cnt = Array(n) { DoubleArray(m) }
                for ((t, act) in pick.zip(acts)) {
                    if (act == null) continue
                    val j = speakers.indexOf(talker(t))
                    val vals = act.withIndex().filter { it.value != null }.map { it.index to it.value!! }
                    for ((i, v) in vals) { sums[i][j] += v; cnt[i][j] += 1.0 }
                    if (vals.size >= 2) {
                        val s = vals.sortedByDescending { it.second }
                        if (s[0].second > 1.15 * s[1].second) votes[s[0].first][j] += 1.0
                    }
                }
                val score = Array(n) { i ->
                    val mean = DoubleArray(m) { j -> sums[i][j] / max(cnt[i][j], 1.0) }
                    val seen = (0 until m).count { cnt[i][it] > 0 }
                    val avg = mean.sum() / max(seen, 1)
                    DoubleArray(m) { j -> ln(max(if (cnt[i][j] > 0) mean[j] / (avg + 1e-6) else 1.0, 0.05)) }
                }
                if (n > 1) for (j in 0 until m) {
                    val col = (0 until n).sumOf { votes[it][j] }
                    for (i in 0 until n) score[i][j] += 2.0 * votes[i][j] / max(col, 1.0)
                } else {
                    val c = speakers.map { sp -> a.times.count { talker(it) == sp }.toDouble() }
                    for (j in 0 until m) score[0][j] += ln((c[j] + 0.5) / (c.sum() + 1) / base.getValue(speakers[j]))
                }
                for ((i, j, margin) in bestMatch(score)) {
                    a.seats[i].speaker = speakers[j]
                    a.seats[i].confidence = margin
                }
                a.score = score
                work.progress(65 + 22 * (ai + 1) / angles.size)
            }
        } finally {
            pool.shutdownNow()
        }
        // The sure seats teach what each person looks like, which every seat's score then takes in
        val refs = speakers.mapNotNull { sp ->
            val mine = angles.flatMap { it.seats }.filter { it.speaker == sp && it.look != null }
            if (mine.isEmpty() || mine.maxOf { it.confidence ?: 0.0 } < 0.25) return@mapNotNull null
            val sure = mine.filter { (it.confidence ?: 0.0) >= 1.0 }.ifEmpty { listOf(mine.maxBy { it.confidence ?: 0.0 }) }
            sp to unit(FloatArray(sure[0].look!!.size) { d -> sure.sumOf { it.look!![d].toDouble() }.toFloat() })
        }.toMap()
        if (refs.size >= 2) for (a in angles) {
            val score = a.score ?: continue
            val look = Array(a.seats.size) { i ->
                val l = a.seats[i].look ?: return@Array DoubleArray(speakers.size)
                val sims = speakers.map { sp -> refs[sp]?.let { dot(l, it) } }
                val known = sims.filterNotNull()
                if (known.size < 2) DoubleArray(speakers.size) else DoubleArray(speakers.size) { j -> sims[j]?.minus(known.average()) ?: 0.0 }
            }
            for (seat in a.seats) { seat.speaker = null; seat.confidence = null }
            for ((i, j, margin) in bestMatch(Array(score.size) { i -> DoubleArray(speakers.size) { j -> score[i][j] + 6.0 * look[i][j] } })) {
                a.seats[i].speaker = speakers[j]
                a.seats[i].confidence = margin
            }
        }
        // Weak seats go by look alone, to whoever isn't in that angle yet
        val known = speakers.mapNotNull { sp ->
            val sure = angles.flatMap { it.seats }.filter { it.speaker == sp && (it.confidence ?: 0.0) >= SURE && it.look != null }
            if (sure.isEmpty()) null else sp to unit(FloatArray(sure[0].look!!.size) { d -> sure.sumOf { it.look!![d].toDouble() }.toFloat() })
        }.toMap()
        if (known.size >= 2) for (a in angles) {
            val weak = a.seats.filter { (it.confidence ?: 0.0) < SURE && it.look != null }
            val taken = a.seats.filter { it !in weak }.mapNotNull { it.speaker }.toSet()
            val free = known.keys.filter { it !in taken }
            if (weak.isEmpty() || free.isEmpty()) continue
            val sim = Array(weak.size) { i -> DoubleArray(free.size) { j -> dot(weak[i].look!!, known.getValue(free[j])) } }
            for ((i, j, margin) in bestMatch(sim)) {
                weak[i].speaker = free[j]
                weak[i].confidence = margin
                weak[i].byLook = true
            }
        }
    }

    /**
     * How much each seat's mouth moves against its whole face over a quarter of a second from [t] (angles.py's
     * _mouth_activity): someone talking moves their mouth more than their head; listeners don't. Null for a seat
     * whose face isn't found then.
     */
    private fun mouths(source: String, probe: Probe, t: Double, seats: List<Found>, work: Work): List<Double?>? {
        val h = (probe.height * WORK_W.toDouble() / probe.width / 2).roundToInt() * 2
        val size = WORK_W * h * 3
        val frames = mutableListOf<ByteArray>()
        tools.ffmpeg(listOf("-v", "error", "-ss", "%.3f".f(t), "-i", source, "-vf", "fps=8,scale=$WORK_W:$h:flags=area",
            "-frames:v", "3", "-f", "rawvideo", "-pix_fmt", "bgr24", "pipe:1"), work) { out ->
            val input = DataInputStream(out)
            repeat(3) { val f = ByteArray(size); try { input.readFully(f); frames += f } catch (_: EOFException) { } }
        }
        if (frames.size < 3) return null
        val k = WORK_W / probe.width.toDouble()
        val dets = Faces.detect(frames[0], WORK_W, h)
        val g = frames.map { f -> FloatArray(WORK_W * h) { (0.114f * (f[it * 3].toInt() and 0xFF) + 0.587f * (f[it * 3 + 1].toInt() and 0xFF) + 0.299f * (f[it * 3 + 2].toInt() and 0xFF)) } }
        val diff = FloatArray(WORK_W * h) { abs(g[1][it] - g[0][it]) + abs(g[2][it] - g[1][it]) }
        fun mean(x0: Double, y0: Double, x1: Double, y1: Double): Double? {
            val a = max(0, x0.toInt()); val b = min(WORK_W, x1.toInt()); val c = max(0, y0.toInt()); val d = min(h, y1.toInt())
            if (b <= a || d <= c) return null
            var s = 0.0
            for (y in c until d) for (x in a until b) s += diff[y * WORK_W + x]
            return s / ((b - a) * (d - c))
        }
        return seats.map { seat ->
            val sx = seat.x * k; val sy = seat.y * k; val ss = seat.size * k
            val d = dets.filter { abs(it.x - sx) < 0.7 * ss && abs(it.y - sy) < 0.7 * ss }.minByOrNull { abs(it.x - sx) + abs(it.y - sy) }
                ?: return@map null
            val m = d.mouth ?: return@map null
            val cx = (m[0] + m[2]) / 2; val cy = (m[1] + m[3]) / 2
            val mw = max(8.0, 1.4 * abs(m[2] - m[0]))
            val mouth = mean(cx - mw / 2, cy - 0.35 * mw, cx + mw / 2, cy + 0.5 * mw)
            val w = d.size / Faces.SIZE_SCALE
            val face = mean(d.x - w / 2, d.y - w / 2, d.x + w / 2, d.y + w / 2)
            if (mouth == null || face == null) null else mouth / (face + 2.0)
        }
    }

    /**
     * The contact sheet: a row an angle, its share and seats, and four of its frames with each seat boxed and who the
     * analysis thinks it is, (?) where it's only a guess; for a person to check, and correct in MetaOS.
     */
    private fun contactSheet(source: String, probe: Probe, angles: List<Angle>, into: File, work: Work) {
        val tw = 384
        val th = (tw * probe.height.toDouble() / probe.width).roundToInt()
        val img = BufferedImage(160 + 4 * tw, max(1, angles.size) * (th + 8), BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(24, 24, 24)
        g.fillRect(0, 0, img.width, img.height)
        val font = Font.createFont(Font.TRUETYPE_FONT, si.ogrodje.clipper.overlay.Face.BOLD.bytes.inputStream())
        val k = tw / probe.width.toDouble()
        for ((r, a) in angles.withIndex()) {
            val y = r * (th + 8)
            g.font = font.deriveFont(20f)
            g.color = Color.WHITE
            listOf(a.id, "%.0f%%".f(a.share * 100), "${a.seats.size} " + if (a.seats.size == 1) "face" else "faces")
                .forEachIndexed { i, s -> g.drawString(s, 10, y + 30 + i * 26) }
            for ((c, t) in spread(a.times, 4).withIndex()) {
                val (bgr, h) = frame(source, probe, t, tw, work) ?: continue
                val tile = BufferedImage(tw, h, BufferedImage.TYPE_INT_RGB)
                tile.setRGB(0, 0, tw, h, IntArray(tw * h) { i ->
                    (bgr[i * 3 + 2].toInt() and 0xFF shl 16) or (bgr[i * 3 + 1].toInt() and 0xFF shl 8) or (bgr[i * 3].toInt() and 0xFF)
                }, 0, tw)
                val tg = tile.createGraphics()
                tg.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                tg.font = font.deriveFont(15f)
                for ((i, s) in a.seats.withIndex()) {
                    val weak = s.speaker == null || (s.confidence ?: 0.0) < 0.2 || (s.byLook && (s.confidence ?: 0.0) < SURE)
                    val x = s.x * k; val yy = s.y * k; val z = s.size * k
                    tg.color = if (weak) Color(255, 140, 0) else Color(255, 197, 61)
                    tg.stroke = BasicStroke(3f)
                    tg.drawRect((x - z / 2).toInt(), (yy - z / 2).toInt(), z.toInt(), z.toInt())
                    val label = "${i + 1}: " + (s.speaker?.let { "speaker $it" } ?: "?") + if (weak && s.speaker != null) " (?)" else ""
                    val lw = tg.fontMetrics.stringWidth(label) + 8
                    val lx = (x - z / 2).toInt().coerceIn(0, max(0, tw - lw))
                    tg.color = Color(0, 0, 0, 160)
                    tg.fillRect(lx, (yy + z / 2 + 2).toInt(), lw, 20)
                    tg.color = if (weak) Color(255, 140, 0) else Color(255, 255, 0)
                    tg.drawString(label, lx + 4, (yy + z / 2 + 17).toInt())
                }
                tg.color = Color.WHITE
                tg.drawString("%d:%02d".f((t / 60).toInt(), (t % 60).toInt()), 6, 18)
                tg.dispose()
                g.drawImage(tile, 160 + c * tw, y, null)
            }
        }
        g.dispose()
        val writer = ImageIO.getImageWritersByFormatName("jpg").next()
        val params = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.85f }
        ImageIO.createImageOutputStream(into).use { out ->
            writer.output = out
            writer.write(null, IIOImage(img, null, null), params)
        }
        writer.dispose()
    }
}

/**
 * The speakers worth matching to seats: those who talk at least 3% of the time, the most talkative first
 * (angles.py's, by words; here by time).
 */
fun speakersOf(turns: List<SpeakerTurn>): List<String> {
    val time = turns.groupBy { it.speaker }.mapValues { (_, t) -> t.sumOf { it.end - it.start } }
    val total = time.values.sum()
    return time.filter { it.value >= 0.03 * total }.entries.sortedByDescending { it.value }.map { it.key }
}

/**
 * One seat to each speaker, at most, with the largest total score (angles.py's _best_match): (seat, speaker, margin),
 * the margin how much better the speaker is for the seat than its next best.
 */
fun bestMatch(score: Array<DoubleArray>): List<Triple<Int, Int, Double>> {
    val n = score.size
    if (n == 0) return emptyList()
    val m = score[0].size
    val k = min(n, m)
    var best = emptyList<Pair<Int, Int>>()
    var bestV = Double.NEGATIVE_INFINITY
    for (rows in permutations((0 until n).toList(), k)) for (cols in permutations((0 until m).toList(), k)) {
        val v = rows.indices.sumOf { score[rows[it]][cols[it]] }
        if (v > bestV) { bestV = v; best = rows.zip(cols) }
    }
    return best.map { (i, j) -> Triple(i, j, score[i][j] - ((0 until m).filter { it != j }.maxOfOrNull { score[i][it] } ?: 0.0)) }
}

private fun permutations(items: List<Int>, k: Int): Sequence<List<Int>> = sequence {
    if (k == 0) { yield(emptyList()); return@sequence }
    for (i in items) for (rest in permutations(items - i, k - 1)) yield(listOf(i) + rest)
}

/** Up to [n] of [xs], spread evenly, the first and last among them */
fun <T> spread(xs: List<T>, n: Int): List<T> = when {
    xs.size <= n -> xs
    n == 1 -> listOf(xs[xs.size / 2])
    else -> (0 until n).map { xs[(it * (xs.size - 1).toDouble() / (n - 1)).roundToInt()] }.distinct()
}

/**
 * A person's colours (angles.py's _look): hue, saturation and value of the face and of the clothes under it, in 12 x
 * 4 x 4 bins each, as a unit vector. [k]: the frame's pixels per source px.
 */
private fun look(bgr: Mat, f: Face, k: Double): FloatArray? {
    val x = f.x * k; val y = f.y * k; val r = f.size * k
    val hsv = Mat()
    Imgproc.cvtColor(bgr, hsv, Imgproc.COLOR_BGR2HSV)
    try {
        val parts = listOf(Triple(y - 0.5 * r, y + 0.5 * r, 0.5), Triple(y + 0.9 * r, y + 2.2 * r, 0.9)).map { (y0, y1, w) ->
            val rx0 = max(0, (x - w * r).toInt()); val rx1 = min(bgr.cols(), (x + w * r).toInt())
            val ry0 = max(0, y0.toInt()); val ry1 = min(bgr.rows(), y1.toInt())
            if (rx1 <= rx0 || ry1 <= ry0) return null
            val box = hsv.submat(Rect(rx0, ry0, rx1 - rx0, ry1 - ry0))
            val hist = Mat()
            Imgproc.calcHist(listOf(box), MatOfInt(0, 1, 2), Mat(), hist, MatOfInt(12, 4, 4), MatOfFloat(0f, 180f, 0f, 256f, 0f, 256f))
            val v = FloatArray(12 * 4 * 4)
            hist.reshape(1, 1).get(0, 0, v)
            hist.release(); box.release()
            val s = v.sum() + 1e-6f
            FloatArray(v.size) { v[it] / s }
        }
        return unit(parts[0] + parts[1])
    } finally {
        hsv.release()
    }
}

/** How sharp a face is: its Laplacian's variance, at 96 x 96 (angles.py's _sharpness) */
private fun sharpness(bgr: Mat, f: Face, k: Double): Double {
    val x = f.x * k; val y = f.y * k; val r = f.size * k
    val x0 = max(0, (x - r / 2).toInt()); val x1 = min(bgr.cols(), (x + r / 2).toInt())
    val y0 = max(0, (y - r / 2).toInt()); val y1 = min(bgr.rows(), (y + r / 2).toInt())
    if (x1 <= x0 || y1 <= y0) return 0.0
    val gray = Mat(); val small = Mat(); val lap = Mat()
    val box = bgr.submat(Rect(x0, y0, x1 - x0, y1 - y0))
    Imgproc.cvtColor(box, gray, Imgproc.COLOR_BGR2GRAY)
    Imgproc.resize(gray, small, Size(96.0, 96.0))
    Imgproc.Laplacian(small, lap, CvType.CV_32F)
    val mean = MatOfDouble(); val dev = MatOfDouble()
    Core.meanStdDev(lap, mean, dev)
    val sd = dev.toArray()[0]
    listOf(gray, small, lap, box, mean, dev).forEach { it.release() }
    return sd * sd
}

private fun round(x: Double, digits: Int): Double {
    val k = Math.pow(10.0, digits.toDouble())
    return (x * k).roundToInt() / k
}

private val PTS = Regex("pts_time:\\s*(-?[0-9.]+)")
