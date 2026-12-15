package si.ogrodje.metaos

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.TemporalFailure
import io.temporal.spring.boot.ActivityImpl
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.workflow.CancellationScope
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID

/**
 * What an episode needs for its clips to be made: its video ([mediaId], else its full video), fetched from [source] (a
 * ref list_episode_video_sources gives, VideoSources) when it has none, else from the best guess; and a transcript of
 * it with its words, by [provider] (soniox, which tells speakers apart, when it's null). [episodeId] is its ID or code.
 * Whom it's for, as the audit log names them: [requesterId] and [requester], their Keycloak user ID and username; none
 * for a workflow's own, e.g. an agent's.
 */
data class ClipSourceRequest(
    val episodeId: String,
    val mediaId: String? = null,
    val source: String? = null,
    val provider: String? = null,
    val requesterId: String? = null,
    val requester: String? = null,
)

/** The video clips are cut from, and the transcript with its words they're cut by */
data class ClipSourceResult(val mediaId: String, val transcriptId: String)

/**
 * Makes an episode ready for clips, as a person or a workflow asks (prepare_episode_for_clips, prepareEpisodeForClips;
 * a clip suggestions' workflow as its child): its video, fetched into MetaOS's bucket when it has none
 * ([EpisodeVideoImportWorkflow]), and a transcript of it with its words, transcribed when it has none
 * ([TranscriptionWorkflow]); either that's on already is waited for rather than started again. It answers once both are
 * there, and fails, saying what's missing, when there's no video to fetch or fetching or transcribing it failed.
 * Cancelled, it cancels what it started, not what it found on.
 */
@WorkflowInterface
interface ClipSourceWorkflow {
    @WorkflowMethod
    fun prepare(request: ClipSourceRequest): ClipSourceResult

    companion object {
        fun workflowId(episodeId: Any) = "clip-source-$episodeId"
    }
}

/** Where a clip source's video is: the file, or the fetch of it that's on; and how often to ask how it goes */
data class ClipVideoStep(val episodeId: String, val mediaId: String?, val importId: String?, val started: Boolean, val pollMillis: Long)

/** Where its transcript is: the one there is, or the transcription that's on */
data class ClipTranscriptStep(val transcriptId: String?, val transcriptionId: String?, val started: Boolean)

/** How a fetch or a transcription it waits on is: done, with what it made, or ended otherwise, with why */
data class ClipSourceWait(val on: Boolean, val made: String?, val failure: String?)

@ActivityInterface
interface ClipSourceActivities {
    /** The episode's video, else the fetch of it that's on, else a fetch it starts, from the source asked for or the best */
    fun findClipVideo(request: ClipSourceRequest): ClipVideoStep

    /** How the fetch is: the file it made, once it's done */
    fun clipVideoFetch(importId: String): ClipSourceWait

    /** The video's transcript with its words, else the transcription of it that's on, else one it starts */
    fun findClipTranscript(request: ClipSourceRequest, episodeId: String, mediaId: String): ClipTranscriptStep

    /** How the transcription is: the transcript it made, once it's done */
    fun clipTranscription(transcriptionId: String): ClipSourceWait

