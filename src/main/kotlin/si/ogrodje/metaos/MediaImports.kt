package si.ogrodje.metaos

import io.temporal.activity.Activity
import io.temporal.activity.ActivityInterface
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.activity.ActivityOptions
import io.temporal.client.ActivityCanceledException
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.TemporalFailure
import io.temporal.spring.boot.ActivityImpl
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.workflow.CancellationScope
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import jakarta.persistence.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.util.unit.DataSize
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

/** Fetching videos takes turns, whoever asks (Slots.kt, metaos.slots.imports), as each is gigabytes through MetaOS */
const val IMPORTS_SLOT = "imports"

/**
 * How far fetching a video is: waiting for Google's export of the channel, where its video on YouTube isn't in one yet;
 * waiting for its turn, being sent to the bucket, ffprobe reading it; then how it ended
 */
enum class MediaImportStatus {
    EXPORTING, QUEUED, FETCHING, PROBING, DONE, FAILED, CANCELLED;

    /** Still on: waiting for the export or its turn, being fetched, or being read */
    val on get() = this in ON

    companion object {
        val ON = setOf(EXPORTING, QUEUED, FETCHING, PROBING)
    }
}

/**
 * An episode's full video being fetched into MetaOS's bucket (V52__media_imports.sql) from where it already is, one of
 * its [VideoSources], from when it's asked for till it's the episode's file, failed or was cancelled, as its workflow
 * goes ([EpisodeVideoImportWorkflow]), which keeps this up to date, for MetaOS's pages and tools, and what was fetched
 * when, from where, by whom. The episode and the file it made are linked by ID, as transcriptions' are.
 */
