package si.ogrodje.metaos

import io.micrometer.core.instrument.MeterRegistry
import io.temporal.activity.Activity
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
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/*
 * Google's exports of Ogrodje's YouTube channel, the original files of its public and unlisted uploads, which YouTube's
 * own API never hands out (OG-82, Clipper): through Google's Data Portability API, as the bot, the channel's owner or
 * manager, with a token of its own (google/refresh_token.sh portability). Google makes an archive of ZIP parts, minutes
 * to hours after it's asked, and signs links to them; MetaOS reads each part's central directory by range requests,
 * never a part whole, keeps where each video file is in it and which of the channel's videos it is
 * (YouTubeExportMatching.kt), and fetches an episode's full video from there as from its folders (VideoSources.kt,
 * MediaImports.kt). Nothing is downloaded from YouTube's site, which its terms don't allow. The links give every video
 * in the export to whoever has them: they're kept only in youtube_export_parts, which has no audit trigger, and are
 * never in an answer, a workflow's history or a log.
 */

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

/** Google's exports are off until the bot's Data Portability token is set (google/refresh_token.sh portability) */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnExpression("'\${metaos.google.portability-refresh-token:}' != ''")
annotation class ConditionalOnYouTubeExport

/** What's exported: the channel's public and unlisted videos, as the token's scopes have it; private ones are a restricted scope */
val EXPORTED_RESOURCES = listOf("youtube.public_videos", "youtube.unlisted_videos")

/** Google allows an export once a day, with a consent that's for a time */
val EXPORT_EVERY: Duration = Duration.ofHours(24)

/** Google couldn't be asked, or answered with an error that asking again may not have: busy, down */
open class PortabilityException(message: String) : RuntimeException(message)

/** Google turned the request down, e.g. a token it no longer takes, or an export asked for too soon: asking again won't help */
class PortabilityRefused(message: String) : RuntimeException(message)

/** An export Google started: its ID, and whether the consent is for one export or for a time */
data class ArchiveJob(val id: String, val accessType: String?)

/**
 * How an export is, as Google says: IN_PROGRESS, COMPLETE (with its [urls], signed links to its parts), FAILED or
 * CANCELLED; and what time the channel's videos were as they're exported. Its links are never in what it says of itself.
 */
class ArchiveState(val state: String, val urls: List<String>, val startTime: Instant?, val exportTime: Instant?) {
    override fun toString() = "ArchiveState(state=$state, parts=${urls.size}, startTime=$startTime, exportTime=$exportTime)"
}

/** Which of the resource groups the token may export, once or for a time */
data class PortabilityAccess(val oneTime: List<String>, val timeBased: List<String>)

/** Google's Data Portability API, as the bot (https://developers.google.com/data-portability) */
interface Portability {
    /** Starts an export of [resources], e.g. youtube.public_videos */
    fun initiate(resources: List<String>): ArchiveJob

    /** How the export is now */
    fun state(jobId: String): ArchiveState

    /** What the token may export */
    fun access(): PortabilityAccess
}

private fun JsonNode?.text(field: String): String? = this?.get(field)?.takeIf { it.isString }?.asString()?.ifEmpty { null }
private fun JsonNode?.instant(field: String): Instant? = text(field)?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }
private fun JsonNode?.strings(field: String): List<String> = this?.get(field)?.toList()?.mapNotNull { it.takeIf { node -> node.isString }?.asString() }.orEmpty()

/** The Data Portability API over HTTP, as the bot, with an access token of its Data Portability refresh token ([token]) */
class GooglePortability(api: String, private val mapper: JsonMapper, private val token: () -> String) : Portability {

    private val api = api.trimEnd('/')
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    override fun initiate(resources: List<String>): ArchiveJob {
        val answer = post("/v1/portabilityArchive:initiate", mapOf("resources" to resources))
        return ArchiveJob(
            answer.text("archiveJobId") ?: throw PortabilityException("Google started the export without saying which it is"),
            answer.text("accessType"),
        )
    }

    override fun state(jobId: String): ArchiveState {
        val answer = call(request("/v1/archiveJobs/${jobId}/portabilityArchiveState").GET())
        return ArchiveState(answer.text("state") ?: "STATE_UNSPECIFIED", answer.strings("urls"), answer.instant("startTime"), answer.instant("exportTime"))
    }

    override fun access(): PortabilityAccess {
        val answer = post("/v1/accessType:check", emptyMap<String, Any>())
        return PortabilityAccess(answer.strings("oneTimeResources"), answer.strings("timeBasedResources"))
    }

    private fun request(path: String) = HttpRequest.newBuilder(URI("$api$path"))
        .header("Authorization", "Bearer ${token()}").header("Accept", "application/json").timeout(Duration.ofSeconds(60))