    /** Cancels what the workflow started, a fetch or a transcription, if it's still on */
    fun cancelClipSourceWork(importId: String?, transcriptionId: String?)
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class ClipSourceWorkflowImpl : ClipSourceWorkflow {

    private val activities = Workflow.newActivityStub(
        ClipSourceActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(5))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).setDoNotRetry(IllegalArgumentException::class.java.name).build())
            .build(),
    )

    override fun prepare(request: ClipSourceRequest): ClipSourceResult {
        var importId: String? = null
        var transcriptionId: String? = null
        try {
            val video = activities.findClipVideo(request)
            if (video.started) importId = video.importId
            val mediaId = video.mediaId ?: wait(video.pollMillis, "Fetching its video") { activities.clipVideoFetch(checkNotNull(video.importId)) }
            val transcript = activities.findClipTranscript(request, video.episodeId, mediaId)
            if (transcript.started) transcriptionId = transcript.transcriptionId
            val transcriptId = transcript.transcriptId
                ?: wait(video.pollMillis, "Transcribing its video") { activities.clipTranscription(checkNotNull(transcript.transcriptionId)) }
            return ClipSourceResult(mediaId, transcriptId)
        } catch (failed: TemporalFailure) {
            // Cancelled: what it started stops with it, not what someone else did
            if (CancellationScope.current().isCancelRequested && (importId != null || transcriptionId != null)) {
                val started = importId to transcriptionId
                Workflow.newDetachedCancellationScope { activities.cancelClipSourceWork(started.first, started.second) }.run()
            }
            throw failed
        }
    }

    /**
     * Asks how a fetch or a transcription goes until it's ended, on Temporal's timer in between, which holds nothing in
     * MetaOS: at first after [pollMillis], then ever longer, up to twenty times that. Its failure is this one's.
     */
    private fun wait(pollMillis: Long, what: String, check: () -> ClipSourceWait): String {
        var wait = Duration.ofMillis(pollMillis)
        while (true) {
            val now = check()
            if (!now.on) {
                now.made?.let { return it }
                throw ApplicationFailure.newNonRetryableFailure("$what didn't work: ${now.failure ?: "it ended"}", "ClipSourceFailed")
            }
            Workflow.sleep(wait)
            wait = minOf(wait.multipliedBy(3).dividedBy(2), Duration.ofMillis(pollMillis).multipliedBy(20))
        }
    }
}

@Component
@ActivityImpl(taskQueues = [WORKFLOWS_QUEUE])
class ClipSourceActivitiesImpl(
    private val sources: ClipSources,
    private val imports: MediaImports,
    private val transcriptions: Transcriptions,
    private val clips: Clips,
    private val transcripts: TranscriptsRepository,
    @Value("\${metaos.clips.source-poll-every:30s}") private val pollEvery: Duration,
) : ClipSourceActivities {

    private fun requester(request: ClipSourceRequest) = Actor(request.requesterId, request.requester)

    override fun findClipVideo(request: ClipSourceRequest): ClipVideoStep {
        val episode = sources.findEpisode(request.episodeId)
        val episodeId = checkNotNull(episode.id).toString()
        sources.video(episode, request.mediaId?.let(::mediaId))?.let { return ClipVideoStep(episodeId, it.id.toString(), null, false, pollEvery.toMillis()) }
        imports.on(checkNotNull(episode.id))?.let { return ClipVideoStep(episodeId, null, it.id.toString(), false, pollEvery.toMillis()) }
        val started = actingFor(requester(request)) { imports.start(episodeId, request.source, false, requester(request)) }
        return ClipVideoStep(episodeId, null, started.id.toString(), true, pollEvery.toMillis())
    }

    override fun clipVideoFetch(importId: String): ClipSourceWait {
        val job = imports.get(UUID.fromString(importId))
        val made = job.mediaId?.takeIf { job.status == MediaImportStatus.DONE }?.toString()
        return ClipSourceWait(job.status.on, made, job.error ?: "it was cancelled".takeIf { job.status == MediaImportStatus.CANCELLED })
    }

    override fun findClipTranscript(request: ClipSourceRequest, episodeId: String, mediaId: String): ClipTranscriptStep {
        val media = UUID.fromString(mediaId)
        clips.sourceTranscript(media)?.let { return ClipTranscriptStep(it.id.toString(), null, false) }
        sources.transcribing(media)?.let { return ClipTranscriptStep(null, it.id.toString(), false) }
        val started = actingFor(requester(request)) {
            transcriptions.start(episodeId, media, sources.provider(request.provider), null, batch = false, replace = false, requester = requester(request))
        }
        return ClipTranscriptStep(null, started.id.toString(), true)
    }

    override fun clipTranscription(transcriptionId: String): ClipSourceWait {
        val job = transcriptions.get(UUID.fromString(transcriptionId))
        val made = job.transcriptId?.takeIf { job.status == TranscriptionStatus.DONE }
        // Clips are cut by its words' times, which not every provider gives
        if (made != null && (transcripts.findByIdOrNull(made)?.words ?: 0) == 0) return ClipSourceWait(
            false, null, "${job.provider}'s transcript of ${job.mediaName} has no words' times to cut clips by; transcribe it by soniox",
        )
        return ClipSourceWait(job.status.on, made?.toString(), job.error ?: "it was cancelled".takeIf { job.status == TranscriptionStatus.CANCELLED })
    }

    override fun cancelClipSourceWork(importId: String?, transcriptionId: String?) {
        importId?.let { id -> runCatching { if (imports.get(UUID.fromString(id)).status.on) imports.cancel(UUID.fromString(id)) } }
        transcriptionId?.let { id -> runCatching { if (transcriptions.get(UUID.fromString(id)).status.on) transcriptions.cancel(UUID.fromString(id)) } }
    }

    private fun mediaId(value: String) = requireNotNull(value.toUuidOrNull()) { "$value isn't a file's ID" }
}