@Entity
@Table(name = "media_imports")
class MediaImport(
    @Column(name = "episode_id", nullable = false) val episodeId: UUID,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    val sourceKind: VideoSourceKind,
    // A video Google is to export goes by its title till then, then by its file's name (VideoSources.exported)
    @Column(nullable = false, columnDefinition = "text") var sourceName: String,
    @Column(nullable = false, columnDefinition = "text") val sourceRef: String,
    @Column(columnDefinition = "text") val sourceWhere: String?,
    @Column(nullable = false) val replace: Boolean,
    @Column(nullable = false, columnDefinition = "text") val workflowId: String,
    // Who asked for it: their Keycloak user ID and username then
    @Column(columnDefinition = "text") val requesterId: String?,
    @Column(columnDefinition = "text") val requester: String?,
) {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    var status: MediaImportStatus = MediaImportStatus.QUEUED

    // How big the file is, once it's known, how much of it is in the bucket, and that by tens
    var size: Long? = null
    var bytes: Long? = null
    var percent: Int? = null

    @Column(columnDefinition = "text") var error: String? = null

    // The file it made, once it's the episode's
    @Column(name = "media_id") var mediaId: UUID? = null

    @Column(nullable = false) val createdAt: OffsetDateTime = now()
    var startedAt: OffsetDateTime? = null
    var finishedAt: OffsetDateTime? = null

    override fun equals(other: Any?) = this === other || (other is MediaImport && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "MediaImport(id=$id, episodeId=$episodeId, source=$sourceRef, status=$status)"
}

interface MediaImportsRepository : JpaRepository<MediaImport, UUID> {
    fun findByEpisodeIdInOrderByCreatedAtDesc(episodeIds: Collection<UUID>): List<MediaImport>
    fun findByStatusInOrderByCreatedAtDesc(statuses: Collection<MediaImportStatus>, page: Pageable): List<MediaImport>
    fun findByEpisodeIdAndStatusIn(episodeId: UUID, statuses: Collection<MediaImportStatus>): MediaImport?

    /** Ends one that's still on, as [status], and says so; not one that's ended meanwhile */
    @Modifying
    @Transactional
    @Query(
        "update MediaImport i set i.status = :status, i.error = :error, i.percent = null, i.finishedAt = :at " +
            "where i.id = :id and i.status in :on"
    )
    fun endIfOn(id: UUID, status: MediaImportStatus, error: String?, at: OffsetDateTime, on: Collection<MediaImportStatus> = MediaImportStatus.ON): Int
}

/**
 * What a fetch's workflow keeps: its row, which has the rest, and how long it waits before trying a broken one again.
 * With [export], its video on YouTube is in no export that can be fetched from yet: it waits for Google's, asking how
 * it's going after [exportPollMillis], then ever less often, up to every [exportPollAtMostMillis].
 */
data class MediaImportRequest(
    val importId: UUID,
    val retryMillis: Long = Duration.ofMinutes(1).toMillis(),
    val export: Boolean = false,
    val exportPollMillis: Long = Duration.ofMinutes(1).toMillis(),
    val exportPollAtMostMillis: Long = Duration.ofMinutes(10).toMillis(),
)

/** Whether a fetch's video is in an export that can be fetched from yet, and else when MetaOS may ask Google for one, if it has to wait */
data class ExportWait(val ready: Boolean, val askAtMillis: Long? = null)

/**
 * Where a fetch is, kept with each chunk: the upload it's sending to ([upload], its place in the bucket's uploads/),
 * its resumable session there, how big the file is and how much the bucket had
 */
data class MediaImportProgress(val upload: UUID, val session: String? = null, val size: Long = 0, val sent: Long = 0)

/**
 * Fetches an episode's full video into MetaOS's private bucket from where it is (VideoSources: a file in its Dropbox or
 * Koofr folders, or its video on YouTube in Google's export of the channel), then makes it the episode's full video
 * (MediaFiles, which has ffprobe read it), which Temporal runs to its end through restarts and deploys: the file goes
 * through MetaOS's memory in chunks, never onto its disk, as a resumable upload, and a try that broke off goes on from
 * where the bucket has it. A video on YouTube that no export has yet waits for one first, holding nothing, which it asks
 * Google for when none is on and Google allows another (one a day, YouTubeExports). Its ID is the episode's
 * ([workflowId]), so an episode's video is fetched once at a time; fetches take turns ([IMPORTS_SLOT]). It answers with
 * the file's ID. Cancelled, it stops, not the export; the part that was sent goes with its session.
 */
@WorkflowInterface
interface EpisodeVideoImportWorkflow : SlotHolder {
    @WorkflowMethod
    fun fetch(request: MediaImportRequest): String

    companion object {
        fun workflowId(episodeId: Any) = "import-video-$episodeId"
    }
}

@ActivityInterface
interface MediaImportActivities {
    /** The fetch's row says it's [status], and, failed, why */
    fun markImport(importId: UUID, status: MediaImportStatus, error: String?)

    /**
     * Whether its video is in an export that can be fetched from now; else it asks Google for one, unless one's on or
     * Google allows none yet, and says when it may. It fails once an export asked for since it started was read without
     * it, failed or expired, as waiting for another wouldn't help.
     */
    fun awaitExport(importId: UUID): ExportWait

    /** Sends the file to the bucket, chunk by chunk, saying it's alive with each, and answers with the upload it's in */
    fun fetchVideo(importId: UUID): UUID

    /** Makes the upload the episode's full video (ffprobe reads it first), and answers with the file's ID */
    fun keepFetchedVideo(importId: UUID, upload: UUID): String

    /** The row says it's done, with the file it made */
    fun finishImport(importId: UUID, mediaId: String)
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class EpisodeVideoImportWorkflowImpl : EpisodeVideoImportWorkflow {

    private val granted = mutableSetOf<String>()

    private val quick = Workflow.newActivityStub(
        MediaImportActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(5))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).setDoNotRetry(*FINAL).build())
            .build(),
    )

    override fun granted(resource: String) {
        granted += resource
    }

    override fun fetch(request: MediaImportRequest): String {
        val id = request.importId
        // The file itself: hours for tens of gigabytes, alive with each chunk, so one whose worker went away (a deploy)
        // is noticed in minutes and goes on from the chunk the bucket has. Tried again ever later, for a day.
        val fetching = Workflow.newActivityStub(
            MediaImportActivities::class.java,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofHours(12))
                .setHeartbeatTimeout(Duration.ofMinutes(10))
                .setScheduleToCloseTimeout(Duration.ofHours(26))
                .setRetryOptions(
                    RetryOptions.newBuilder()
                        .setInitialInterval(Duration.ofMillis(request.retryMillis)).setBackoffCoefficient(2.0)
                        .setMaximumInterval(Duration.ofMillis(request.retryMillis).multipliedBy(30))
                        .setMaximumAttempts(0).setDoNotRetry(*FINAL).build()
                )
                .build(),
        )
        // ffprobe reading it over the bucket's signed URL, then copying it inside the bucket
        val keeping = Workflow.newActivityStub(
            MediaImportActivities::class.java,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(30))
                .setRetryOptions(
                    RetryOptions.newBuilder().setInitialInterval(Duration.ofMillis(request.retryMillis))
                        .setMaximumAttempts(5).setDoNotRetry(*FINAL).build()
                )
                .build(),
        )
        try {
            if (request.export) {
                var wait = request.exportPollMillis
                while (true) {
                    val now = quick.awaitExport(id)
                    if (now.ready) break
                    // Till Google allows another, if that's sooner: someone may export the channel's videos meanwhile
                    val until = now.askAtMillis?.let { maxOf(it - Workflow.currentTimeMillis(), 0) + 1000 }
                    Workflow.sleep(Duration.ofMillis(minOf(until ?: wait, wait)))
                    wait = minOf(wait * 2, request.exportPollAtMostMillis)
                }
                quick.markImport(id, MediaImportStatus.QUEUED, null)
            }
            val upload = withSlot(IMPORTS_SLOT, granted) {
                quick.markImport(id, MediaImportStatus.FETCHING, null)
                fetching.fetchVideo(id)
            }
            quick.markImport(id, MediaImportStatus.PROBING, null)
            val mediaId = keeping.keepFetchedVideo(id, upload)
            quick.finishImport(id, mediaId)
            return mediaId
        } catch (failed: TemporalFailure) {
            // Cancelled (also as an activity that was on then, which fails with it), or failed; either way the row says so
            val cancelled = CancellationScope.current().isCancelRequested
            Workflow.newDetachedCancellationScope {
                if (cancelled) quick.markImport(id, MediaImportStatus.CANCELLED, null)
                else quick.markImport(id, MediaImportStatus.FAILED, why(failed))
            }.run()
            throw failed
        }
    }

    private companion object {
        // What trying again won't change: a request that's wrong, e.g. a file that's gone or isn't a video
        val FINAL = arrayOf(IllegalArgumentException::class.java.name)
    }
}

