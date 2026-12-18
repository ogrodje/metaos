package si.ogrodje.metaos

import io.temporal.activity.Activity
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.client.WorkflowClient
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.TemporalFailure
import io.temporal.spring.boot.ActivityImpl
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.workflow.Async
import io.temporal.workflow.CancellationScope
import io.temporal.workflow.Promise
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Optional
import java.util.UUID

/** A clip's render, as it was asked for: its previews or finals, of which formats, by whom */
data class RenderOrder(
    val clipId: UUID,
    val mediaId: UUID,
    val quality: ClipQuality,
    val formats: List<ClipFormat>,
    // Who asked for it: their Keycloak user ID and username then
    val requesterId: String?,
    val requester: String?,
    // How often it asks how far the clipper is, and whether the cameras are analysed; how long it waits to try again
    val progressMillis: Long,
    val camerasMillis: Long,
    val retryMillis: Long = FIRST_WAIT.toMillis(),
)

/** A video's camera analysis, as it was asked for */
data class AnalysisOrder(
    val analysisId: UUID,
    val mediaId: UUID,
    val requesterId: String?,
    val requester: String?,
    val retryMillis: Long = FIRST_WAIT.toMillis(),
)

/** What a try at rendering sends where: its request to the clipper, and the uploads of the finals, by their formats */
data class PreparedRender(val renderId: UUID, val request: RenderRequest, val finals: Map<ClipFormat, UUID> = emptyMap())

/** What a try at analysing sends where: its request, and where its contact sheet goes */
data class PreparedAnalysis(val request: CameraAnalysisRequest, val sheetPath: String)

/**
 * A clip's render (Clips.render): the video's cameras analysed first, once a file ([CameraAnalysisWorkflow]); then,
 * at its turn at the clipper (Slots.kt), the clipper renders the formats asked for, which MetaOS keeps: previews in the
 * clip's row, finals as the episode's files. One a clip at a time.
 */
@WorkflowInterface
interface ClipRenderWorkflow : SlotHolder {
    @WorkflowMethod
    fun render(order: RenderOrder)

    companion object {
        fun workflowId(clipId: UUID) = "clip-render-$clipId"
    }
}

/** A video's camera analysis (Clips.analyse), at its turn at the clipper; one a file at a time */
@WorkflowInterface
interface CameraAnalysisWorkflow : SlotHolder {
    @WorkflowMethod
    fun analyse(order: AnalysisOrder)

    companion object {
        fun workflowId(mediaId: UUID) = "clip-cameras-$mediaId"
    }
}

/** MetaOS's side of clips' workflows: what they read and write, as whoever asked */
@ActivityInterface
interface ClipActivities {
    /** The clip's row says [status], with why it failed, while it's on; one that's ended stays as it is */
    fun markClip(clipId: UUID, status: ClipStatus, error: String?)

    /** Its video's camera analysis, asked for unless there's one: how it is */
    fun ensureCameras(order: RenderOrder): CameraAnalysisStatus

    /** How the camera analysis of [mediaId] is now; FAILED once there's none */
    fun camerasStatus(mediaId: UUID): CameraAnalysisStatus

    /** The clip as the clipper renders it, with links to its video and to where each format goes, and it's RENDERING */
    fun prepareRender(order: RenderOrder): PreparedRender

    /** How far the clipper is, from its heartbeat, in the row by tens */
    fun renderProgress(clipId: UUID)

    /** What the clipper made: previews into the clip's row, finals as the episode's files; and it's READY */
    fun saveRender(order: RenderOrder, prepared: PreparedRender, result: RenderResult)

    fun markAnalysis(analysisId: UUID, status: CameraAnalysisStatus, error: String?)

    fun prepareAnalysis(order: AnalysisOrder): PreparedAnalysis

    /** The angles the clipper found, with the seats a person set in the ones before kept; and it's DONE */
    fun saveAnalysis(order: AnalysisOrder, prepared: PreparedAnalysis, result: CameraAnalysisResult)
}

// What trying again won't change: a request that's wrong, e.g. its clip or video removed
private val FINAL = arrayOf(IllegalArgumentException::class.java.name)

private val QUICK: ActivityOptions = ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofMinutes(5))
    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).setDoNotRetry(*FINAL).build())
    .build()

// Finals: ffprobe reads each, and Cloud Storage copies it
private val SAVING: ActivityOptions = ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofMinutes(20))
    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).setDoNotRetry(*FINAL).build())
    .build()

// Only now and then, and it's no matter when it can't say
private val PROGRESS: ActivityOptions = ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofSeconds(30))
    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
    .build()