/**
 * How ready an episode is for clips, as MCP clients get it: its video, the fetch of it, the transcript of it with its
 * words, the transcription of it, and whether MetaOS is on it ([preparing], ClipSourceWorkflow)
 */
data class ClipSourceDto(
    val episodeId: UUID,
    val ready: Boolean,
    val preparing: Boolean,
    val mediaId: UUID?,
    val media: String?,
    val transcriptId: UUID?,
    val fetch: MediaImportDto?,
    val transcription: TranscriptionDto?,
    val missing: String?,
)

/** An episode's clip source as it is: what GraphQL's ClipSource is made of */
data class ClipSourceState(
    val episode: Episode,
    val video: MediaFile?,
    val transcript: Transcript?,
    val fetch: MediaImport?,
    val transcription: Transcription?,
    val preparing: Boolean,
) {
    val ready get() = video != null && transcript != null

    /** What it still needs, in words, while it isn't ready */
    val missing: String?
        get() = when {
            video == null -> "${episode.code ?: "\"${episode.title}\""} has no full video"
            transcript == null -> "${video.name} has no transcript with its words"
            else -> null
        }
}

/**
 * Getting episodes ready for clips (ClipSourceWorkflow), for MCP (prepare_episode_for_clips), GraphQL
 * (prepareEpisodeForClips, clipSource) and the clips' workflows alike: what an episode has of its video and its
 * transcript, and starting what it hasn't, the first step at once, as whoever asks, so what's wrong is said then (no
 * video to fetch, a provider MetaOS hasn't), and the rest in the workflow.
 */