// What went wrong, as the activity said it, without Temporal's wrapping
private fun why(failure: Throwable): String {
    var cause: Throwable? = failure
    while (cause is ActivityFailure || cause is io.temporal.failure.ChildWorkflowFailure) cause = cause.cause
    return ((cause as? ApplicationFailure)?.originalMessage ?: cause?.message ?: failure.message ?: "It failed").take(2000)
}

/**
 * Resumable uploads into MetaOS's private bucket from MetaOS itself, a chunk at a time, e.g. a video it fetches
 * (MediaImports): a session the bucket keeps for a week, which says how much it has, so a try that broke off goes on
 */
interface BucketUploads {
    /** A session for a new file at [path], of [contentType] and [size] bytes */
    fun start(path: String, contentType: String, size: Long): String

    /** How much of its file the session has: all of it once it's complete; null once the bucket let it go */
    fun received(session: String, size: Long): Long?

    /**
     * Sends [length] bytes of [chunk], those of the file from [offset] on, a multiple of 256 KiB of them but for the
     * file's last, and answers how much the session has then, which may be less than was sent
     */
    fun send(session: String, offset: Long, chunk: ByteArray, length: Int, size: Long): Long

    /** Ends a session, and what it had goes */
    fun cancel(session: String)
}

/** Thrown where the bucket no longer has an upload's session, so the file goes again in a new one */
class UploadSessionGone(message: String) : IOException(message)

/**
 * Cloud Storage's resumable uploads, through its XML API: a session started at a URL MetaOS signs (Storage.uploadUrl,
 * which only makes a new file), then the file's bytes in chunks, each saying where in the file it is
 */
@Component
@ConditionalOnStorage
class GoogleBucketUploads(private val storage: Storage) : BucketUploads {

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    private fun send(request: HttpRequest.Builder): HttpResponse<String> = try {
        http.send(request.timeout(Duration.ofMinutes(5)).build(), HttpResponse.BodyHandlers.ofString())
    } catch (e: IOException) {
        throw IOException("Cloud Storage couldn't be reached: ${e.message ?: e.javaClass.simpleName}", e)
    }