    private fun post(path: String, body: Any): JsonNode =
        call(request(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))))

    private fun call(request: HttpRequest.Builder): JsonNode {
        val response = try {
            http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: IOException) {
            throw PortabilityException("Google's Data Portability API couldn't be reached: ${e.message ?: e.javaClass.simpleName}")
        }
        if (response.statusCode() in 200..299) return mapper.readTree(response.body().ifBlank { "{}" })
        // {"error": {"code", "message", "status"}}, as Google's APIs say what's wrong
        val error = runCatching { mapper.readTree(response.body())["error"] }.getOrNull()
        val status = response.statusCode()
        val message = "Google's Data Portability API answered $status${error.text("status")?.let { " ($it)" }.orEmpty()}: " +
            (error.text("message") ?: response.body().take(300).ifBlank { "nothing" })
        throw when {
            status == 401 -> PortabilityRefused("$message. The bot's Data Portability token no longer works: google/refresh_token.sh portability")
            // Busy or down, or asked too often: later it works
            status >= 500 || status == 429 -> PortabilityException(message)
            else -> PortabilityRefused(message)
        }
    }
}

@Configuration
class YouTubeExportConfig {

    @Bean
    @ConditionalOnYouTubeExport
    fun portability(
        @Value("\${metaos.google.client-id:}") clientId: String,
        @Value("\${metaos.google.client-secret:}") clientSecret: String,
        @Value("\${metaos.google.portability-refresh-token}") refreshToken: String,
        @Value("\${metaos.youtube-export.api-url:https://dataportability.googleapis.com}") api: String,
        mapper: JsonMapper,
    ): Portability {
        val account = GoogleAccount(
            clientId, clientSecret, refreshToken,
            renew = "Get a new one with google/refresh_token.sh portability, signed in as the bot with Ogrodje's channel " +
                "picked and access for 180 days, put it in GOOGLE_PORTABILITY_REFRESH_TOKEN (secretspec, then k8s/set_secrets.sh) " +
                "and restart MetaOS",
        )
        return GooglePortability(api, mapper, account::accessToken)
    }
}

/**
 * The token, every hour: that Google still takes it, and which of the channel's videos it may export. Named
 * youtube-export in the health check; metaos_youtube_export_connected.
 */
@Component("youtube-exportHealthIndicator")
@ConditionalOnYouTubeExport
class YouTubeExportHealthIndicator(private val portability: Portability, registry: MeterRegistry) :
    ConnectionHealthIndicator("youtube_export", registry) {
    override fun probe(): Pair<String, String> {
        val access = portability.access()
        val may = EXPORTED_RESOURCES.filter { it in access.timeBased || it in access.oneTime }
        check(may.isNotEmpty()) { "The bot's Data Portability token may export none of the channel's videos: google/refresh_token.sh portability" }
        return "resources" to may.joinToString(", ") { if (it in access.timeBased) it else "$it (once)" }
    }
}

/** How far an export is: Google's being asked, Google's making it, MetaOS reading it; then ready or failed */
enum class YouTubeExportStatus {
    STARTING, PREPARING, INDEXING, READY, FAILED;

    val on get() = this in ON

    companion object {
        val ON = setOf(STARTING, PREPARING, INDEXING)
    }
}

/**
 * An export of the channel's videos (V53__youtube_exports.sql), from when it's asked for till it's read, which its
 * workflow keeps up to date ([YouTubeExportWorkflow]). Never its links, which are its [YouTubeExportPart]s'.
 */
