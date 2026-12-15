package si.ogrodje.clipper

import org.slf4j.LoggerFactory
import si.ogrodje.clipper.overlay.Java2DRenderer
import si.ogrodje.clipper.overlay.Renderer
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt

/** A preview stays under this, as Discord takes 10 MB (podcast-clipper's encode.py) */
const val PREVIEW_MAX_BYTES = 9_500_000L
/** The longest clip the worker renders */
const val MAX_CLIP = 300.0

/** What the engine made of a format: its video, and a preview's grid and cover */
class Made(val format: Format, val video: File, val grid: File?, val cover: File?, val width: Int, val height: Int, val checks: List<ClipCheck>)

/**
 * The render: Kotlin decides, ffmpeg does the pixels. The source's stretches the clip plays are copied to scratch;
 * one decode of them finds the camera cuts and the faces; the plan says who each shot shows and where to crop it; the
 * overlays are drawn once a state; then one ffmpeg cuts, crops, pushes in, lays the overlays over, levels the sound
 * and encodes every format from one decode.
 */
class Engine(private val tools: Tools, private val renderer: Renderer = Java2DRenderer()) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun render(request: RenderRequest, scratch: File, work: Work): Pair<Double, List<Made>> {
        val quality = Quality.of(request.quality)
        val style = Style.of(request.spec.style)
        val formats = request.outputs.map { Format.of(it.format) }.distinct()
        if (formats.isEmpty()) throw ClipperRefused("Nothing to render: no outputs")
        scratch.mkdirs()

        work.progress(1, "FETCHING")
        val probe = tools.probe(request.sourceUrl, work)
        if (!probe.hasAudio) throw ClipperRefused("The source has no sound")
        val pieces = piecesOf(request.spec, request.words)
        if (pieces.any { it.start >= probe.duration + 1 }) throw ClipperRefused("A piece starts after the source ends (%.1f s)".f(probe.duration))
        val edit = Edit(pieces)
        if (edit.duration > MAX_CLIP) throw ClipperRefused("A clip is %.0f s at most; this one is %.0f s".f(MAX_CLIP, edit.duration))
        val words = edit.words(request.words, request.spec.fixes, request.spec.who)

        val ranges = spansOf(pieces)
        val spans = ranges.mapIndexed { i, (range, ids) ->
            fetchSpan(tools, request.sourceUrl, probe.start, range, ids, File(scratch, "span-$i.mkv"), work)
                .also { work.progress(1 + 14 * (i + 1) / ranges.size) }
        }
        work.progress(15, "LOOKING")
        val samples = Samples.merge(spans.mapIndexed { i, span ->
            sample(tools, span, probe, scratch, work).also { work.progress(15 + 20 * (i + 1) / spans.size) }
        })
        val plan = plan(edit, words, request.spec, request.angles, samples, probe, formats)
        log.info("Clip {}: {} pieces, {} s, {} shots, {} segments", request.clipId, pieces.size, "%.1f".f(edit.duration),
            plan.shots.size, plan.segments.size)

        work.progress(35, "DRAWING")
        val overlays = formats.associateWith { f ->
            drawOverlays(renderer, plan, request.spec, style, f, quality, request.episode, File(scratch, "overlays-${f.name.lowercase()}"), work)
        }
        val notes = buildList {
            if (request.spec.sticker != null && !style.bold) add(ClipCheck("STICKER", "NOTE", null, "Stickers are BOLD's: CHILL leaves it out"))
        }

        work.progress(45, "ENCODING")
        val outputs = formats.associateWith { File(scratch, "${it.name.lowercase()}.mp4") }
        val total = overlays.values.first().duration
        encode(spans, plan, style, quality, overlays, outputs, total, work)