/**
 * The clipper's work, on its task queue: tried once by Temporal, and again by the workflow (see [attempts]), each try
 * with uploads of its own, as an upload to a path is only ever made once (x-goog-if-generation-match: 0)
 */
private fun clipperCalls(startToClose: Duration): ActivityOptions = ActivityOptions.newBuilder()
    .setTaskQueue(CLIPPER_QUEUE)
    .setStartToCloseTimeout(startToClose)
    .setHeartbeatTimeout(Duration.ofMinutes(2))
    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
    .build()

// Tries at the clipper's work: again after 30 s (metaos.clips.retry-after), then ever later, up to every 10 minutes;
// not what it refuses
private const val TRIES = 5
private val FIRST_WAIT: Duration = Duration.ofSeconds(30)
private val LONGEST_WAIT: Duration = Duration.ofMinutes(10)

/**
 * Waits until [done], or [time] has passed, whichever comes first, and says whether it's [done], as Workflow.await(time,
 * done) does, but on a timer that's never cancelled: when [done] comes first, or the workflow is cancelled, the timer is
 * left to fire, to nothing. Temporal's test server refuses to cancel a timer that fired meanwhile (CancelTimer: "invalid
 * history builder state for action"), which held a render in CI, and with it the clipper's turn; the real server takes it.
 */
internal fun awaitWithin(time: Duration, done: () -> Boolean): Boolean {
    var timer: Promise<Void>? = null
    Workflow.newDetachedCancellationScope { timer = Workflow.newTimer(time) }.run()
    val tick = checkNotNull(timer)
    Workflow.await { done() || tick.isCompleted }
    return done()
}

/**
 * Runs [attempt] till it works, [TRIES] times at most, waiting on Temporal's timer in between, from [firstWait]; not
 * again once it's cancelled or the clipper refused what it was given (ClipperRefused), which trying again won't change
 */
private fun <T> attempts(firstWait: Long, attempt: () -> T): T {
    var wait = Duration.ofMillis(firstWait)
    var tried = 0
    while (true) {
        try {
            return attempt()
        } catch (failure: ActivityFailure) {
            tried++
            val cause = failure.cause as? ApplicationFailure
            val refused = cause != null && (cause.type == CLIPPER_REFUSED || cause.isNonRetryable)
            if (CancellationScope.current().isCancelRequested || refused || tried >= TRIES) throw failure
        }
        Workflow.sleep(wait)
        wait = minOf(wait.multipliedBy(2), LONGEST_WAIT)
    }
}