@Component
class ClipSources(
    private val client: ObjectProvider<WorkflowClient>,
    private val episodes: EpisodesRepository,
    private val media: MediaFilesRepository,
    private val transcriptionJobs: TranscriptionsRepository,
    private val transcriptions: Transcriptions,
    private val imports: MediaImports,
    private val importJobs: MediaImportsRepository,
    private val clips: Clips,
) {

    fun findEpisode(ref: String) = requireNotNull(episodes.findByRef(ref)) { "Episode $ref not found" }

    /** The video clips of [episode] are cut from: [mediaId], else its full video; none while it has no full video */
    fun video(episode: Episode, mediaId: UUID?): MediaFile? {
        val files = media.findByEpisodeIdInOrderByUploadedAtAsc(listOf(checkNotNull(episode.id)))
        if (mediaId == null) return files.find { it.kind == MediaKind.FULL_VIDEO }
        val file = requireNotNull(files.find { it.id == mediaId }) { "${episode.code ?: episode.title} has no file $mediaId" }
        require(file.kind.video && file.kind != MediaKind.CLIP) { "${file.name} isn't the episode's video; a clip is made of its full video or a bonus video" }
        return file
    }

    /** A transcription of the file that's on, by any provider */
    fun transcribing(mediaId: UUID): Transcription? =
        transcriptions.providerList().firstNotNullOfOrNull { transcriptionJobs.findByMediaIdAndProviderAndStatusIn(mediaId, it.name, TranscriptionStatus.ON) }
            ?.let { on -> transcriptions.get(checkNotNull(on.id)).takeIf { it.status.on } }

    /** Who transcribes a video for its clips: [asked], else Soniox, which tells speakers apart, else MetaOS's own */
    fun provider(asked: String?): String? =
        asked?.trim()?.lowercase()?.ifEmpty { null } ?: SONIOX.takeIf { soniox -> transcriptions.providerList().any { it.name == soniox } }

    /** How ready [episode] is for clips of [mediaId] (else its full video) */
    fun state(episode: Episode, mediaId: UUID? = null): ClipSourceState {
        val episodeId = checkNotNull(episode.id)
        val video = video(episode, mediaId)
        val fetch = importJobs.findByEpisodeIdInOrderByCreatedAtDesc(listOf(episodeId)).firstOrNull()?.let { imports.get(checkNotNull(it.id)) }
        val transcription = video?.let { file ->
            transcriptionJobs.findByEpisodeIdOrderByCreatedAtDesc(episodeId).firstOrNull { it.mediaId == file.id }?.let { transcriptions.get(checkNotNull(it.id)) }
        }
        return ClipSourceState(episode, video, video?.let { clips.sourceTranscript(checkNotNull(it.id)) }, fetch, transcription, preparing(episodeId))
    }

    // Whether its workflow is on
    private fun preparing(episodeId: UUID): Boolean {
        val workflows = client.ifAvailable ?: return false
        return try {
            workflows.newUntypedWorkflowStub(ClipSourceWorkflow.workflowId(episodeId)).describe().status ==
                WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        } catch (_: WorkflowNotFoundException) {
            false
        }
    }

    /**
     * Gets [ref] ready for clips of [mediaId] (else its full video): fetches its video from [source] (else the best
     * guess) when it has none, and transcribes it by [provider] (else Soniox) when it has no transcript with its words;
     * either that's on already is waited for. The first of them starts now; ClipSourceWorkflow does the rest.
     */
    fun prepare(ref: String, mediaId: UUID?, source: String?, provider: String?): ClipSourceState {
        val workflows = checkNotNull(client.ifAvailable) { "MetaOS runs no workflows (TEMPORAL_ADDRESS), so it can't fetch or transcribe videos" }
        val episode = findEpisode(ref)
        val episodeId = checkNotNull(episode.id)
        val video = video(episode, mediaId)
        if (video == null) {
            if (imports.on(episodeId) == null) imports.start(episodeId.toString(), source, false)
        } else if (clips.sourceTranscript(checkNotNull(video.id)) == null) {
            if (transcribing(checkNotNull(video.id)) == null) transcriptions.start(episodeId.toString(), video.id, provider(provider), null, batch = false, replace = false)
        } else return state(episode, mediaId)

        val jwt = currentJwt()
        val request = ClipSourceRequest(
            episodeId.toString(), mediaId?.toString(), source, provider, jwt?.subject, jwt?.getClaimAsString("preferred_username"),
        )
        val workflow = workflows.newWorkflowStub(
            ClipSourceWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(ClipSourceWorkflow.workflowId(episodeId))
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                .build(),
        )
        // One that's on already goes on: it finds what this one started
        try {
            WorkflowClient.start(workflow::prepare, request)
        } catch (_: WorkflowExecutionAlreadyStarted) {
        }
        return state(episode, mediaId)
    }

    fun dto(state: ClipSourceState): ClipSourceDto = ClipSourceDto(
        checkNotNull(state.episode.id), state.ready, state.preparing, state.video?.id, state.video?.name, state.transcript?.id,
        state.fetch?.let { imports.dtos(listOf(it)).single() }, state.transcription?.let { transcriptions.dtos(listOf(it)).single() },
        state.missing,
    )

    private companion object {
        const val SONIOX = "soniox"
    }
}
