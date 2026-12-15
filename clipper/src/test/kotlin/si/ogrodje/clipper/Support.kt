package si.ogrodje.clipper

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** ffmpeg and ffprobe as the tests find them: devenv's, or FFMPEG's and FFPROBE's */
val ffmpeg: String = System.getenv("FFMPEG") ?: "ffmpeg"
val ffprobe: String = System.getenv("FFPROBE") ?: "ffprobe"

val hasFfmpeg: Boolean by lazy {
    runCatching {
        listOf(ffmpeg, ffprobe).all { ProcessBuilder(it, "-version").redirectErrorStream(true).start().run { inputStream.readAllBytes(); waitFor() == 0 } }
    }.getOrDefault(false)
}

/** Skips a test without ffmpeg, e.g. outside devenv; CI has it */
fun needsFfmpeg() = assumeTrue(hasFfmpeg, "ffmpeg and ffprobe aren't on the PATH (FFMPEG, FFPROBE)")

/**
 * A synthetic recording, 1920 x 1080 at 30 fps with a tone, of [shots]: each a lavfi source (a "camera") for its
 * seconds, cut one after another, a keyframe a second, as a camera's edit would be.
 */
fun syntheticVideo(into: File, shots: List<Pair<String, Double>>, audio: Boolean = true): File {
    val args = mutableListOf(ffmpeg, "-v", "error", "-y")
    for ((source, seconds) in shots) args += listOf("-f", "lavfi", "-t", "$seconds", "-i", "$source=size=1920x1080:rate=30")
    if (audio) args += listOf("-f", "lavfi", "-t", "${shots.sumOf { it.second }}", "-i", "sine=frequency=440:sample_rate=48000")
    val filter = shots.indices.joinToString("") { "[$it:v]setsar=1,format=yuv420p[v$it];" } +
        shots.indices.joinToString("") { "[v$it]" } + "concat=n=${shots.size}:v=1:a=0[v]"
    args += listOf("-filter_complex", filter, "-map", "[v]")
    if (audio) args += listOf("-map", "${shots.size}:a")
    args += listOf("-c:v", "libx264", "-preset", "ultrafast", "-g", "30", "-pix_fmt", "yuv420p")
    if (audio) args += listOf("-c:a", "aac")
    args += into.absolutePath
    val p = ProcessBuilder(args).redirectErrorStream(true).start()
    val out = p.inputStream.readAllBytes().decodeToString()
    check(p.waitFor() == 0) { "ffmpeg failed: $out" }
    return into
}

/** What ffprobe says of a file, as JSON */
fun probeJson(file: File): String {
    val p = ProcessBuilder(ffprobe, "-v", "error", "-show_format", "-show_streams", "-of", "json", file.absolutePath).start()
    return p.inputStream.readAllBytes().decodeToString().also { p.waitFor() }
}

/**
 * Cloud Storage's signed resumable uploads, as the clipper uses them: POST /upload/<name> with headers and no body
 * answers 201 and a session; PUT there takes the file. [refuse] names refused with a 403.
 */
class StandInStorage(private val refuse: Set<String> = emptySet()) : AutoCloseable {
    val files = ConcurrentHashMap<String, ByteArray>()
    val headers = ConcurrentHashMap<String, Map<String, String>>()
    private val sessions = AtomicInteger()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/upload/") { ex ->
            val name = ex.requestURI.path.removePrefix("/upload/")
            ex.requestBody.readAllBytes()
            when {
                name in refuse -> ex.sendResponseHeaders(403, -1)
                ex.requestMethod == "POST" -> {
                    headers[name] = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
                    ex.responseHeaders.add("Location", "http://127.0.0.1:${address.port}/session/$name?id=${sessions.incrementAndGet()}")
                    ex.sendResponseHeaders(201, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
            ex.close()
        }
        createContext("/session/") { ex ->
            val name = ex.requestURI.path.removePrefix("/session/")
            val body = ex.requestBody.readAllBytes()
            if (ex.requestMethod == "PUT") {
                files[name] = body
                ex.sendResponseHeaders(200, -1)
            } else ex.sendResponseHeaders(405, -1)
            ex.close()
        }
        start()
    }

    fun upload(name: String) = Upload("http://127.0.0.1:${server.address.port}/upload/$name",
        mapOf("x-goog-resumable" to "start", "Content-Type" to "video/mp4"))

    override fun close() = server.stop(0)
}