// What went wrong, as the activity or the clipper said it, without Temporal's wrapping
private fun why(failure: Throwable): String {
    var cause: Throwable? = failure
    while (cause is ActivityFailure) cause = cause.cause
    return ((cause as? ApplicationFailure)?.originalMessage ?: cause?.message ?: failure.message ?: "It failed").take(2000)
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class ClipRenderWorkflowImpl : ClipRenderWorkflow {

    private val granted = mutableSetOf<String>()
    private val quick = Workflow.newActivityStub(ClipActivities::class.java, QUICK)
    private val saving = Workflow.newActivityStub(ClipActivities::class.java, SAVING)
    private val progress = Workflow.newActivityStub(ClipActivities::class.java, PROGRESS)
    private val clipper = Workflow.newActivityStub(ClipperActivities::class.java, clipperCalls(Duration.ofHours(2)))

    override fun granted(resource: String) {
        granted += resource
    }

    override fun render(order: RenderOrder) {
        try {
            cameras(order)
            // A turn at the clipper for its render, not for saving what it made
            val (prepared, result) = withSlot(CLIPPER_SLOT, granted) {
                attempts(order.retryMillis) {
                    val prepared = quick.prepareRender(order)
                    prepared to rendered(order, prepared)
                }
            }
            saving.saveRender(order, prepared, result)
        } catch (failed: TemporalFailure) {
            // Cancelled (also as an activity that was on then, which fails with it), or failed; either way the row says
            // so, and keeps the previews it had
            val cancelled = CancellationScope.current().isCancelRequested
            Workflow.newDetachedCancellationScope {
                if (cancelled) quick.markClip(order.clipId, ClipStatus.CANCELLED, null)
                else quick.markClip(order.clipId, ClipStatus.FAILED, why(failed))
            }.run()
            throw failed
        }
    }

    // The video's cameras, analysed once a file: asked for unless they are, then waited for on Temporal's timer. Without
    // them, should that fail, the clipper keeps the speaker in the middle.
    private fun cameras(order: RenderOrder) {
        var status = quick.ensureCameras(order)
        while (status.on) {
            Workflow.sleep(Duration.ofMillis(order.camerasMillis))
            status = quick.camerasStatus(order.mediaId)
        }
    }

    // The clipper's render, asking how far it is now and then, which the row says by tens
    private fun rendered(order: RenderOrder, prepared: PreparedRender): RenderResult {
        val result = Async.function(clipper::render, prepared.request)
        while (!awaitWithin(Duration.ofMillis(order.progressMillis)) { result.isCompleted }) {
            try {
                progress.renderProgress(order.clipId)
            } catch (_: ActivityFailure) {
                // The next time, then
            }
        }
        return result.get()
    }
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class CameraAnalysisWorkflowImpl : CameraAnalysisWorkflow {

    private val granted = mutableSetOf<String>()
    private val quick = Workflow.newActivityStub(ClipActivities::class.java, QUICK)
    private val clipper = Workflow.newActivityStub(ClipperActivities::class.java, clipperCalls(Duration.ofHours(3)))

    override fun granted(resource: String) {
        granted += resource
    }

    override fun analyse(order: AnalysisOrder) {
        try {
            val (prepared, result) = withSlot(CLIPPER_SLOT, granted) {
                attempts(order.retryMillis) {
                    val prepared = quick.prepareAnalysis(order)
                    prepared to clipper.analyseCameras(prepared.request)
                }
            }
            quick.saveAnalysis(order, prepared, result)
        } catch (failed: TemporalFailure) {
            val cancelled = CancellationScope.current().isCancelRequested
            Workflow.newDetachedCancellationScope {
                if (cancelled) quick.markAnalysis(order.analysisId, CameraAnalysisStatus.CANCELLED, null)
                else quick.markAnalysis(order.analysisId, CameraAnalysisStatus.FAILED, why(failed))
            }.run()
            throw failed
        }
    }
}

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

// How long the clipper has to start sending what it makes, and to read the video, waiting its turn included
private val SIGNED_FOR: Duration = Duration.ofDays(1)

// On with storage alone, as Transcription's are: Spring reads only one @ConditionalOnExpression of a class, so it can't
// be ConditionalOnTemporal too. Only Temporal's worker calls it, and it takes Temporal's client only then.
@Component
@ConditionalOnStorage
@ActivityImpl(taskQueues = [WORKFLOWS_QUEUE])
class ClipActivitiesImpl(
    private val clips: Clips,
    private val repository: ClipsRepository,
    private val analyses: ClipAnalysesRepository,
    private val media: MediaFilesRepository,
    private val mediaFiles: MediaFiles,
    private val episodes: EpisodesRepository,
    private val transcripts: TranscriptsRepository,
    private val transcriptions: Transcriptions,
    private val storage: Storage,
    private val workflowClient: ObjectProvider<WorkflowClient>,
    transactionManager: PlatformTransactionManager,
) : ClipActivities {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    // The clip's row, changed as whoever asked for its render, in the audit log
    private fun changing(id: UUID, change: (Clip) -> Unit) {
        val clip = repository.findByIdOrNull(id) ?: return
        actingFor(Actor(clip.requesterId, clip.requester)) {
            transaction.executeWithoutResult {
                // Use the same lock as accept and remove. A late render must never undo either change.
                val current = repository.lock(id) ?: return@executeWithoutResult
                change(current)
                repository.flush()
            }
        }
    }

    private fun <T> changingAnalysis(id: UUID, change: (ClipAnalysis) -> T): T? {
        val analysis = analyses.findByIdOrNull(id) ?: return null
        return actingFor(Actor(analysis.requesterId, analysis.requester)) {
            transaction.execute { change(checkNotNull(analyses.findByIdOrNull(id))).also { analyses.flush() } }
        }
    }

    private fun upload(path: String, contentType: String): Upload =
        storage.uploadUrl(path, contentType, SIGNED_FOR).let { Upload(it.url.toString(), it.headers) }

    override fun markClip(clipId: UUID, status: ClipStatus, error: String?) {
        changing(clipId) { clip ->
            // One that's ended stays as it ended
            if (clip.status.on) {
                clip.status = status
                clip.error = error
                if (!status.on) {
                    clip.percent = null
                    clip.renderedAt = now()
                }
            }
        }
    }

    override fun ensureCameras(order: RenderOrder): CameraAnalysisStatus {
        val file = requireNotNull(media.findByIdOrNull(order.mediaId)) { "The video ${order.mediaId} was removed" }
        val actor = Actor(order.requesterId, order.requester)
        return actingFor(actor) { checkNotNull(transaction.execute { clips.requestAnalysis(file, false, actor).status }) }
    }

    override fun camerasStatus(mediaId: UUID): CameraAnalysisStatus = clips.analysis(mediaId)?.status ?: CameraAnalysisStatus.FAILED

    override fun prepareRender(order: RenderOrder): PreparedRender {
        val clip = requireNotNull(repository.findByIdOrNull(order.clipId)) { "The clip ${order.clipId} was removed" }
        val file = requireNotNull(media.findByIdOrNull(clip.mediaId)) { "${clip.mediaName} was removed, so the clip can't be rendered" }
        val episode = requireNotNull(episodes.findByIdOrNull(clip.episodeId)) { "The clip's episode was deleted" }
        val transcript = requireNotNull(clips.transcriptOf(clip)) { "${clip.mediaName} has no transcript to cut the clip by" }
        val spec = clips.spec(clip)
        val angles = analyses.findByMediaId(clip.mediaId)?.takeIf { it.status == CameraAnalysisStatus.DONE }
            ?.let(clips::anglesWithPeople).orEmpty()
        val people = transcriptions.speakers(transcript).mapNotNull { speaker -> speaker.name?.let { speaker.label to it } }.toMap()

        // Previews under the render's own ID, as uploads never overwrite; finals as uploads, which become the episode's files
        val renderId = UUID.randomUUID()
        val finals = mutableMapOf<ClipFormat, UUID>()
        val outputs = order.formats.map { format ->
            if (order.quality == ClipQuality.PREVIEW) {
                val folder = "clips/${order.clipId}/$renderId/${format.name}"
                FormatOutput(
                    format.name, upload("$folder/preview.mp4", "video/mp4"), upload("$folder/grid.jpg", "image/jpeg"),
                    upload("$folder/cover.jpg", "image/jpeg"),
                )
            } else {
                val id = UUID.randomUUID().also { finals[format] = it }
                FormatOutput(format.name, upload(uploadPath(id), "video/mp4"), null, null)
            }
        }
        val request = RenderRequest(
            clipId = order.clipId.toString(),
            quality = order.quality.name,
            sourceUrl = storage.downloadUrl(file.path, SIGNED_FOR).toString(),
            spec = spec.forClipper(),
            words = clips.wordsAround(transcriptions.content(transcript), spec.pieces),
            angles = angles,
            episode = EpisodeInfo(episode.code, episode.title, episode.show?.name, people),
            outputs = outputs,
        )
        changing(order.clipId) { it.status = ClipStatus.RENDERING; it.percent = 0 }
        return PreparedRender(renderId, request, finals)
    }

    override fun renderProgress(clipId: UUID) {
        val info = Activity.getExecutionContext().info
        val client = workflowClient.getObject()
        val described = client.workflowServiceStubs.blockingStub().describeWorkflowExecution(
            DescribeWorkflowExecutionRequest.newBuilder()
                .setNamespace(info.namespace)
                .setExecution(WorkflowExecution.newBuilder().setWorkflowId(info.workflowId).setRunId(checkNotNull(info.runId)))
                .build()
        )
        val pending = described.pendingActivitiesList.find { it.activityType.name == "RenderClip" } ?: return
        if (!pending.hasHeartbeatDetails()) return
        val said = client.options.dataConverter.fromPayloads(
            0, Optional.of(pending.heartbeatDetails), RenderProgress::class.java, RenderProgress::class.java,
        ) ?: return
        // By tens, so the row changes, and the pages with it, only now and then
        val percent = said.percent.coerceIn(0, 100) / 10 * 10
        if (repository.findByIdOrNull(clipId)?.let { it.status == ClipStatus.RENDERING && it.percent != percent } == true) {
            changing(clipId) { if (it.status == ClipStatus.RENDERING) it.percent = percent }
        }
    }

    private fun severity(said: String) = ClipCheckSeverity.entries.find { it.name.equals(said, ignoreCase = true) } ?: ClipCheckSeverity.NOTE

    private fun format(said: String) = requireNotNull(ClipFormat.entries.find { it.name.equals(said, ignoreCase = true) }) {
        "The clipper rendered a format MetaOS doesn't know: $said"
    }

    override fun saveRender(order: RenderOrder, prepared: PreparedRender, result: RenderResult) {
        val clip = requireNotNull(repository.findByIdOrNull(order.clipId)) { "The clip ${order.clipId} was removed" }
        val rendered = result.formats.associateBy { format(it.format) }
        val checks = clips.checks(clip).filter { it.format !in rendered.keys } + rendered.flatMap { (format, made) ->
            made.checks.map { ClipCheckData(format, it.kind, severity(it.severity), it.at, it.message) }
        }
        val previews = if (order.quality == ClipQuality.PREVIEW) {
            clips.previews(clip).filter { it.format !in rendered.keys } + rendered.map { (format, made) ->
                val folder = "clips/${order.clipId}/${prepared.renderId}/${format.name}"
                ClipPreviewData(
                    format, prepared.renderId, made.width, made.height, made.size, "$folder/preview.mp4",
                    "$folder/grid.jpg".takeIf { storage.file(it) != null }, "$folder/cover.jpg".takeIf { storage.file(it) != null },
                )
            }
        } else {
            val episode = episodes.findByIdOrNull(clip.episodeId)
            val actor = Actor(clip.requesterId, clip.requester)
            for (format in rendered.keys) {
                val upload = checkNotNull(prepared.finals[format]) { "The clipper rendered ${format.name}, which wasn't asked for" }
                actingFor(actor) {
                    mediaFiles.addClipFinal(
                        checkNotNull(clip.id), clip.episodeId, format, upload, clipFileName(episode?.code, clip.title, format), clip.title, actor,
                    )
                }
            }
            null
        }
        changing(order.clipId) {
            if (previews != null) {
                it.previewsJson = clips.write(previews.sortedBy { preview -> preview.format })
                it.renderId = prepared.renderId
            }
            it.checksJson = clips.write(checks)
            it.duration = result.duration
            if (it.status.on) {
                it.status = ClipStatus.READY
                it.error = null
            }
            it.percent = null
            it.renderedAt = now()
        }
    }

    override fun markAnalysis(analysisId: UUID, status: CameraAnalysisStatus, error: String?) {
        changingAnalysis(analysisId) { analysis ->
            if (analysis.status.on) {
                analysis.status = status
                analysis.error = error
                if (!status.on) analysis.endedAt = now()
            }
        }
    }

    override fun prepareAnalysis(order: AnalysisOrder): PreparedAnalysis {
        val analysis = requireNotNull(analyses.findByIdOrNull(order.analysisId)) { "The camera analysis ${order.analysisId} is gone" }
        val file = requireNotNull(media.findByIdOrNull(analysis.mediaId)) { "${analysis.mediaName} was removed" }
        val duration = requireNotNull(file.info.duration) { "ffprobe didn't say how long ${file.name} is" }
        // Who spoke when, where the transcript tells them apart
        val turns = analysis.transcriptId?.let { transcripts.findByIdOrNull(it) }?.let { transcriptions.content(it) }?.segments.orEmpty()
            .mapNotNull { segment -> segment.speaker?.let { SpeakerTurn(it, segment.start, segment.end) } }
        // Under a path of its own each try, as uploads never overwrite
        val sheetPath = "clips/cameras/${file.id}/${UUID.randomUUID()}/sheet.jpg"
        changingAnalysis(order.analysisId) {
            if (it.status.on) {
                it.status = CameraAnalysisStatus.ANALYSING
                it.startedAt = now()
            }
        }
        val request = CameraAnalysisRequest(
            mediaId = checkNotNull(file.id).toString(),
            sourceUrl = storage.downloadUrl(file.path, SIGNED_FOR).toString(),
            duration = duration,
            turns = turns,
            sheet = upload(sheetPath, "image/jpeg"),
        )
        return PreparedAnalysis(request, sheetPath)
    }

    override fun saveAnalysis(order: AnalysisOrder, prepared: PreparedAnalysis, result: CameraAnalysisResult) {
        changingAnalysis(order.analysisId) { analysis ->
            // Who sits in a seat goes by its speaker, unless a person said otherwise, which is kept
            val found = result.angles.map { angle -> angle.copy(seats = angle.seats.map { it.copy(personId = null, manual = false) }) }
            analysis.anglesJson = clips.write(keepManualSeats(clips.angles(analysis), found))
            analysis.width = result.width
            analysis.height = result.height
            analysis.sheetPath = prepared.sheetPath.takeIf { storage.file(it) != null } ?: analysis.sheetPath
            if (analysis.status.on) {
                analysis.status = CameraAnalysisStatus.DONE
                analysis.error = null
            }
            analysis.endedAt = now()
        }
        logger.info("Analysed the cameras of {}: {} angles", order.mediaId, result.angles.size)
    }
}
