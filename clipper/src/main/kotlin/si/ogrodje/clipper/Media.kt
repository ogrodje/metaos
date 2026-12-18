package si.ogrodje.clipper

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * ffmpeg and ffprobe, as the worker runs them: one at a time per render, each killed when the work is cancelled. [threads]
 * caps ffmpeg's threads (null: ffmpeg's own choice, as many as there are CPUs).
 */
class Tools(val ffmpeg: String = "ffmpeg", val ffprobe: String = "ffprobe", val threads: Int? = null) {
    private val json = ObjectMapper()

    /** What ffprobe says of [input] (a path or an https URL) */
    fun probe(input: String, work: Work? = null): Probe {
        val out = run(listOf(ffprobe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", *network(input), input), work)
        return Probe.of(json.readTree(out))
    }

    /**
     * Runs ffmpeg with [args] (after `-hide_banner -nostdin`), [stdout] reading what it writes there, if it's given.
     * [progress] hears how many seconds of output it has written, from `-progress`. Fails with what it said last.
     */
    fun ffmpeg(
        args: List<String>, work: Work? = null, progress: ((Double) -> Unit)? = null, stderr: ((String) -> Unit)? = null,
        stdout: ((InputStream) -> Unit)? = null,
    ) {
        val cmd = buildList {
            add(ffmpeg); add("-hide_banner"); add("-nostdin")
            if (progress != null) { add("-progress"); add("pipe:2"); add("-stats_period"); add("1") }
            addAll(args)
        }
        run(cmd, work, progress, stdout, stderr)
    }

    /** `-threads` for a decoder (before its input) or an encoder (before its output), where they're capped */
    fun codecThreads(): List<String> = threads?.let { listOf("-threads", "$it") } ?: emptyList()

    /** ffmpeg's filters' threads, where they're capped: global */
    fun graphThreads(): List<String> = threads?.let { listOf("-filter_threads", "$it", "-filter_complex_threads", "$it") } ?: emptyList()

    private fun run(
        cmd: List<String>, work: Work?, progress: ((Double) -> Unit)? = null, stdout: ((InputStream) -> Unit)? = null,
        stderr: ((String) -> Unit)? = null,
    ): String {
        work?.check()
        val p = ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null"))).start()
        work?.started(p)
        try {
            val tail = ArrayDeque<String>()
            val err = Thread.ofVirtual().start {
                p.errorStream.bufferedReader().forEachLine { line ->
                    stderr?.invoke(line)
                    if (progress != null && line.startsWith("out_time_us=")) {
                        line.substringAfter('=').toLongOrNull()?.let { progress(it / 1e6) }
                    } else if (progress == null || !PROGRESS_LINE.matches(line)) synchronized(tail) {
                        tail.addLast(line)
                        if (tail.size > 30) tail.removeFirst()
                    }
                }
            }
            val out = if (stdout != null) {
                p.inputStream.use(stdout)
                ""
            } else p.inputStream.readAllBytes().decodeToString()
            p.waitFor()
            err.join(TimeUnit.SECONDS.toMillis(10))
            work?.check()
            if (p.exitValue() != 0) {
                val said = synchronized(tail) { tail.joinToString("\n") }.trim()
                throw MediaFailed("${File(cmd[0]).name} failed (${p.exitValue()}): ${said.takeLast(1500)}")
            }
            return out
        } finally {
            if (p.isAlive) p.destroyForcibly()
            work?.ended(p)
        }
    }

    companion object {
        private val PROGRESS_LINE = Regex("^[a-z_0-9]+=.*$")

        /** For a URL: a few tries over a broken connection, and a minute at most without a byte; options of ffmpeg's http
         *  protocol, which go before the input they're for. ffmpeg has no IPv4-only switch, but connects to a host's
         *  addresses as happy eyeballs do, so a pod with no IPv6 out (Elysium's) gets on with IPv4. Only the web's
         *  protocols, so a file that names another (file:, concat:, a playlist's) doesn't make it read that */
        fun network(input: String): Array<String> = if (input.startsWith("http")) arrayOf(
            "-protocol_whitelist", "http,https,tls,tcp",
            "-reconnect", "1", "-reconnect_on_network_error", "1", "-reconnect_delay_max", "8",
            "-rw_timeout", "60000000",
        ) else emptyArray()
    }
}

class MediaFailed(message: String) : RuntimeException(message)

/** A video's streams as ffprobe has them; times are seconds */
data class Probe(
    val width: Int, val height: Int, val fps: Double, val duration: Double, val start: Double,
    val hasAudio: Boolean, val rotation: Int, val format: String,
) {
    companion object {
        fun of(json: JsonNode): Probe {
            val streams = json["streams"]?.toList().orEmpty()
            val video = streams.firstOrNull { it["codec_type"]?.asText() == "video" && it["disposition"]?.get("attached_pic")?.asInt() != 1 }
                ?: throw MediaFailed("No video in it")
            val rate = (video["avg_frame_rate"]?.asText()?.takeIf { it != "0/0" } ?: video["r_frame_rate"]?.asText() ?: "30/1").split("/")
            val fps = rate[0].toDouble() / rate.getOrElse(1) { "1" }.toDouble().coerceAtLeast(1.0)
            val rotation = video["side_data_list"]?.firstNotNullOfOrNull { it["rotation"]?.asInt() } ?: 0
            val format = json["format"]
            return Probe(
                width = video["width"].asInt(), height = video["height"].asInt(), fps = if (fps.isFinite() && fps > 0) fps else 30.0,
                duration = format?.get("duration")?.asText()?.toDoubleOrNull() ?: video["duration"]?.asText()?.toDoubleOrNull() ?: 0.0,
                start = format?.get("start_time")?.asText()?.toDoubleOrNull() ?: 0.0,
                hasAudio = streams.any { it["codec_type"]?.asText() == "audio" },
                rotation = rotation,
                format = format?.get("format_name")?.asText() ?: "",
            )
        }
    }
}

/**
 * What a render or an analysis is doing, for its heartbeat: how far it is, and whether it was cancelled, which kills
 * the ffmpeg it's running and stops it at its next step ([check]).
 */
class Work(private val heard: (Int, String) -> Unit = { _, _ -> }) {
    @Volatile var cancelled = false
        private set
    @Volatile var percent = 0
        private set
    @Volatile var stage = "STARTING"
        private set
    private val running = ConcurrentHashMap.newKeySet<Process>()

    fun progress(percent: Int, stage: String = this.stage) {
        this.percent = percent.coerceIn(0, 100)
        this.stage = stage
        heard(this.percent, stage)
    }

    fun cancel() {
        cancelled = true
        running.forEach { it.destroyForcibly() }
    }

    fun check() {
        if (cancelled) throw Cancelled()
    }

    internal fun started(p: Process) {
        running += p
        if (cancelled) p.destroyForcibly()
    }

    internal fun ended(p: Process) {
        running -= p
    }

    class Cancelled : RuntimeException("Cancelled")
}

/** [String.format] without the machine's locale, whose decimal comma ffmpeg (and anyone reading a number) would refuse */
fun String.f(vararg args: Any?): String = String.format(java.util.Locale.ROOT, this, *args)