        val made = formats.map { f ->
            val video = outputs.getValue(f)
            if (quality == Quality.PREVIEW) fit(video, total, work)
            val grid = if (quality == Quality.PREVIEW) grid(video, total, File(scratch, "${f.name.lowercase()}-grid.jpg"), work) else null
            val cover = if (quality == Quality.PREVIEW) cover(video, File(scratch, "${f.name.lowercase()}-cover.jpg"), work) else null
            val w = (f.width * quality.scale).roundToInt()
            val h = (f.height * quality.scale).roundToInt()
            Made(f, video, grid, cover, w, h, notes + checks(plan, f, style, overlays.getValue(f)))
        }
        work.progress(92, "UPLOADING")
        return total to made
    }

    /**
     * One ffmpeg for every format: each segment trimmed out of its span, held where a shot doesn't play, cropped and
     * scaled for each format; the segments joined, pushed in, the end card's frame held, the overlays laid over; the
     * pieces' sound joined with a few ms of fade at each cut, levelled to -14 LUFS.
     */
    private fun encode(spans: List<Span>, plan: Plan, style: Style, quality: Quality, overlays: Map<Format, Overlays>,
                       outputs: Map<Format, File>, total: Double, work: Work) {
        val formats = outputs.keys.toList()
        val fps = quality.fps
        val clip = plan.edit.duration
        val g = StringBuilder()
        fun add(chain: String) { g.append(chain).append(";\n") }

        // Each span's video and sound, split for the segments and pieces that use them
        val segs = plan.segments
        val usesV = spans.indices.associateWith { k -> segs.indices.filter { segs[it].piece in spans[k].pieces } }
        val usesA = spans.indices.associateWith { k -> spans[k].pieces }
        for (k in spans.indices) {
            val v = usesV.getValue(k)
            if (v.size == 1) add("[$k:v:0]null[v${k}_0]") else if (v.size > 1) add("[$k:v:0]split=${v.size}${v.indices.joinToString("") { "[v${k}_$it]" }}")
            val a = usesA.getValue(k)
            if (a.size == 1) add("[$k:a:0]anull[a${k}_0]") else if (a.size > 1) add("[$k:a:0]asplit=${a.size}${a.indices.joinToString("") { "[a${k}_$it]" }}")
        }
        val flags = if (quality == Quality.FINAL) "lanczos" else "bilinear"
        for ((j, s) in segs.withIndex()) {
            val k = spans.indexOfFirst { s.piece in it.pieces }
            val span = spans[k]
            val slot = usesV.getValue(k).indexOf(j)
            val from = s.sourceStart + span.offset
            val to = s.sourceEnd + span.offset
            val pads = buildString {
                if (s.before > 0) append(",tpad=start_mode=clone:start_duration=%.4f".f(s.before))
                if (s.after > 0) append(",tpad=stop_mode=clone:stop_duration=%.4f".f(s.after))
            }
            val out = if (formats.size == 1) "[s${j}_0]" else "[s$j]"
            add("[v${k}_$slot]trim=start=%.4f:end=%.4f,setpts=PTS-STARTPTS$pads$out".f(from, to))
            if (formats.size > 1) add("[s$j]split=${formats.size}${formats.indices.joinToString("") { "[s${j}_$it]" }}")
            for ((fi, f) in formats.withIndex()) {
                val w = plan.shots.first { it.id == s.shot }.windows.getValue(f)
                val ow = even(f.width * quality.scale)
                val oh = even(f.height * quality.scale)
                add("[s${j}_$fi]crop=${w.w}:${w.h}:${w.x}:${w.y},scale=$ow:$oh:flags=$flags,setsar=1[c${j}_$fi]")
            }
        }
        // The sound: each piece, with 8 ms fades at its ends so a cut doesn't click
        val pieces = plan.edit.pieces
        for ((i, p) in pieces.withIndex()) {
            val k = spans.indexOfFirst { i in it.pieces }
            val slot = usesA.getValue(k).indexOf(i)
            val from = p.start + spans[k].offset
            add("[a${k}_$slot]atrim=start=%.4f:end=%.4f,asetpts=PTS-STARTPTS,afade=t=in:d=0.008,afade=t=out:st=%.4f:d=0.008[p$i]"
.f(from, from + p.duration, max(0.0, p.duration - 0.008)))
        }
        val tail = total - clip
        add("${pieces.indices.joinToString("") { "[p$it]" }}concat=n=${pieces.size}:v=0:a=1," +
            "loudnorm=I=-14:TP=-1.5:LRA=11,aresample=48000,apad=whole_dur=%.4f,atrim=end=%.4f".f(total, total) +
            if (formats.size > 1) ",asplit=${formats.size}${formats.indices.joinToString("") { "[aud$it]" }}" else "[aud0]")

        // Each format: joined, at the render's frame rate, pushed in, its last frame held under the end card, overlaid
        var input = spans.size
        val overlayInputs = mutableListOf<List<String>>()
        for ((fi, f) in formats.withIndex()) {
            val ow = even(f.width * quality.scale)
            val oh = even(f.height * quality.scale)
            val frames = max(1, (clip * fps).roundToInt())
            val z = "(${style.pushFrom}+(${style.pushTo - style.pushFrom})*(3*pow(min(in/$frames,1),2)-2*pow(min(in/$frames,1),3)))"
            val cx = ow * f.faceX
            val cy = oh * f.faceY
            val push = if (style.pushTo == 1.0 && style.pushFrom == 1.0) "" else
                ",perspective=x0='$cx-$cx/$z':y0='$cy-$cy/$z':x1='$cx+(W-$cx)/$z':y1='$cy-$cy/$z'" +
                    ":x2='$cx-$cx/$z':y2='$cy+(H-$cy)/$z':x3='$cx+(W-$cx)/$z':y3='$cy+(H-$cy)/$z':interpolation=linear:eval=frame"
            val hold = if (tail > 0) ",tpad=stop_mode=clone:stop_duration=%.4f".f(tail) else ""
            add("${segs.indices.joinToString("") { "[c${it}_$fi]" }}concat=n=${segs.size}:v=1:a=0,fps=$fps$push$hold,trim=end=%.4f[b${fi}_0]".f(total))
            var last = "b${fi}_0"
            for ((li, layer) in overlays.getValue(f).layers.withIndex()) {
                overlayInputs += layer.input
                val fade = layer.fadeOut?.let { (st, d) -> ",fade=t=out:st=%.3f:d=%.3f:alpha=1".f(st, d) } ?: ""
                add("[$input:v]format=rgba$fade,scale=out_color_matrix=bt709:out_range=tv,format=yuva420p[o${fi}_$li]")
                val next = "b${fi}_${li + 1}"
                // a looped picture ends faded out, so it goes when it ends; a list's last picture stays
                val eof = if (layer.fadeOut != null) "pass" else "repeat"
                add("[$last][o${fi}_$li]overlay=x=${layer.x}:y=${layer.y}:format=yuv420:eof_action=$eof[$next]")
                last = next
                input++
            }
            // an overlay that runs longer than the picture (a list's last state) would keep it going
            add("[$last]trim=end=%.4f,format=yuv420p[out$fi]".f(total))
        }

        val args = mutableListOf("-v", "error", "-y")
        args += tools.graphThreads()
        for (s in spans) args += tools.codecThreads() + listOf("-i", s.file.absolutePath)
        for (o in overlayInputs) args += o
        args += listOf("-filter_complex", g.toString().trimEnd().removeSuffix(";"))
        val audio = if (quality == Quality.FINAL) 192 else 128
        for ((fi, f) in formats.withIndex()) {
            args += listOf("-map", "[out$fi]", "-map", "[aud$fi]")
            args += videoCodec(quality, total)
            args += tools.codecThreads()
            args += listOf("-r", "$fps", "-g", "${fps * 2}",
                "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
                "-c:a", "aac", "-b:a", "${audio}k", "-ar", "48000", "-movflags", "+faststart", "-f", "mp4",
                outputs.getValue(f).absolutePath)
        }
        File(outputs.values.first().parentFile, "filtergraph.txt").writeText(g.toString())
        tools.ffmpeg(args, work, progress = { t -> work.progress(45 + (47 * (t / total)).toInt().coerceIn(0, 47)) })
    }

    /** x264: finals at crf 18; previews quick, at crf 26, capped so they stay under [PREVIEW_MAX_BYTES] (encode.py) */
    private fun videoCodec(quality: Quality, seconds: Double): List<String> = when (quality) {
        Quality.FINAL -> listOf("-c:v", "libx264", "-preset", "medium", "-crf", "18", "-profile:v", "high")
        Quality.PREVIEW -> previewBudget(seconds).let {
            listOf("-c:v", "libx264", "-preset", "ultrafast", "-crf", "26", "-maxrate", "${it}k", "-bufsize", "${it}k", "-profile:v", "high")
        }
    }

    /** The video's kbps that keeps a preview of [seconds] under [limit] bytes, 8% kept for the container */
    private fun previewBudget(seconds: Double, limit: Long = PREVIEW_MAX_BYTES): Int =
        max(150, (limit * 0.92 * 8 / 1000 / max(seconds, 1.0)).toInt() - 128)

    /** A preview over its limit encoded again smaller, its sound as it is (encode.py's fit): rarely, as x264's cap holds */
    private fun fit(video: File, seconds: Double, work: Work) {
        repeat(2) {
            val size = video.length()
            if (size <= PREVIEW_MAX_BYTES) return
            val kbps = max(100, (previewBudget(seconds) * (PREVIEW_MAX_BYTES.toDouble() / size) * 0.9).toInt())
            val tmp = File(video.parentFile, video.nameWithoutExtension + "-fit.mp4")
            tools.ffmpeg(listOf("-v", "error", "-y", "-i", video.absolutePath, "-map", "0", *tools.codecThreads().toTypedArray(),
                "-c:v", "libx264", "-preset", "veryfast", "-b:v", "${kbps}k", "-maxrate", "${kbps}k", "-bufsize", "${kbps}k",
                "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
                "-c:a", "copy", "-movflags", "+faststart", tmp.absolutePath), work)
            tmp.renameTo(video)
        }
    }

    /** A preview's first frame, with the headline whole on it, as its cover */
    private fun cover(video: File, into: File, work: Work): File {
        tools.ffmpeg(listOf("-v", "error", "-y", "-i", video.absolutePath, "-frames:v", "1", "-q:v", "3", into.absolutePath), work)
        return into
    }

    /** Twelve frames of a preview in a 4 x 3 grid, each with its time, to see the clip at a glance */
    private fun grid(video: File, seconds: Double, into: File, work: Work): File {
        val probe = tools.probe(video.absolutePath, work)
        val tw = 270
        val th = even(tw * probe.height.toDouble() / probe.width)
        val step = seconds / 12
        val frames = mutableListOf<ByteArray>()
        // the first frame, then one every step: fps=1/step drops its last at the end of the input
        val pick = "select='isnan(prev_selected_t)+gte(t-prev_selected_t,%.4f)'".f(step - 0.01)
        tools.ffmpeg(listOf("-v", "error", "-i", video.absolutePath, "-vf", "$pick,scale=$tw:$th", "-fps_mode", "passthrough",
            "-frames:v", "12", "-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1"), work) { out ->
            val input = DataInputStream(out.buffered())
            while (frames.size < 12) {
                val f = ByteArray(tw * th * 3)
                try { input.readFully(f) } catch (_: EOFException) { break }
                frames += f
            }
            out.transferTo(java.io.OutputStream.nullOutputStream())
        }
        val gap = 6
        val img = BufferedImage(4 * tw + 5 * gap, 3 * th + 4 * gap, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(24, 24, 24)
        g.fillRect(0, 0, img.width, img.height)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.font = Font.createFont(Font.TRUETYPE_FONT, si.ogrodje.clipper.overlay.Face.BOLD.bytes.inputStream()).deriveFont(18f)
        for ((i, f) in frames.withIndex()) {
            val tile = BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB)
            val px = IntArray(tw * th) { (f[it * 3].toInt() and 0xFF shl 16) or (f[it * 3 + 1].toInt() and 0xFF shl 8) or (f[it * 3 + 2].toInt() and 0xFF) }
            tile.setRGB(0, 0, tw, th, px, 0, tw)
            val x = gap + (i % 4) * (tw + gap)
            val y = gap + (i / 4) * (th + gap)
            g.drawImage(tile, x, y, null)
            val label = "%d:%04.1f".f((i * step / 60).toInt(), (i * step) % 60)
            g.color = Color(0, 0, 0, 170)
            g.fillRoundRect(x + 6, y + 6, g.fontMetrics.stringWidth(label) + 12, 26, 8, 8)
            g.color = Color.WHITE
            g.drawString(label, x + 12, y + 25)
        }
        g.dispose()
        ImageIO.write(img, "jpg", into)
        return into
    }
}

fun even(x: Double): Int = (x / 2).roundToInt() * 2