@Entity
@Table(name = "youtube_exports")
class YouTubeExport(
    @Column(nullable = false, columnDefinition = "text[]") val resources: Array<String>,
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
    var status: YouTubeExportStatus = YouTubeExportStatus.STARTING

    @Column(name = "archive_job_id", columnDefinition = "text") var archiveJobId: String? = null
    @Column(name = "access_type", columnDefinition = "text") var accessType: String? = null
    var parts: Int? = null
    @Column(name = "parts_indexed") var partsIndexed: Int? = null
    var videos: Int? = null
    var matched: Int? = null
    @Column(columnDefinition = "text") var error: String? = null
    @Column(columnDefinition = "text") var note: String? = null

    @Column(nullable = false) val createdAt: OffsetDateTime = now()
    var initiatedAt: OffsetDateTime? = null
    var exportedAt: OffsetDateTime? = null
    var finishedAt: OffsetDateTime? = null
    var expiresAt: OffsetDateTime? = null
    var expiredAt: OffsetDateTime? = null

    /** Read, and its links still work, as far as MetaOS knows: none refused yet, and not past when they said they'd stop */
    fun usable(at: OffsetDateTime = now()) =
        status == YouTubeExportStatus.READY && expiredAt == null && (expiresAt == null || expiresAt!!.isAfter(at))

    /** The day the channel's videos were as they're exported, in Ljubljana */
    val day get() = (exportedAt ?: initiatedAt ?: createdAt).atZoneSameInstant(LJUBLJANA).toLocalDate()

    override fun equals(other: Any?) = this === other || (other is YouTubeExport && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "YouTubeExport(id=$id, status=$status, parts=$parts, videos=$videos, matched=$matched)"
}

interface YouTubeExportsRepository : JpaRepository<YouTubeExport, UUID> {
    fun findFirstByOrderByCreatedAtDesc(): YouTubeExport?
    fun findFirstByStatusOrderByCreatedAtDesc(status: YouTubeExportStatus): YouTubeExport?
    fun findFirstByInitiatedAtIsNotNullOrderByInitiatedAtDesc(): YouTubeExport?
    fun findByStatusIn(statuses: Collection<YouTubeExportStatus>): List<YouTubeExport>

    /** Ends one that's still on as failed, and says so; not one that's ended meanwhile */
    @Modifying
    @Transactional
    @Query(
        "update YouTubeExport e set e.status = si.ogrodje.metaos.YouTubeExportStatus.FAILED, e.error = :error, e.finishedAt = :at " +
            "where e.id = :id and e.status in :on"
    )
    fun failIfOn(id: UUID, error: String, at: OffsetDateTime, on: Collection<YouTubeExportStatus> = YouTubeExportStatus.ON): Int
}

/** Why an export without a video file fails: the token's account isn't the channel's */
const val EMPTY_EXPORT = "Google's export has no videos at all, so its token is for an account that has none, as the bot's own " +
    "Google account hasn't: run google/refresh_token.sh portability again, signed in as the bot, and pick Ogrodje's channel " +
    "(its Brand Account) where Google asks which account or brand account"

/** When the next export may be asked for, a day after the last Google started; null when it may now */
fun YouTubeExportsRepository.nextExportAt(): OffsetDateTime? =
    findFirstByInitiatedAtIsNotNullOrderByInitiatedAtDesc()?.initiatedAt?.plus(EXPORT_EVERY)?.takeIf { it.isAfter(now()) }

/** A file Google made of an export, a ZIP, and its signed link, which is only ever here */
@Entity
@Table(name = "youtube_export_parts")
class YouTubeExportPart(
    @Column(name = "export_id", nullable = false) val exportId: UUID,
    @Column(nullable = false) val part: Int,
    @Column(nullable = false, columnDefinition = "text") val url: String,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    var size: Long? = null

    override fun equals(other: Any?) = this === other || (other is YouTubeExportPart && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "YouTubeExportPart(exportId=$exportId, part=$part, size=$size)"
}

interface YouTubeExportPartsRepository : JpaRepository<YouTubeExportPart, UUID> {
    fun findByExportIdOrderByPart(exportId: UUID): List<YouTubeExportPart>
    fun findByExportIdAndPart(exportId: UUID, part: Int): YouTubeExportPart?

    @Modifying
    @Transactional
    @Query("delete from YouTubeExportPart p where p.exportId = :exportId")
    fun deleteByExport(exportId: UUID): Int
}

/** A video file in an export: where it is in its part, how it's kept, and which of the channel's videos it is, or why that isn't known */
@Entity
@Table(name = "youtube_export_entries")
class YouTubeExportEntry(
    @Column(name = "export_id", nullable = false) val exportId: UUID,
    @Column(nullable = false) val part: Int,
    @Column(nullable = false, columnDefinition = "text") val name: String,
    @Column(nullable = false) val method: Int,
    @Column(nullable = false) val crc: Long,
    @Column(name = "compressed_size", nullable = false) val compressedSize: Long,
    @Column(nullable = false) val size: Long,
    @Column(name = "data_offset", nullable = false) val dataOffset: Long,
    @Column(name = "video_id", columnDefinition = "text") val videoId: String?,
    @Enumerated(EnumType.STRING)
    @Column(name = "matched_by", columnDefinition = "text")
    val matchedBy: ExportMatchedBy?,
    @Column(columnDefinition = "text") val unmatched: String?,
    @Column(columnDefinition = "text") val title: String?,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    val zipped get() = ZippedFile(method, crc, compressedSize, size, dataOffset)

    override fun equals(other: Any?) = this === other || (other is YouTubeExportEntry && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "YouTubeExportEntry(exportId=$exportId, part=$part, name=$name, videoId=$videoId)"
}

interface YouTubeExportEntriesRepository : JpaRepository<YouTubeExportEntry, UUID> {
    fun findByExportIdOrderByPartAscNameAsc(exportId: UUID): List<YouTubeExportEntry>
    fun findByExportIdAndVideoIdIn(exportId: UUID, videoIds: Collection<String>): List<YouTubeExportEntry>

    @Modifying
    @Transactional
    @Query("delete from YouTubeExportEntry e where e.exportId = :exportId")
    fun deleteByExport(exportId: UUID): Int
}

// The files an export's videos may be, as Takeout's are: the original upload's format, or Google's MP4 of it
private val EXPORTED_VIDEO = Regex("""\.(mp4|m4v|mov|webm|mkv|avi|wmv|flv|mpg|mpeg|3gp|mts|m2ts)$""", RegexOption.IGNORE_CASE)

// The export's metadata of the videos, a CSV of kilobytes; more is no metadata
private const val MAX_METADATA_BYTES = 20L * 1024 * 1024

/**
 * The video files in exports, for fetching them (VideoSources): the latest export that's been read, and whether its
 * links still work; each video's file in it; and the file itself, read where it is in its part. A link Google refuses
 * makes the export as good as gone (expired_at), as signed links don't start working again.
 */
@Component
class YouTubeExportFiles(
    private val exports: YouTubeExportsRepository,
    private val parts: YouTubeExportPartsRepository,
    private val entries: YouTubeExportEntriesRepository,
    private val web: PublicDownloads,
) {

    /** The latest export that's been read, its links working or not */
    fun latestRead(): YouTubeExport? = exports.findFirstByStatusOrderByCreatedAtDesc(YouTubeExportStatus.READY)

    /** The latest export that's been read, while its links still work */
    fun usable(): YouTubeExport? = latestRead()?.takeIf { it.usable() }

    /**
     * The file of each of [videoIds] in [export], where it has one: the surest match first, then the biggest, as a video
     * may be there as uploaded and as Google's MP4 of it
     */
    fun files(export: YouTubeExport, videoIds: Collection<String>): Map<String, YouTubeExportEntry> {
        if (videoIds.isEmpty()) return emptyMap()
        return entries.findByExportIdAndVideoIdIn(checkNotNull(export.id), videoIds.toSet())
            .sortedWith(compareBy<YouTubeExportEntry> { it.matchedBy?.ordinal ?: Int.MAX_VALUE }.thenByDescending { it.size })
            .groupBy { checkNotNull(it.videoId) }.mapValues { it.value.first() }
    }

    /** A video's file in the latest export that can be fetched from, from byte [from] on */
    fun open(videoId: String, from: Long): OpenedSource {
        val export = usable() ?: throw IllegalArgumentException(
            latestRead()?.let { "Google's export of ${it.day} can no longer be fetched from, as its links have expired: export the channel's videos again" }
                ?: "There's no export of the channel's videos to fetch from: export them first"
        )
        val entry = files(export, listOf(videoId))[videoId]
            ?: throw IllegalArgumentException("Google's export of ${export.day} has no file known to be the video $videoId")
        val part = parts.findByExportIdAndPart(checkNotNull(export.id), entry.part)
            ?: throw IllegalArgumentException("Google's export of ${export.day} no longer has its part ${entry.part + 1}")
        return try {
            OpenedSource(entry.size, openZipped(WebRangedFile(web, part.url, part.size), entry.zipped, from))
        } catch (refused: DownloadRefused) {
            expire(export, refused)
            throw IllegalArgumentException(
                "Google refused the link to its export of ${export.day} (${refused.status}), as it's expired: export the channel's videos again"
            )
        }
    }

    /** The export's links no longer work, as one was refused: it's as good as gone */
    fun expire(export: YouTubeExport, why: DownloadRefused) {
        val id = checkNotNull(export.id)
        actingFor(Actor(export.requesterId, export.requester)) {
            exports.findByIdOrNull(id)?.takeIf { it.expiredAt == null }?.let {
                it.expiredAt = now()
                it.note = listOfNotNull(it.note, "Google refused its links (${why.status})").joinToString("; ")
                exports.saveAndFlush(it)
            }
        }
    }
}

/** What an export's workflow keeps: its row, and how often it asks Google how it's going, at first and at most, and how long */
data class YouTubeExportRequest(
    val exportId: UUID,
    val pollMillis: Long = Duration.ofMinutes(1).toMillis(),
    val maxPollMillis: Long = Duration.ofHours(1).toMillis(),
    val waitMillis: Long = Duration.ofDays(3).toMillis(),
    val retryMillis: Long = Duration.ofSeconds(30).toMillis(),
)

/**
 * Exports the channel's videos: asks Google for an export, asks how it's going after a minute, then ever less often, up
 * to every hour, waiting on Temporal's timer, for 3 days at most; then reads its parts' central directories and matches
 * each video file to its video ([YouTubeExportActivities.indexExport]). One at a time, as Google allows one a day
 * ([WORKFLOW_ID]). Its links never go through Temporal: the activities keep them in the database.
 */
@WorkflowInterface
interface YouTubeExportWorkflow {
    @WorkflowMethod
    fun export(request: YouTubeExportRequest): String

    companion object {
        const val WORKFLOW_ID = "youtube-export"
    }
}

@ActivityInterface
interface YouTubeExportActivities {
    /** Asks Google for the export, unless it was asked already, and answers with Google's ID of it */
    fun initiateExport(exportId: UUID): String

    /** Asks Google how the export is: IN_PROGRESS, COMPLETE (its parts' links kept then), FAILED or CANCELLED */
    fun checkExport(exportId: UUID): String

    /** Reads the export's parts where they are, matches its video files to the channel's videos, and answers how many it has */
    fun indexExport(exportId: UUID): Int

    /** The export failed, and why */
    fun failExport(exportId: UUID, error: String)
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class YouTubeExportWorkflowImpl : YouTubeExportWorkflow {

    override fun export(request: YouTubeExportRequest): String {
        val id = request.exportId
        val quick = Workflow.newActivityStub(
            YouTubeExportActivities::class.java,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(2))
                .setRetryOptions(
                    RetryOptions.newBuilder().setInitialInterval(Duration.ofMillis(request.retryMillis)).setBackoffCoefficient(2.0)
                        .setMaximumAttempts(6).setDoNotRetry(*FINAL).build()
                )
                .build(),
        )
        // A part's directory at a time, alive with each: a few requests a part, minutes for all
        val indexing = Workflow.newActivityStub(
            YouTubeExportActivities::class.java,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofHours(1))
                .setHeartbeatTimeout(Duration.ofMinutes(5))
                .setRetryOptions(
                    RetryOptions.newBuilder().setInitialInterval(Duration.ofMillis(request.retryMillis)).setBackoffCoefficient(2.0)
                        .setMaximumAttempts(5).setDoNotRetry(*FINAL).build()
                )
                .build(),
        )
        try {
            quick.initiateExport(id)
            val until = Workflow.currentTimeMillis() + request.waitMillis
            var wait = request.pollMillis
            while (true) {
                Workflow.sleep(Duration.ofMillis(wait))
                when (val state = quick.checkExport(id)) {
                    "COMPLETE" -> break
                    "FAILED", "CANCELLED" -> throw ApplicationFailure.newNonRetryableFailure("Google says the export ${state.lowercase()}", "ExportFailed")
                }
                if (Workflow.currentTimeMillis() >= until) throw ApplicationFailure.newNonRetryableFailure(
                    "Google hadn't made the export in ${Duration.ofMillis(request.waitMillis).toHours()} hours", "ExportTooLong",
                )
                wait = minOf(wait * 2, request.maxPollMillis)
            }
            return "${indexing.indexExport(id)} videos"
        } catch (failed: TemporalFailure) {
            val cancelled = CancellationScope.current().isCancelRequested
            Workflow.newDetachedCancellationScope {
                quick.failExport(id, if (cancelled) "It was cancelled" else exportFailure(failed))
            }.run()
            throw failed
        }
    }

    private companion object {
        // What trying again won't change: Google refusing, or a part that isn't a ZIP MetaOS can read
        val FINAL = arrayOf(
            IllegalArgumentException::class.java.name, PortabilityRefused::class.java.name, NotAZip::class.java.name,
            DownloadRefused::class.java.name,
        )
    }
}

// What went wrong, as the activity or the workflow said it, without Temporal's wrapping
private fun exportFailure(failure: Throwable): String {
    var cause: Throwable? = failure
    while (cause is ActivityFailure) cause = cause.cause
    return ((cause as? ApplicationFailure)?.originalMessage ?: cause?.message ?: failure.message ?: "It failed").take(2000)
}

@Component
@ActivityImpl(taskQueues = [WORKFLOWS_QUEUE])
class YouTubeExportActivitiesImpl(
    private val portability: ObjectProvider<Portability>,
    private val youtube: ObjectProvider<YouTube>,
    private val exports: YouTubeExportsRepository,
    private val parts: YouTubeExportPartsRepository,
    private val entries: YouTubeExportEntriesRepository,
    private val catalogue: YouTubeVideosRepository,
    private val web: PublicDownloads,
    transactionManager: PlatformTransactionManager,
) : YouTubeExportActivities {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    private fun google() = checkNotNull(portability.ifAvailable) { "MetaOS has no Data Portability token (GOOGLE_PORTABILITY_REFRESH_TOKEN)" }

    private fun export(id: UUID) = requireNotNull(exports.findByIdOrNull(id)) { "The export $id is gone" }

    // The export's row, changed as whoever asked for it, in the audit log
    private fun changing(id: UUID, change: (YouTubeExport) -> Unit) {
        val export = export(id)
        actingFor(Actor(export.requesterId, export.requester)) {
            transaction.executeWithoutResult {
                change(export(id))
                exports.flush()
            }
        }
    }

    override fun initiateExport(exportId: UUID): String {
        export(exportId).archiveJobId?.let { return it }
        val job = google().initiate(export(exportId).resources.toList())
        changing(exportId) {
            it.archiveJobId = job.id
            it.accessType = job.accessType
            it.initiatedAt = now()
            if (it.status.on) it.status = YouTubeExportStatus.PREPARING
        }
        return job.id
    }

    override fun checkExport(exportId: UUID): String {
        val export = export(exportId)
        val job = checkNotNull(export.archiveJobId) { "Google hasn't started the export" }
        val state = google().state(job)
        if (state.state == "COMPLETE") {
            if (state.urls.isEmpty()) throw PortabilityRefused("Google says the export is made, but gives no links to it")
            // Its links, kept where only fetching reads them; the row says how many there are
            transaction.executeWithoutResult {
                parts.deleteByExport(exportId)
                parts.saveAll(state.urls.mapIndexed { part, url -> YouTubeExportPart(exportId, part, url) })
                parts.flush()
            }
            changing(exportId) {
                it.parts = state.urls.size
                it.partsIndexed = 0
                it.exportedAt = (state.exportTime ?: state.startTime)?.atOffset(ZoneOffset.UTC)
                it.expiresAt = state.urls.mapNotNull(::signedUrlExpiry).minOrNull()?.atOffset(ZoneOffset.UTC)
                if (it.status.on) it.status = YouTubeExportStatus.INDEXING
            }
        }
        return state.state
    }

    override fun indexExport(exportId: UUID): Int {
        val context = Activity.getExecutionContext()
        val export = export(exportId)
        val files = mutableListOf<ExportFile>()
        val where = mutableListOf<Pair<YouTubeExportPart, Pair<ZipEntryInfo, Long>>>()
        val metadata = mutableListOf<ExportedVideo>()
        val notes = mutableListOf<String>()
        val all = parts.findByExportIdOrderByPart(exportId)
        all.forEachIndexed { done, part ->
            context.heartbeat(done)
            val file = WebRangedFile(web, part.url)
            val listed = try {
                zipEntries(file)
            } catch (refused: DownloadRefused) {
                throw IllegalArgumentException("Google refused the link to the export's part ${part.part + 1} (${refused.status}), as it's expired")
            }
            transaction.executeWithoutResult { parts.findByIdOrNull(checkNotNull(part.id))?.let { it.size = file.size } }
            listed.filter { !it.directory }.forEach { entry ->
                when {
                    entry.name.endsWith(".csv", ignoreCase = true) && entry.size <= MAX_METADATA_BYTES -> runCatching {
                        val offset = zipDataOffset(file, entry)
                        val zipped = ZippedFile(entry.method, entry.crc, entry.compressedSize, entry.size, offset)
                        openZipped(file, zipped, 0).use { metadata += exportedVideos(it.readAllBytes().decodeToString()) }
                    }.onFailure { notes += "${entry.name.substringAfterLast('/')} couldn't be read: ${it.message}" }
                    EXPORTED_VIDEO.containsMatchIn(entry.name) -> {
                        files += ExportFile(files.size, entry.name, entry.size)
                        where += part to (entry to zipDataOffset(file, entry))
                    }
                }
            }
            changing(exportId) { it.partsIndexed = done + 1 }
        }
        context.heartbeat(all.size)
        // Google exports the videos of the account that consented: the bot's own has none, and Ogrodje's channel is a
        // Brand Account, which has to be picked as the bot signs in
        require(files.isNotEmpty()) { EMPTY_EXPORT }

        // What's known of the channel's videos: the export's metadata and MetaOS's, and their uploads as YouTube has them
        val known = catalogue.findAll().filter { it.goneAt == null }
        val videos = metadata + known.map { ExportedVideo(it.videoId, it.title) }
        val uploads = youtube.ifAvailable?.let { channel ->
            runCatching { channel.originalUploads(videos.map { it.videoId }.toSet()) }
                .onFailure { notes += "YouTube didn't say what was uploaded as each video: ${it.message}" }.getOrNull()
        }.orEmpty()
        val matches = matchExport(files, videos, uploads)
        val titles = videos.filter { it.title != null }.associate { it.videoId to it.title }

        transaction.executeWithoutResult {
            entries.deleteByExport(exportId)
            entries.saveAll(matches.map { match ->
                val (part, found) = where[match.file.index]
                val (entry, offset) = found
                YouTubeExportEntry(
                    exportId, part.part, entry.name, entry.method, entry.crc, entry.compressedSize, entry.size, offset,
                    match.videoId, match.by, match.why, match.videoId?.let(titles::get),
                )
            })
            entries.flush()
        }
        if (metadata.isEmpty()) notes += "It has no metadata of the videos, so they were matched by what YouTube says of them"
        changing(exportId) {
            it.videos = files.size
            it.matched = matches.count { match -> match.videoId != null }
            it.note = notes.take(10).joinToString("; ").ifEmpty { null }?.take(2000)
            if (it.status.on) {
                it.status = YouTubeExportStatus.READY
                it.finishedAt = now()
            }
        }
        logger.info("Read Google's export {}: {} parts, {} videos, {} matched", exportId, all.size, files.size, matches.count { it.videoId != null })
        return files.size
    }

    override fun failExport(exportId: UUID, error: String) {
        changing(exportId) {
            if (it.status.on) {
                it.status = YouTubeExportStatus.FAILED
                it.error = error.take(2000)
                it.finishedAt = now()
            }
        }
    }
}

/** A video file in an export, as MCP clients and pages get it: its name, size and which video and episode it is; never where it's fetched from */
data class YouTubeExportFileDto(
    val name: String,
    val size: Long,
    val part: Int,
    val videoId: String?,
    val title: String?,
    // How it's known to be that video, or why it isn't known to be any
    val matchedBy: ExportMatchedBy?,
    val unmatched: String?,
    // The episode the video is, by MetaOS's youtube_videos, where it's one's
    val episodeId: UUID?,
    val episode: String?,
)

/** An export as MCP clients and pages get it: how far it is, what it has, and when the next may be asked for; never its links */
data class YouTubeExportDto(
    val id: UUID,
    val status: YouTubeExportStatus,
    val resources: List<String>,
    val accessType: String?,
    val parts: Int?,
    val partsIndexed: Int?,
    val videos: Int?,
    val matched: Int?,
    // Of those matched, how many are an episode's video
    val episodes: Int?,
    val error: String?,
    val note: String?,
    // Whether it can be fetched from: read, and its links still work as far as MetaOS knows
    val usable: Boolean,
    val expired: Boolean,
    val requestedBy: String?,
    val createdAt: OffsetDateTime,
    val initiatedAt: OffsetDateTime?,
    val exportedAt: OffsetDateTime?,
    val finishedAt: OffsetDateTime?,
    val expiresAt: OffsetDateTime?,
    val files: List<YouTubeExportFileDto>?,
)

/** Whether MetaOS may export the channel's videos, the latest export, and when the next may be asked for */
data class YouTubeExportState(
    val connected: Boolean,
    val exporting: Boolean,
    val latest: YouTubeExportDto?,
    // The next may be asked for from then; null when it may now
    val nextAt: OffsetDateTime?,
)

/** An episode whose missing full video is fetched from the export, or would be: which file ([ref], as fetch_episode_video takes it), and the fetch */
data class MissingVideoFetch(
    val episodeId: UUID,
    val episode: String,
    val title: String,
    val ref: String,
    val name: String,
    val size: Long?,
    val why: String,
    val importId: UUID?,
)

/** An episode whose video isn't fetched, and why */
data class SkippedVideoFetch(val episodeId: UUID, val episode: String, val title: String, val why: String)

/** Every released episode's missing full video, from the export: those it fetches (or would), and those it leaves, and why */
data class MissingVideos(val fetching: List<MissingVideoFetch>, val skipped: List<SkippedVideoFetch>, val started: Boolean)

/**
 * Exporting the channel's videos and fetching episodes' videos from it, for MCP (YouTubeExportsMCP), GraphQL
 * (YouTubeExportsGraphQL) and the YouTube page alike: starting an export, in its workflow ([YouTubeExportWorkflow]), at
 * most one a day; how it is; and fetching every released episode's missing full video from it, each in its own
 * [EpisodeVideoImportWorkflow], which take turns (MediaImports). Exporting needs the token and Temporal.
 */
@Component
class YouTubeExports(
    private val portability: ObjectProvider<Portability>,
    private val client: ObjectProvider<WorkflowClient>,
    private val exports: YouTubeExportsRepository,
    private val entries: YouTubeExportEntriesRepository,
    private val catalogue: YouTubeVideosRepository,
    private val episodes: EpisodesRepository,
    private val media: MediaFilesRepository,
    private val jobs: MediaImportsRepository,
    private val imports: MediaImports,
    private val sources: VideoSources,
    private val transcriptions: Transcriptions,
    @Value("\${metaos.youtube-export.poll-every:1m}") private val pollEvery: Duration,
    @Value("\${metaos.youtube-export.poll-at-most:1h}") private val pollAtMost: Duration,
    @Value("\${metaos.youtube-export.wait:3d}") private val wait: Duration,
    @Value("\${metaos.youtube-export.retry-after:30s}") private val retryAfter: Duration,
) {

    val connected get() = portability.ifAvailable != null

    /** When the next export may be asked for, a day after the last Google started; null when it may now */
    fun nextAt(): OffsetDateTime? = exports.nextExportAt()

    /**
     * Asks Google for an export of the channel's public and unlisted videos: one at a time, and one a day. For whoever's
     * signed in, else [requester], e.g. whoever asked for a fetch that waits for it (MediaImports).
     */
    fun start(requester: Actor? = null): YouTubeExport {
        checkNotNull(portability.ifAvailable) { "MetaOS has no Data Portability token (GOOGLE_PORTABILITY_REFRESH_TOKEN), so it can't export the channel's videos" }
        val workflows = checkNotNull(client.ifAvailable) { "MetaOS runs no workflows (TEMPORAL_ADDRESS), so it can't export the channel's videos" }
        on()?.let { throw IllegalArgumentException("An export of the channel's videos is on already, since ${it.createdAt.atZoneSameInstant(LJUBLJANA).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES)}") }
        nextAt()?.let {
            throw IllegalArgumentException(
                "Google allows an export of the channel's videos once a day: the next can be asked for at " +
                    "${it.atZoneSameInstant(LJUBLJANA).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES)} (Ljubljana)"
            )
        }
        val jwt = currentJwt()
        val asker = if (jwt != null) Actor(jwt.subject, jwt.getClaimAsString("preferred_username")) else requester
        val export = try {
            exports.saveAndFlush(YouTubeExport(EXPORTED_RESOURCES.toTypedArray(), YouTubeExportWorkflow.WORKFLOW_ID, asker?.id, asker?.name))
        } catch (e: org.springframework.dao.DataIntegrityViolationException) {
            throw IllegalArgumentException("An export of the channel's videos is on already")
        }
        val workflow = workflows.newWorkflowStub(
            YouTubeExportWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(YouTubeExportWorkflow.WORKFLOW_ID)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
                .build(),
        )
        val id = checkNotNull(export.id)
        try {
            WorkflowClient.start(
                workflow::export,
                YouTubeExportRequest(id, pollEvery.toMillis(), pollAtMost.toMillis(), wait.toMillis(), retryAfter.toMillis()),
            )
        } catch (e: WorkflowExecutionAlreadyStarted) {
            exports.failIfOn(id, "An export was on already", now())
            throw IllegalArgumentException("An export of the channel's videos is on already")
        } catch (e: RuntimeException) {
            exports.failIfOn(id, "Its workflow didn't start: ${e.message}", now())
            throw e
        }
        return export
    }

    /** The export that's on, if one is: one whose workflow ended without saying so (terminated) as failed */
    fun on(): YouTubeExport? = exports.findByStatusIn(YouTubeExportStatus.ON).firstOrNull()?.let { if (reconcile(it)) null else it }

    /** The latest export, as it is now */
    fun latest(): YouTubeExport? = exports.findFirstByOrderByCreatedAtDesc()?.let { latest ->
        if (latest.status.on && reconcile(latest)) exports.findByIdOrNull(checkNotNull(latest.id)) else latest
    }

    /** An export by its ID */
    fun get(id: UUID): YouTubeExport = requireNotNull(exports.findByIdOrNull(id)) { "No export of the channel's videos $id" }

    fun state(): YouTubeExportState {
        val latest = latest()
        return YouTubeExportState(connected, latest?.status?.on == true, latest?.let { dto(it, files = false) }, nextAt())
    }

    // Whether an export's workflow ended without saying how it went, as a fetch's is told (MediaImports.ended); failed then
    private fun reconcile(export: YouTubeExport): Boolean {
        val workflows = client.ifAvailable ?: return false
        val run = try {
            workflows.newUntypedWorkflowStub(export.workflowId).describe()
        } catch (e: WorkflowNotFoundException) {
            null
        }
        val ours = run != null && !run.startTime.isBefore(export.createdAt.toInstant().minusSeconds(5))
        val ended = if (ours) run.status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING else export.createdAt.isBefore(now().minusMinutes(1))
        return ended && exports.failIfOn(checkNotNull(export.id), "Its workflow ended without saying how it went", now()) > 0
    }

    /** An export as it's told, with its files where [files] (never their links) */
    fun dto(export: YouTubeExport, files: Boolean): YouTubeExportDto {
        val id = checkNotNull(export.id)
        val listed = if (files || export.status == YouTubeExportStatus.READY) entries.findByExportIdOrderByPartAscNameAsc(id) else emptyList()
        val videos = catalogue.findByVideoIdIn(listed.mapNotNull { it.videoId }.toSet()).associateBy { it.videoId }
        val episodeIds = videos.values.mapNotNull { it.episodeId }.toSet()
        val byId = episodes.findAllById(episodeIds).associateBy { it.id }
        fun episodeOf(entry: YouTubeExportEntry) = entry.videoId?.let(videos::get)?.takeIf { it.goneAt == null }?.episodeId?.let(byId::get)
        val names = transcriptions.requesters(listOf(export.requesterId to export.requester))
        return YouTubeExportDto(
            id, export.status, export.resources.toList(), export.accessType, export.parts, export.partsIndexed, export.videos,
            export.matched, if (export.status == YouTubeExportStatus.READY) listed.mapNotNull(::episodeOf).toSet().size else null,
            export.error, export.note, export.usable(), export.expiredAt != null || (export.expiresAt?.isBefore(now()) ?: false),
            export.requesterId?.let { names[it] } ?: export.requester,
            export.createdAt, export.initiatedAt, export.exportedAt, export.finishedAt, export.expiresAt,
            if (!files) null else listed.map { entry ->
                val episode = episodeOf(entry)
                YouTubeExportFileDto(
                    entry.name, entry.size, entry.part + 1, entry.videoId, entry.title ?: entry.videoId?.let(videos::get)?.title,
                    entry.matchedBy, entry.unmatched, episode?.id, episode?.let { it.code ?: it.title },
                )
            },
        )
    }

    /**
     * Fetches every released episode's missing full video from the latest export that can be fetched from, each in its
     * own workflow, as whoever asks (MediaImports.start): those whose video on the channel is there, and looks like the
     * whole episode. Leaves those with a full video, those whose video is being fetched, and those it hasn't, which it
     * doesn't export again, and says why. With [dryRun], only says what it would do.
     */
    fun fetchMissing(dryRun: Boolean): MissingVideos {
        val released = episodes.findLatestFirstByStatus(EpisodeStatus.PUBLISHED)
        val ids = released.mapNotNull { it.id }
        val withVideo = media.findByEpisodeIdInOrderByUploadedAtAsc(ids).filter { it.kind == MediaKind.FULL_VIDEO }.map { it.episodeId }.toSet()
        val fetching = imports.list(MediaImportStatus.ON, null, 500).map { it.episodeId }.toSet()
        val exported = sources.exported(released.filter { it.id !in withVideo && it.id !in fetching })
        val fetch = mutableListOf<MissingVideoFetch>()
        val skipped = mutableListOf<SkippedVideoFetch>()
        for (episode in released) {
            val id = checkNotNull(episode.id)
            val label = episode.code ?: episode.title
            fun skip(why: String) {
                skipped += SkippedVideoFetch(id, label, episode.title, why)
            }
            when (id) {
                in withVideo -> skip("it has its full video")
                in fetching -> skip("its video is being fetched already")
                else -> {
                    val found = exported[episode]
                    val inIt = found?.sources.orEmpty().filterNot { it.needsExport }
                    val best = inIt.firstOrNull { it.full }
                    when {
                        best != null -> fetch += MissingVideoFetch(id, label, episode.title, best.ref, best.name, best.size, best.why, null)
                        inIt.isNotEmpty() -> skip("none of its videos in the export looks like the whole episode: ${inIt.joinToString { it.name }}")
                        else -> skip(found?.none ?: "it has no video in the export")
                    }
                }
            }
        }
        if (dryRun) return MissingVideos(fetch, skipped, started = false)
        val started = fetch.mapNotNull { one ->
            try {
                val job = imports.start(one.episodeId.toString(), one.ref, replace = false)
                one.copy(importId = job.id)
            } catch (e: RuntimeException) {
                if (e !is IllegalArgumentException && e !is IllegalStateException) throw e
                skipped += SkippedVideoFetch(one.episodeId, one.episode, one.title, e.message ?: "it couldn't be started")
                null
            }
        }
        return MissingVideos(started, skipped, started = true)
    }
}
