package si.ogrodje.metaos

import io.micrometer.core.instrument.MeterRegistry
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import io.temporal.api.enums.v1.TaskQueueType
import io.temporal.api.taskqueue.v1.TaskQueue
import io.temporal.api.workflowservice.v1.DescribeTaskQueueRequest
import io.temporal.client.WorkflowClient
import org.springframework.stereotype.Component

/** The task queue the clipper works on (clipper/, its own ClipperActivities): analysing videos' cameras, rendering clips */
const val CLIPPER_QUEUE = "clipper"

/** Renders and analyses take turns, whoever asks for them (Slots.kt, metaos.slots.clipper): one at a time, to begin with */
const val CLIPPER_SLOT = "clipper"

/** What the clipper refuses, which trying again won't change: no words in the pieces, a source ffmpeg can't read, ... */
const val CLIPPER_REFUSED = "ClipperRefused"

/**
 * The clipper's activities, which it works on, on [CLIPPER_QUEUE]: it has the same interface by the same name, with its
 * own types of the same shape (as the scrapers' ScraperActivities). It reads the source through a URL MetaOS signs and
 * sends what it makes to the uploads MetaOS starts; it knows nothing else, and MetaOS keeps what it made.
 */
@ActivityInterface
interface ClipperActivities {
    @ActivityMethod(name = "AnalyseCameras")
    fun analyseCameras(request: CameraAnalysisRequest): CameraAnalysisResult

    @ActivityMethod(name = "RenderClip")
    fun render(request: RenderRequest): RenderResult
}

/**
 * Where the clipper sends a file: a signed resumable upload, as the browser does (fe/src/resumable.ts): POST to [url]
 * with [headers] and no body, which answers 201 with a Location, the session; then PUT the whole file there. Made by
 * Storage.uploadUrl (x-goog-if-generation-match: 0, so each upload is to a new path).
 */
data class Upload(val url: String, val headers: Map<String, String>)

/** Who spoke when, in the source's seconds: the transcript's stretches */
data class SpeakerTurn(val speaker: String, val start: Double, val end: Double)

data class CameraAnalysisRequest(
    val mediaId: String,
    // A signed GET of the source video, for a day
    val sourceUrl: String,
    // Seconds
    val duration: Double,
    // None when there's no transcript that tells speakers apart
    val turns: List<SpeakerTurn>,
    // The contact sheet, image/jpeg
    val sheet: Upload,
)

data class CameraAnalysisResult(val width: Int, val height: Int, val angles: List<CameraAngle>)

/** One of a video's camera angles: "A1", "A2", ..., by its share of the video's time, the largest first */
data class CameraAngle(
    val id: String,
    // 0..1
    val share: Double,
    // The clipper's own fingerprint of the angle; MetaOS keeps it and hands it back
    val signature: List<Double> = emptyList(),
    val seats: List<Seat> = emptyList(),
)

/**
 * Where a face usually is in an angle, 1.. left to right: its box, as fractions of the frame; the transcript's speaker
 * matched to it, and how sure the clipper was; the person who sits there, which MetaOS fills in (the speaker's named
 * person, or one set by hand: [manual], which analysing again keeps)
 */
data class Seat(
    val id: Int,
    val x: Double,
    val y: Double,
    val w: Double,
    val h: Double,
    val speaker: String? = null,
    val confidence: Double? = null,
    val personId: String? = null,
    val manual: Boolean = false,
)

data class RenderRequest(
    val clipId: String,
    // PREVIEW or FINAL
    val quality: String,
    // A signed GET of the source video, for a day
    val sourceUrl: String,
    val spec: ClipSpec,
    // The transcript's words from 2 s before each of the spec's pieces to 2 s after it (WORDS_AROUND), in the
    // source's seconds, its fixes NOT applied
    val words: List<ClipWord>,
    // The camera analysis, with personId filled in; none when there's none
    val angles: List<CameraAngle>,
    // For the end card
    val episode: EpisodeInfo,
    // One a format to render
    val outputs: List<FormatOutput>,
)

/** A clip as the clipper renders it, from the clip's own spec (ClipSpecData) */
data class ClipSpec(
    // [[start, end], ...], the source's seconds, ascending, not overlapping
    val pieces: List<List<Double>>,
    // Pauses longer than this are cut; null keeps them
    val tight: Double? = 0.45,
    // CHILL or BOLD
    val style: String = "CHILL",
    // VERTICAL (1080 × 1920) or SQUARE (1080 × 1080)
    val formats: List<String> = listOf("VERTICAL"),
    val headline: String? = null,
    // BOLD's
    val sticker: Sticker? = null,
    // A speaker label or a person's ID to keep on screen throughout; null for whoever speaks
    val focus: String? = null,
    // Who's on screen from..to (the source's seconds), rather than whoever speaks
    val who: List<WhoSpan> = emptyList(),
    // Spelling: a word (whatever its case) to how it's written
    val fixes: Map<String, String> = emptyMap(),
    val endCard: Boolean = true,
)

/** Shown when [word] is said, else from the start */
data class Sticker(val text: String, val word: String? = null)

data class WhoSpan(val from: Double, val to: Double, val person: String? = null, val speaker: String? = null)

/** A word as it was said, from [start] to [end] in the source's seconds, by [speaker] (a label) where it's told */
data class ClipWord(val start: Double, val end: Double, val text: String, val speaker: String?)

/** What the end card says: the episode's code, title and show, and its speakers' names by their labels */
data class EpisodeInfo(val code: String?, val title: String, val show: String?, val people: Map<String, String> = emptyMap())

/** Where a format goes: its video, and for a preview its grid (a frame a second) and cover */
data class FormatOutput(val format: String, val video: Upload, val grid: Upload?, val cover: Upload?)

data class RenderResult(val duration: Double, val formats: List<FormatResult>)

data class FormatResult(val format: String, val width: Int, val height: Int, val size: Long, val checks: List<ClipCheck>)

/** What the clipper's checks found: an ISSUE or a NOTE, at a time in the clip (seconds), where it has one */
data class ClipCheck(val kind: String, val severity: String, val at: Double?, val message: String)

/** A render's heartbeat, at least every 10 s, which MetaOS reads (a workflow's pending activity) to say how far it is */
data class RenderProgress(val percent: Int, val stage: String)

/**
 * Whether a clipper works on its task queue, every hour, as MetaOS's other connections are checked: it polls Temporal
 * for work all the time, so Temporal knows it while it's there (DescribeTaskQueue's pollers)
 */
@Component
@ConditionalOnTemporal
class ClipperHealthIndicator(private val client: WorkflowClient, registry: MeterRegistry) :
    ConnectionHealthIndicator("clipper", registry) {
    override fun probe(): Pair<String, String> {
        val pollers = client.workflowServiceStubs.blockingStub().describeTaskQueue(
            DescribeTaskQueueRequest.newBuilder()
                .setNamespace(client.options.namespace)
                .setTaskQueue(TaskQueue.newBuilder().setName(CLIPPER_QUEUE))
                .setTaskQueueType(TaskQueueType.TASK_QUEUE_TYPE_ACTIVITY)
                .build()
        ).pollersList
        check(pollers.isNotEmpty()) { "No clipper polls task queue $CLIPPER_QUEUE: it renders nothing until one does" }
        return "pollers" to pollers.joinToString { it.identity }
    }
}
