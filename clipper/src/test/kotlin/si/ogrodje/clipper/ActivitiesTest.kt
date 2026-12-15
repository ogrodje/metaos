package si.ogrodje.clipper

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.CanceledFailure
import io.temporal.testing.TestActivityEnvironment
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The worker as MetaOS uses it, in Temporal's test environment: a render of a synthetic recording to a stand-in bucket,
 * its heartbeats, what it refuses and cancelling it; and the camera analysis. No faces: a synthetic picture has none,
 * and no real one is in the repository, so who's framed is the planner's tests' and the spike's (README.md).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ActivitiesTest {
    private val tmp = kotlin.io.path.createTempDirectory("clipper-test").toFile()
    private lateinit var video: File
    private lateinit var env: TestActivityEnvironment
    private lateinit var storage: StandInStorage
    private val beats = CopyOnWriteArrayList<RenderProgress>()

    @BeforeAll
    fun recording() {
        needsFfmpeg()
        // two "cameras" taking turns, 4 s each
        video = syntheticVideo(File(tmp, "episode.mp4"), listOf("testsrc2" to 4.0, "smptehdbars" to 4.0, "testsrc2" to 4.0, "smptehdbars" to 4.0))
    }

    @BeforeEach
    fun start() {
        beats.clear()
        storage = StandInStorage(refuse = setOf("refused.mp4"))
        env = TestActivityEnvironment.newInstance(io.temporal.testing.TestEnvironmentOptions.newBuilder()
            .setWorkflowClientOptions(io.temporal.client.WorkflowClientOptions.newBuilder().setDataConverter(WorkflowsConfig().temporalDataConverter()).build())
            .build())
        env.registerActivitiesImplementations(ClipperActivitiesImpl(ffmpeg, ffprobe, File(tmp, "scratch"), 2))
        env.setActivityHeartbeatListener(RenderProgress::class.java) { beats += it }
    }

    @AfterEach
    fun stop() {
        env.close()
        storage.close()
    }

    @AfterAll
    fun scratchIsEmpty() {
        try {
            if (hasFfmpeg) assertTrue(File(tmp, "scratch").listFiles().orEmpty().isEmpty(), "Each activity deletes its scratch")
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun words(from: Double, to: Double) = generateSequence(from) { it + 0.4 }.takeWhile { it < to - 0.3 }
        .mapIndexed { i, t -> ClipWord(t, t + 0.3, listOf("Zdaj", "pa", "res", "ker", "je", "tako.")[i % 6], if (t < 6) "1" else "2") }.toList()

    private fun request(quality: String, outputs: List<FormatOutput>, spec: ClipSpec = ClipSpec(listOf(listOf(1.0, 11.0)), tight = null,
        style = "BOLD", formats = outputs.map { it.format }, headline = "Bodo otroci spet programirali?", sticker = Sticker("Linux!", "ker"))) =
        RenderRequest("c1", quality, video.absolutePath, spec, words(1.0, 11.0), emptyList(), EpisodeInfo("S05E08", "Poletna vročica", "Ogrodje"), outputs)

    @Test
    fun `a preview is rendered in each format, sent with its grid and cover, and says how far it is`() {
        val acts = env.newActivityStub(ClipperActivities::class.java, ActivityOptionsFor.render)
        val result = acts.render(request("PREVIEW", listOf(
            FormatOutput("VERTICAL", storage.upload("vertical.mp4"), storage.upload("vertical-grid.jpg"), storage.upload("vertical-cover.jpg")),
            FormatOutput("SQUARE", storage.upload("square.mp4"), storage.upload("square-grid.jpg"), storage.upload("square-cover.jpg")),
        )))
        // 10 s and the end card's 1.8 s
        assertEquals(11.8, result.duration, 0.05)
        assertEquals(listOf("VERTICAL" to (540 to 960), "SQUARE" to (540 to 540)), result.formats.map { it.format to (it.width to it.height) })
        assertEquals(setOf("vertical.mp4", "vertical-grid.jpg", "vertical-cover.jpg", "square.mp4", "square-grid.jpg", "square-cover.jpg"), storage.files.keys)
        assertEquals("start", storage.headers.getValue("vertical.mp4")["x-goog-resumable"])
        val mp4 = File(tmp, "vertical.mp4").apply { writeBytes(storage.files.getValue("vertical.mp4")) }
        assertEquals(result.formats[0].size, mp4.length())
        val probe = jacksonObjectMapper().readTree(probeJson(mp4))
        val streams = probe["streams"].associateBy { it["codec_type"].asText() }
        assertEquals(540, streams.getValue("video")["width"].asInt())
        assertEquals("15/1", streams.getValue("video")["avg_frame_rate"].asText())
        assertEquals(48000, streams.getValue("audio")["sample_rate"].asInt())
        assertEquals(11.8, probe["format"]["duration"].asDouble(), 0.1)
        // faststart: the index first
        val bytes = storage.files.getValue("vertical.mp4")
        assertTrue(bytes.find("moov") in 0 until bytes.find("mdat"), "faststart: the index before the media")
        // the grid has all twelve frames: its last tile isn't the grid's grey
        val grid = javax.imageio.ImageIO.read(storage.files.getValue("vertical-grid.jpg").inputStream())
        val tw = (grid.width - 5 * 6) / 4
        val th = (grid.height - 4 * 6) / 3
        val grey = (0 until tw).flatMap { x -> (0 until th).map { y -> grid.getRGB(6 + 3 * (tw + 6) + x, 6 + 2 * (th + 6) + y) } }
            .count { c -> listOf(c shr 16 and 0xFF, c shr 8 and 0xFF, c and 0xFF).all { it in 21..27 } }
        assertTrue(grey < 0.9 * tw * th, "The grid's twelfth frame is missing")
        // no face on a test card: every shot says so
        assertTrue(result.formats.all { f -> f.checks.any { it.kind == "NO FACE" } }, result.formats.toString())
        // its heartbeats: how far it is, as Temporal's SDK sends them, at most every so often
        assertTrue(beats.any { it.percent > 0 && it.stage != "STARTING" }, beats.toString())
        assertTrue(beats.map { it.percent }.zipWithNext().all { (a, b) -> a <= b }, beats.toString())
    }

    @Test
    fun `a final is full size at 30 fps`() {
        val acts = env.newActivityStub(ClipperActivities::class.java, ActivityOptionsFor.render)
        val spec = ClipSpec(listOf(listOf(1.0, 4.0)), tight = null, formats = listOf("SQUARE"), endCard = false)
        val result = acts.render(request("FINAL", listOf(FormatOutput("SQUARE", storage.upload("square.mp4"))), spec))
        assertEquals(1080 to 1080, result.formats[0].width to result.formats[0].height)
        val mp4 = File(tmp, "final.mp4").apply { writeBytes(storage.files.getValue("square.mp4")) }
        val video = jacksonObjectMapper().readTree(probeJson(mp4))["streams"].first { it["codec_type"].asText() == "video" }
        assertEquals("30/1", video["avg_frame_rate"].asText())
        assertEquals(1080, video["height"].asInt())
        assertEquals("high", video["profile"].asText().lowercase())
    }

    @Test
    fun `what it won't do fails for good, as ClipperRefused`() {
        val acts = env.newActivityStub(ClipperActivities::class.java, ActivityOptionsFor.render)
        fun refused(block: () -> Unit): ApplicationFailure {
            val e = assertThrows<ActivityFailure> { block() }
            val cause = e.cause as ApplicationFailure
            assertEquals(CLIPPER_REFUSED, cause.type)
            assertTrue(cause.isNonRetryable)
            return cause
        }
        val out = listOf(FormatOutput("VERTICAL", storage.upload("v.mp4")))
        refused { acts.render(request("PREVIEW", listOf(FormatOutput("LANDSCAPE", storage.upload("v.mp4"))))) }
        refused { acts.render(request("PREVIEW", out, ClipSpec(listOf(listOf(5.0, 2.0))))) }
        val silent = syntheticVideo(File(tmp, "silent.mp4"), listOf("testsrc2" to 2.0), audio = false)
        refused { acts.render(request("PREVIEW", out).copy(sourceUrl = silent.absolutePath)) }
        // an upload Cloud Storage refuses (403, e.g. the signature expired) is the same the next time
        refused { acts.render(request("PREVIEW", listOf(FormatOutput("VERTICAL", storage.upload("refused.mp4"))))) }
    }

    @Test
    fun `a source that isn't there fails so it's tried again`() {
        val acts = env.newActivityStub(ClipperActivities::class.java, ActivityOptionsFor.render)
        val e = assertThrows<ActivityFailure> {
            acts.render(request("PREVIEW", listOf(FormatOutput("VERTICAL", storage.upload("v.mp4")))).copy(sourceUrl = File(tmp, "gone.mp4").absolutePath))
        }
        assertTrue(!(e.cause as ApplicationFailure).isNonRetryable)
    }

    @Test
    fun `cancelled, it stops`() {
        val acts = env.newActivityStub(ClipperActivities::class.java, ActivityOptionsFor.cancellable)
        val pool = Executors.newSingleThreadExecutor()
        val running = pool.submit<RenderResult> {
            acts.render(request("FINAL", listOf(FormatOutput("VERTICAL", storage.upload("v.mp4")), FormatOutput("SQUARE", storage.upload("s.mp4")))))
        }
        val until = System.nanoTime() + 30_000_000_000
        while (beats.none { it.percent > 1 } && System.nanoTime() < until) Thread.sleep(20)
        env.requestCancelActivity()
        val started = System.nanoTime()
        val e = runCatching { running.get(30, TimeUnit.SECONDS) }.exceptionOrNull()
        pool.shutdownNow()
        assertNotNull(e, "A cancelled render doesn't finish")
        assertTrue(generateSequence(e) { it.cause }.any { it is CanceledFailure || it.javaClass.simpleName.contains("Cancel") }, e.toString())
        assertTrue(System.nanoTime() - started < 10_000_000_000, "It stops within seconds")
        assertTrue(storage.files.isEmpty())
    }

    @Test
    fun `the camera analysis finds the angles and sends its contact sheet`() {
        val acts = env.newActivityStub(ClipperActivities::class.java, ActivityOptionsFor.analysis)
        val result = acts.analyseCameras(CameraAnalysisRequest("m1", video.absolutePath, 16.0,
            listOf(SpeakerTurn("1", 0.0, 8.0), SpeakerTurn("2", 8.0, 16.0)), storage.upload("sheet.jpg")))
        assertEquals(1920 to 1080, result.width to result.height)
        assertEquals(listOf("A1", "A2"), result.angles.map { it.id })
        result.angles.forEach { assertEquals(0.5, it.share, 0.1); assertTrue(it.seats.isEmpty()) }
        // the signature classifies the source's frames again, as a render does with it
        val sheet = storage.files.getValue("sheet.jpg")
        assertEquals(0xFF.toByte() to 0xD8.toByte(), sheet[0] to sheet[1])
    }
}

private fun ByteArray.find(box: String): Int {
    val b = box.encodeToByteArray()
    return (0..size - b.size).firstOrNull { i -> b.indices.all { this[i + it] == b[it] } } ?: -1
}

/**
 * MetaOS's options for the clipper's calls (ClipRender.kt), but for a heartbeat timeout of seconds: the SDK sends a
 * heartbeat, and so hears it's cancelled, every 0.8 of it (the worker's own every 10 s, which the test environment
 * doesn't take)
 */
object ActivityOptionsFor {
    val render: io.temporal.activity.ActivityOptions = io.temporal.activity.ActivityOptions.newBuilder()
        .setStartToCloseTimeout(java.time.Duration.ofMinutes(10))
        .setHeartbeatTimeout(java.time.Duration.ofSeconds(3))
        .setRetryOptions(io.temporal.common.RetryOptions.newBuilder().setMaximumAttempts(1).build())
        .build()
    val analysis = render
    val cancellable: io.temporal.activity.ActivityOptions = io.temporal.activity.ActivityOptions.newBuilder(render)
        .setHeartbeatTimeout(java.time.Duration.ofSeconds(1)).build()
}