    override fun start(path: String, contentType: String, size: Long): String {
        val signed = storage.uploadUrl(path, contentType, Duration.ofHours(1))
        val request = HttpRequest.newBuilder(signed.url.toURI()).POST(HttpRequest.BodyPublishers.noBody())
        signed.headers.forEach { (name, value) -> request.header(name, value) }
        val response = send(request)
        if (response.statusCode() !in 200..201) throw IOException("Cloud Storage didn't start the upload: ${response.statusCode()} ${response.body().take(500)}")
        return response.headers().firstValue("Location").orElseThrow { IOException("Cloud Storage started the upload without saying where it is") }
    }

    override fun received(session: String, size: Long): Long? = try {
        progress(HttpRequest.newBuilder(URI(session)).header("Content-Range", "bytes */$size").PUT(HttpRequest.BodyPublishers.noBody()), size)
    } catch (_: UploadSessionGone) {
        null
    }

    override fun send(session: String, offset: Long, chunk: ByteArray, length: Int, size: Long): Long {
        require(length > 0) { "Nothing to send from $offset on" }
        return progress(
            HttpRequest.newBuilder(URI(session))
                .header("Content-Range", "bytes $offset-${offset + length - 1}/$size")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(chunk, 0, length)),
            size,
        )
    }

    // 308 while it wants more, with what it has in Range (bytes=0-<last>); 200 or 201 once it has it all
    private fun progress(request: HttpRequest.Builder, size: Long): Long {
        val response = send(request)
        return when (response.statusCode()) {
            200, 201 -> size
            308 -> response.headers().firstValue("Range").map { it.substringAfterLast('-').toLong() + 1 }.orElse(0)
            404, 410 -> throw UploadSessionGone("Cloud Storage no longer has the upload's session")
            else -> throw IOException("Cloud Storage answered ${response.statusCode()}: ${response.body().take(500)}")
        }
    }

    // It answers 499 once it's cancelled; one it doesn't have is gone already
    override fun cancel(session: String) {
        send(HttpRequest.newBuilder(URI(session)).DELETE())
    }
}

