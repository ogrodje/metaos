package si.ogrodje.clipper

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.File
import kotlin.system.exitProcess

/**
 * Renders a clip as the worker would, without Temporal or a bucket: from a local or https video, the transcript's words
 * (a JSON list of {start, end, text, speaker}, source seconds) and a spec (ClipSpec as JSON), into a folder:
 *
 *     ./gradlew -p clipper render --args='<video> <words.json> <spec.json> <out dir> [PREVIEW|FINAL]
 *         [--angles angles.json] [--episode episode.json] [--threads n] [--ffmpeg path]'
 *
 * `--angles` is a camera analysis (CameraAnalysisResult's JSON, or its angles), `--episode` the end card's EpisodeInfo,
 * `--threads` caps ffmpeg's threads, `--ffmpeg` is the ffmpeg to run (else FFMPEG's, else the PATH's).
 * It writes each format's video, a preview's grid and cover, and result.json with the checks.
 *
 * And a video's camera analysis, from its speakers' turns (a JSON list of {start, end, speaker}), into a folder, as
 * angles.json and sheet.jpg:
 *
 *     ./gradlew -p clipper render --args='analyse <video> <turns.json> <out dir>'
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "analyse") return analyse(args.drop(1))
    val flags = args.toList().windowed(2, 1).filter { it[0].startsWith("--") }.associate { it[0] to it[1] }
    val plain = args.filterIndexed { i, a -> !a.startsWith("--") && (i == 0 || !args[i - 1].startsWith("--")) }
    if (plain.size < 4) {
        System.err.println("render <video> <words.json> <spec.json> <out dir> [PREVIEW|FINAL] [--angles f] [--episode f] [--threads n]")
        exitProcess(2)
    }
    val json = mapper()
    val (video, wordsFile, specFile, outDir) = plain
    val quality = plain.getOrElse(4) { "PREVIEW" }.uppercase()
    val words: List<ClipWord> = json.readValue(File(wordsFile))
    val spec: ClipSpec = json.readValue(File(specFile))
    val angles: List<CameraAngle> = flags["--angles"]?.let { f ->
        val tree = json.readTree(File(f))
        json.convertValue(if (tree.isArray) tree else tree["angles"], json.typeFactory.constructCollectionType(List::class.java, CameraAngle::class.java))
    } ?: emptyList()
    val episode: EpisodeInfo = flags["--episode"]?.let { json.readValue(File(it)) } ?: EpisodeInfo(null, "", null)
    val out = File(outDir).apply { mkdirs() }
    val tools = Tools(flags["--ffmpeg"] ?: System.getenv("FFMPEG") ?: "ffmpeg", System.getenv("FFPROBE") ?: "ffprobe", flags["--threads"]?.toInt())
    val source = if (video.startsWith("http")) video else File(video).absolutePath
    val request = RenderRequest(
        clipId = "local", quality = quality, sourceUrl = source, spec = spec, words = words, angles = angles, episode = episode,
        outputs = spec.formats.map { FormatOutput(it, Upload("file://$it")) },
    )
    val work = Work { percent, stage -> System.err.print("\r$stage $percent%   ") }
    val scratch = File(out, "scratch")
    val started = System.nanoTime()
    val (duration, made) = Engine(tools).render(request, scratch, work)
    val took = (System.nanoTime() - started) / 1e9
    System.err.println()
    val results = made.map { m ->
        val name = m.format.name.lowercase()
        m.video.copyTo(File(out, "$name.mp4"), overwrite = true)
        m.grid?.copyTo(File(out, "$name-grid.jpg"), overwrite = true)
        m.cover?.copyTo(File(out, "$name-cover.jpg"), overwrite = true)
        FormatResult(m.format.name, m.width, m.height, m.video.length(), m.checks)
    }
    json.writerWithDefaultPrettyPrinter().writeValue(File(out, "result.json"), mapOf("took" to took, "result" to RenderResult(duration, results)))
    if (System.getProperty("clipper.keep") == null) scratch.deleteRecursively()
    println("Rendered %.1f s in %.1f s into %s".f(duration, took, out.absolutePath))
    for (r in results) {
        println("  ${r.format} ${r.width}x${r.height}, %.1f MB".f(r.size / 1e6))
        for (c in r.checks) println("    ${c.severity} ${c.kind}: ${c.message}")
    }
}

private fun analyse(args: List<String>) {
    if (args.size < 3) {
        System.err.println("render analyse <video> <turns.json> <out dir>")
        exitProcess(2)
    }
    val json = mapper()
    val (video, turnsFile, outDir) = args
    val out = File(outDir).apply { mkdirs() }
    val turns: List<SpeakerTurn> = json.readValue(File(turnsFile))
    val tools = Tools(System.getenv("FFMPEG") ?: "ffmpeg", System.getenv("FFPROBE") ?: "ffprobe", null)
    val source = if (video.startsWith("http")) video else File(video).absolutePath
    val work = Work { percent, stage -> System.err.print("\r$stage $percent%   ") }
    val started = System.nanoTime()
    val result = Cameras(tools).analyse(CameraAnalysisRequest("local", source, 0.0, turns, Upload("file://sheet")),
        File(out, "scratch"), File(out, "sheet.jpg"), work)
    val took = (System.nanoTime() - started) / 1e9
    System.err.println()
    File(out, "scratch").deleteRecursively()
    json.writerWithDefaultPrettyPrinter().writeValue(File(out, "angles.json"), result)
    println("Analysed in %.1f s: %d angles".f(took, result.angles.size))
    for (a in result.angles) {
        println("  ${a.id} %.0f%%: ".f(a.share * 100) + a.seats.joinToString { s -> "seat ${s.id} " + (s.speaker?.let { "speaker $it (%.2f)".f(s.confidence) } ?: "?") })
    }
}

/** JSON as the activities' converter has it: Kotlin's classes, unknown fields ignored */
fun mapper(): ObjectMapper = jacksonObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