@Component
@ConditionalOnStorage
@ActivityImpl(taskQueues = [WORKFLOWS_QUEUE])
class MediaImportActivitiesImpl(
    private val storage: Storage,
    private val uploads: BucketUploads,
    private val sources: VideoSources,
    private val mediaFiles: MediaFiles,
    private val jobs: MediaImportsRepository,
    private val episodes: EpisodesRepository,
    private val exports: YouTubeExports,
    @Value("\${metaos.imports.chunk:16MB}") chunk: DataSize,
    transactionManager: PlatformTransactionManager,
) : MediaImportActivities {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    // A multiple of 256 KiB, as Cloud Storage wants every chunk but the last; in memory once, while it's sent
    private val chunkBytes = (chunk.toBytes() / QUANTUM * QUANTUM).coerceIn(QUANTUM, 64L * 1024 * 1024).toInt()

    private fun job(id: UUID) = requireNotNull(jobs.findByIdOrNull(id)) { "The fetch $id is gone" }

    // The fetch's row, changed as whoever asked for it, in the audit log
    private fun <T> changing(id: UUID, change: (MediaImport) -> T): T? {
        val job = jobs.findByIdOrNull(id) ?: return null
        return actingFor(Actor(job.requesterId, job.requester)) {
            transaction.execute { change(checkNotNull(jobs.findByIdOrNull(id))).also { jobs.flush() } }
        }
    }

    override fun markImport(importId: UUID, status: MediaImportStatus, error: String?) {
        changing(importId) { job ->
            // One that's ended stays as it ended
            if (job.status.on) {
                job.status = status
                job.error = error
                if (status == MediaImportStatus.FETCHING && job.startedAt == null) job.startedAt = now()
                if (status != MediaImportStatus.FETCHING) job.percent = null
                if (!status.on) job.finishedAt = now()
            }
        }
    }

    override fun awaitExport(importId: UUID): ExportWait {
        val job = job(importId)
        val episode = requireNotNull(episodes.findByIdOrNull(job.episodeId)) { "Its episode is gone" }
        val exported = sources.exported(listOf(episode)).getValue(episode)
        exported.sources.find { it.ref == job.sourceRef && !it.needsExport }?.let { file ->
            // In it at last: by its file's name and size, as Google exported it
            changing(importId) {
                it.sourceName = file.name
                it.size = file.size
            }
            return ExportWait(ready = true)
        }
        if (exports.on() != null) return ExportWait(ready = false)
        // One asked for since this started ended without it: another, a day later, wouldn't have it either
        exports.latest()?.takeIf { it.createdAt.isAfter(job.createdAt) }?.let { latest ->
            throw IllegalArgumentException(
                when {
                    latest.status == YouTubeExportStatus.FAILED -> "Google's export of the channel's videos failed: ${latest.error ?: "it didn't say why"}"
                    !latest.usable() -> "Google's export of ${latest.day} can no longer be fetched from, as its links have expired"
                    else -> "Its video on YouTube isn't in Google's export of ${latest.day}, which MetaOS asked for" +
                        (exported.problems.firstOrNull()?.let { ": ${it.removePrefix("YouTube: ")}" } ?: "")
                }
            )
        }
        exports.nextAt()?.let { return ExportWait(ready = false, askAtMillis = it.toInstant().toEpochMilli()) }
        try {
            val requester = Actor(job.requesterId, job.requester)
            actingFor(requester) { exports.start(requester) }
        } catch (_: IllegalArgumentException) {
            // Another fetch asked for it just now, or Google allows none yet: either way, it's asked again
        }
        return ExportWait(ready = false)
    }

    override fun fetchVideo(importId: UUID): UUID {
        val context = Activity.getExecutionContext()
        val job = job(importId)
        val before = context.getHeartbeatDetails(MediaImportProgress::class.java).orElse(null)
        // A try before this one sent it all
        if (before != null && storage.file(uploadPath(before.upload)) != null) return before.upload

        // Where the try before this one got to, unless the bucket has let go of its session
        var progress = before?.takeIf { it.session != null }?.let { had ->
            uploads.received(checkNotNull(had.session), had.size)?.let { had.copy(sent = it) }
        }
        var source = sources.open(job.sourceRef, progress?.sent ?: 0)
        if (progress != null && source.size != progress.size) {
            // The file changed since: it goes again, whole
            source.close()
            runCatching { uploads.cancel(checkNotNull(progress.session)) }
            progress = null
            source = sources.open(job.sourceRef, 0)
        }
        source.use { opened ->
            val size = opened.size
            require(size in 1..MAX_MEDIA_BYTES) { "${job.sourceName} is ${size / 1_000_000_000} GB; MetaOS takes files of up to ${MAX_MEDIA_BYTES / 1_000_000_000} GB" }
            if (progress == null) {
                val upload = before?.upload ?: UUID.randomUUID()
                progress = MediaImportProgress(upload, uploads.start(uploadPath(upload), contentType(job), size), size, 0)
            }
            val session = checkNotNull(progress!!.session)
            context.heartbeat(progress)
            var percent = -1
            fun note(sent: Long) {
                // By tens, so the row changes, and the pages with it, only now and then
                val now = (sent * 100 / size).toInt() / 10 * 10
                if (now != percent) {
                    percent = now
                    changing(importId) {
                        if (it.status == MediaImportStatus.FETCHING) {
                            it.size = size
                            it.bytes = sent
                            it.percent = now
                        }
                    }
                }
            }
            note(progress!!.sent)

            val buffer = ByteArray(chunkBytes)
            var offset = progress!!.sent
            try {
                while (offset < size) {
                    val wanted = minOf(chunkBytes.toLong(), size - offset).toInt()
                    val length = opened.stream.readNBytes(buffer, 0, wanted)
                    if (length < wanted) throw IOException("${job.sourceName} ended at ${offset + length} bytes, short of its $size")
                    var had = uploads.send(session, offset, buffer, length, size)
                    // The bucket may keep less than it was sent: the rest goes again, from memory
                    while (had < offset + length) {
                        if (had < offset) throw IOException("The bucket has $had bytes of ${job.sourceName}, less than the $offset it had")
                        val sent = (had - offset).toInt()
                        had = uploads.send(session, had, buffer.copyOfRange(sent, length), length - sent, size)
                    }
                    offset = had
                    // Also how a cancelled fetch learns it's cancelled: the heartbeat throws
                    context.heartbeat(progress!!.copy(sent = offset))
                    note(offset)
                }
            } catch (cancelled: ActivityCanceledException) {
                runCatching { uploads.cancel(session) }.onFailure { logger.warn("The upload session of {} stays till it expires", job.sourceName, it) }
                throw cancelled
            }
            return progress!!.upload
        }
    }

    // As the bucket and MediaFiles take it: the source's type, else by the name's extension
    private fun contentType(job: MediaImport) =
        if (job.sourceName.lowercase().endsWith(".mov")) "video/quicktime" else "video/mp4"

    override fun keepFetchedVideo(importId: UUID, upload: UUID): String {
        val job = job(importId)
        val requester = Actor(job.requesterId, job.requester)
        val file = actingFor(requester) {
            mediaFiles.addFetched(job.episodeId.toString(), MediaKind.FULL_VIDEO, upload, job.sourceName, job.replace, requester, job.sourceKind)
        }
        return checkNotNull(file.id).toString()
    }

    override fun finishImport(importId: UUID, mediaId: String) {
        changing(importId) {
            if (it.status.on) {
                it.status = MediaImportStatus.DONE
                it.mediaId = UUID.fromString(mediaId)
                it.percent = null
                it.bytes = it.size
                it.finishedAt = now()
            }
        }
    }

    private companion object {
        const val QUANTUM = 256L * 1024
    }
}

/** A fetch as MCP clients get it: what it's of, from where, how far it is, and the file it made */
data class MediaImportDto(
    val id: UUID,
    val episodeId: UUID,
    val source: VideoSourceKind,
    val name: String,
    val ref: String,
    val where: String?,
    val replace: Boolean,
    val status: MediaImportStatus,
    // While it's EXPORTING and no export is on: when MetaOS asks Google for one, as Google allows one a day
    val exportAt: OffsetDateTime?,
    // While it's QUEUED: its place in line, 1 next
    val queued: Int?,
    // While it's FETCHING: how much of the file is in the bucket
    val size: Long?,
    val bytes: Long?,
    val percent: Int?,
    val error: String?,
    // The episode's file it made, once it's DONE
    val mediaId: UUID?,
    // Their person's name, or else their username
    val requestedBy: String?,
    val createdAt: OffsetDateTime,
    val startedAt: OffsetDateTime?,
    val finishedAt: OffsetDateTime?,
)

/**
 * Fetching episodes' full videos into MetaOS's bucket, for MCP (MediaImportsMCP), GraphQL (MediaImportsGraphQL) and
 * ClipSourceWorkflow alike: starting one, in its workflow ([EpisodeVideoImportWorkflow]), and its row in
 * media_imports; listing and cancelling them. It needs Temporal (TEMPORAL_ADDRESS) and the bucket; listing needs none.
 */
@Component
class MediaImports(
    private val client: ObjectProvider<WorkflowClient>,
    private val mediaFiles: ObjectProvider<MediaFiles>,
    private val sources: VideoSources,
    private val episodes: EpisodesRepository,
    private val media: MediaFilesRepository,
    private val jobs: MediaImportsRepository,
    private val exports: YouTubeExportsRepository,
    private val transcriptions: Transcriptions,
    @Value("\${metaos.imports.retry-after:1m}") private val retryAfter: Duration,
    @Value("\${metaos.imports.export-poll-every:1m}") private val exportPollEvery: Duration,
    @Value("\${metaos.imports.export-poll-at-most:10m}") private val exportPollAtMost: Duration,
) {

    private fun workflows() = checkNotNull(client.ifAvailable) { "MetaOS runs no workflows (TEMPORAL_ADDRESS), so it can't fetch videos" }

    fun findEpisode(ref: String) = requireNotNull(episodes.findByRef(ref)) { "Episode $ref not found" }

    private fun Episode.label() = code ?: "\"$title\""

    /** Where [ref]'s video can be fetched from, the best marked */
    fun sources(ref: String): VideoSourceList = sources.of(findEpisode(ref))

    /** The fetch of [episodeId]'s video that's on, if one is */
    fun on(episodeId: UUID): MediaImport? = jobs.findByEpisodeIdAndStatusIn(episodeId, MediaImportStatus.ON)?.let { on ->
        if (reconcile(listOf(on)) > 0) null else on
    }

    /**
     * Starts fetching the episode's full video from [source] (a ref of [VideoSources]), else from the best guess, as
     * [requester] where nobody's signed in (a workflow's). One that has a full video only when it's to be replaced
     * ([replace]), and none whose video is being fetched. A video on YouTube that no export has yet is EXPORTING first,
     * till Google has exported it.
     */
    fun start(ref: String, source: String?, replace: Boolean, requester: Actor? = null): MediaImport {
        val workflows = workflows()
        checkNotNull(mediaFiles.ifAvailable) { "MetaOS has no bucket (GOOGLE_STORAGE_KEY), so it can't fetch videos" }
        val episode = findEpisode(ref)
        val episodeId = checkNotNull(episode.id)
        media.findByEpisodeIdAndKind(episodeId, MediaKind.FULL_VIDEO).firstOrNull()?.let {
            require(replace) { "${episode.label()} has a full video already, ${it.name}; fetch another only to replace it" }
        }
        on(episodeId)?.let { require(false) { "${episode.label()}'s video is being fetched already, from ${it.sourceKind.label}" } }
        val picked = sources.pick(episode, source)

        val jwt = currentJwt()
        val asker = if (jwt != null) Actor(jwt.subject, jwt.getClaimAsString("preferred_username")) else requester
        val workflowId = EpisodeVideoImportWorkflow.workflowId(episodeId)
        val job = jobs.saveAndFlush(
            MediaImport(
                episodeId = episodeId,
                sourceKind = picked.kind,
                sourceName = picked.name,
                sourceRef = picked.ref,
                sourceWhere = picked.where,
                replace = replace,
                workflowId = workflowId,
                requesterId = asker?.id,
                requester = asker?.name,
            ).also {
                it.size = picked.size
                if (picked.needsExport) it.status = MediaImportStatus.EXPORTING
            }
        )
        val workflow = workflows.newWorkflowStub(
            EpisodeVideoImportWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(workflowId)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
                .build(),
        )
        try {
            WorkflowClient.start(
                workflow::fetch,
                MediaImportRequest(checkNotNull(job.id), retryAfter.toMillis(), picked.needsExport, exportPollEvery.toMillis(), exportPollAtMost.toMillis()),
            )
        } catch (e: WorkflowExecutionAlreadyStarted) {
            jobs.endIfOn(checkNotNull(job.id), MediaImportStatus.FAILED, "It was being fetched already", now())
            throw IllegalArgumentException("${episode.label()}'s video is being fetched already")
        } catch (e: RuntimeException) {
            jobs.endIfOn(checkNotNull(job.id), MediaImportStatus.FAILED, "Its workflow didn't start: ${e.message}", now())
            throw e
        }
        return job
    }

    /** Cancels a fetch that's on: its workflow stops, and what was sent goes */
    fun cancel(id: UUID): MediaImport {
        val job = requireNotNull(jobs.findByIdOrNull(id)) { "No video fetch $id" }
        require(job.status.on) { "Fetching ${job.sourceName} is ${job.status.name.lowercase()} already" }
        val workflow = client.ifAvailable?.newUntypedWorkflowStub(job.workflowId)
        val cancelling = workflow != null && !ended(job) && try {
            workflow.cancel()
            true
        } catch (e: WorkflowNotFoundException) {
            false
        }
        if (!cancelling) jobs.endIfOn(id, MediaImportStatus.CANCELLED, null, now())
        return checkNotNull(jobs.findByIdOrNull(id))
    }

    /** Fetches, the latest first: those in [statuses], of [episode] where it's given, at most [limit] */
    fun list(statuses: Collection<MediaImportStatus>, episode: UUID?, limit: Int): List<MediaImport> {
        fun find(): List<MediaImport> =
            if (episode != null) jobs.findByEpisodeIdInOrderByCreatedAtDesc(listOf(episode)).filter { it.status in statuses }.take(limit)
            else jobs.findByStatusInOrderByCreatedAtDesc(statuses, PageRequest.of(0, limit.coerceIn(1, 500)))
        val found = find()
        return if (reconcile(found.filter { it.status.on }) > 0) find() else found
    }

    /** A fetch by its ID, as it is now: one on whose workflow ended without saying so (terminated) as failed */
    fun get(id: UUID): MediaImport {
        val job = requireNotNull(jobs.findByIdOrNull(id)) { "No video fetch $id" }
        return if (job.status.on && reconcile(listOf(job)) > 0) checkNotNull(jobs.findByIdOrNull(id)) else job
    }

    // Whether a fetch's workflow ended, as a transcription's is told (Transcriptions.ended)
    private fun ended(job: MediaImport): Boolean {
        val workflows = client.ifAvailable ?: return false
        val run = try {
            workflows.newUntypedWorkflowStub(job.workflowId).describe()
        } catch (e: WorkflowNotFoundException) {
            null
        }
        // Give or take Temporal's clock against MetaOS's
        val ours = run != null && !run.startTime.isBefore(job.createdAt.toInstant().minusSeconds(5))
        return if (ours) run.status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        else job.createdAt.isBefore(now().minusMinutes(1))
    }

    // Those on whose workflow ended without saying how it went, e.g. terminated, as failed. How many.
    private fun reconcile(on: List<MediaImport>): Int {
        if (client.ifAvailable == null) return 0
        return on.filter(::ended).sumOf {
            jobs.endIfOn(checkNotNull(it.id), MediaImportStatus.FAILED, "Its workflow ended without saying how it went", now())
        }
    }

    /** Their places in line, 1 next, of those QUEUED, as the fetches' slots have them (Slots.kt) */
    fun places(of: Collection<MediaImport>): Map<UUID, Int> {
        val queued = of.filter { it.status == MediaImportStatus.QUEUED }
        val workflows = client.ifAvailable ?: return emptyMap()
        if (queued.isEmpty()) return emptyMap()
        val waiting = runCatching {
            workflows.newWorkflowStub(SlotsWorkflow::class.java, SlotsWorkflow.workflowId(IMPORTS_SLOT)).state().waiting
        }.getOrDefault(emptyList())
        return queued.mapNotNull { job -> waiting.indexOf(job.workflowId).takeIf { it >= 0 }?.let { checkNotNull(job.id) to it + 1 } }.toMap()
    }

    /**
     * When MetaOS asks Google for an export, for those of them EXPORTING while none is on and Google allows none yet (one
     * a day); none while one's on, which they wait for, or one may be asked for now
     */
    fun exportAt(of: Collection<MediaImport>): Map<MediaImport, OffsetDateTime> {
        val exporting = of.filter { it.status == MediaImportStatus.EXPORTING }
        if (exporting.isEmpty() || exports.findByStatusIn(YouTubeExportStatus.ON).isNotEmpty()) return emptyMap()
        val at = exports.nextExportAt() ?: return emptyMap()
        return exporting.associateWith { at }
    }

    fun dtos(of: List<MediaImport>): List<MediaImportDto> {
        val places = places(of)
        val exportAt = exportAt(of)
        val names = transcriptions.requesters(of.map { it.requesterId to it.requester })
        return of.map { job ->
            MediaImportDto(
                checkNotNull(job.id), job.episodeId, job.sourceKind, job.sourceName, job.sourceRef, job.sourceWhere, job.replace,
                job.status, exportAt[job], places[job.id], job.size, job.bytes, job.percent, job.error, job.mediaId,
                job.requesterId?.let { names[it] } ?: job.requester, job.createdAt, job.startedAt, job.finishedAt,
            )
        }
    }

    /** Who asked for them, by their person's name, else their username, in one query */
    fun requesters(of: Collection<MediaImport>): Map<MediaImport, String> {
        val names = transcriptions.requesters(of.map { it.requesterId to it.requester })
        return of.mapNotNull { job -> (job.requesterId?.let { names[it] } ?: job.requester)?.let { job to it } }.toMap()
    }
}
