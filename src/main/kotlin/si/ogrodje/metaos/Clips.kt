package si.ogrodje.metaos

import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import jakarta.persistence.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.text.Normalizer
import java.time.Duration
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

/** How a clip looks: CHILL, captions under the speaker and a quiet headline; BOLD, big words and a sticker */
enum class ClipStyle { CHILL, BOLD }

/** What a clip is rendered as, at its finals' size; its previews are half that */
enum class ClipFormat(val width: Int, val height: Int) {
    VERTICAL(1080, 1920),
    SQUARE(1080, 1080),
}

/**
 * Where a clip is: an agent's suggestion (none yet), a draft, waiting for the cameras or a turn at the clipper,
 * rendering; then ready, failed or cancelled, with the previews it had
 */
enum class ClipStatus(val on: Boolean) {
    SUGGESTED(false), DRAFT(false), QUEUED(true), RENDERING(true), READY(false), FAILED(false), CANCELLED(false);

    companion object {
        val ON = entries.filter { it.on }
    }
}

/** A preview, half size at 15 fps, under 10 MB, for the team to look at; or the finals, full size, the episode's files */
enum class ClipQuality { PREVIEW, FINAL }

enum class ClipCheckSeverity { ISSUE, NOTE }

enum class CameraAnalysisStatus(val on: Boolean) {
    QUEUED(true), ANALYSING(true), DONE(false), FAILED(false), CANCELLED(false);

    companion object {
        val ON = entries.filter { it.on }
    }
}

/** A clip is up to three minutes, of up to this many pieces of its video */
const val MAX_CLIP_SECONDS = 180.0
private const val MAX_PIECES = 30

/** Pauses longer than this, in seconds, are cut out of a clip, unless it keeps them */
const val DEFAULT_TIGHT = 0.45
private const val MAX_TIGHT = 10.0

private const val MAX_TITLE_LENGTH = 200
private const val MAX_HEADLINE_LENGTH = 120
private const val MAX_STICKER_LENGTH = 40
private const val MAX_WORD_LENGTH = 60
private const val MAX_FIXES = 100
private const val MAX_WHO = 100

// A file may end a little before what its transcript says was heard, as ffprobe and the provider round it apart
private const val PAST_THE_END = 0.5

/** How far around a clip's pieces, in seconds, the clipper is told what's said (Clips.wordsAround) */
const val WORDS_AROUND = 2.0

/** A range of the video, in its seconds */
data class ClipPiece(val start: Double, val end: Double)

/** BOLD's sticker, shown from when [word] is said, else from the start */
data class ClipSticker(val text: String, val word: String? = null)

/** Who's on screen from..to, in the video's seconds, rather than whoever speaks: a person on the episode, or a speaker */
data class ClipWho(val from: Double, val to: Double, val personId: UUID? = null, val speaker: String? = null)

/** How a word is written, whatever its case in the transcript */
data class ClipFix(val word: String, val replacement: String)

/**
 * A clip as MetaOS keeps it (clips.spec), which the clipper renders as its ClipSpec: its [pieces] of the video, cut at
 * its words, with pauses over [tight] seconds taken out (none: kept); its [style] and [formats]; what it says on it
 * ([headline], BOLD's [sticker], an end card); who's on screen ([focus]: a speaker or a person throughout, [who] for a
 * while); and how words are spelt ([fixes]). Functions, not properties, as JSON would have those too.
 */
data class ClipSpecData(
    val pieces: List<ClipPiece>,
    val tight: Double? = DEFAULT_TIGHT,
    val style: ClipStyle = ClipStyle.CHILL,
    val formats: List<ClipFormat> = listOf(ClipFormat.VERTICAL),
    val headline: String? = null,
    val sticker: ClipSticker? = null,
    val focus: String? = null,
    val who: List<ClipWho> = emptyList(),
    val fixes: List<ClipFix> = emptyList(),
    val endCard: Boolean = true,
) {
    /** How long its pieces are, together: the clip's length, before its pauses are cut */
    fun seconds() = pieces.sumOf { it.end - it.start }

    /** As the clipper takes it */
    fun forClipper() = ClipSpec(
        pieces = pieces.map { listOf(it.start, it.end) },
        tight = tight,
        style = style.name,
        formats = formats.map { it.name },
        headline = headline,
        sticker = sticker?.let { Sticker(it.text, it.word) },
        focus = focus,
        who = who.map { WhoSpan(it.from, it.to, it.personId?.toString(), it.speaker) },
        fixes = fixes.associate { it.word to it.replacement },
        endCard = endCard,
    )
}

/** A format's latest preview, in the private bucket under clips/<clip>/<render>/<format>/ */
data class ClipPreviewData(
    val format: ClipFormat,
    val renderId: UUID,
    val width: Int,
    val height: Int,
    val size: Long,
    val path: String,
    val gridPath: String?,
    val coverPath: String?,
)

/** What the clipper's checks found in a format's latest render, at a time in the clip (seconds) where it has one */
data class ClipCheckData(
    val format: ClipFormat?,
    val kind: String,
    val severity: ClipCheckSeverity,
    val at: Double?,
    val message: String,
)

/** A clip's preview as it's shown: what's in its row, with links signed for an hour */
data class ClipPreviewDto(
    val format: ClipFormat,
    val width: Int,
    val height: Int,
    val size: Long,
    val url: String?,
    val gridUrl: String?,
    val coverUrl: String?,
)

/**
 * A clip of one of an episode's videos (V50__clips.sql), cut by its transcript's words, rendered by its workflow
 * ([ClipRenderWorkflow]); made by [creatorId] (their Keycloak user ID, and their username then). Its JSON is sent as
 * text, which Postgres takes for JSON (stringtype=unspecified). The episode and the file are linked by ID, as comments
 * are; the clip is soft-deleted.
 */
@Entity
@Table(name = "clips")
class Clip(
    @Column(name = "episode_id", nullable = false) val episodeId: UUID,
    @Column(name = "media_id", nullable = false) val mediaId: UUID,
    @Column(nullable = false, columnDefinition = "text") val mediaName: String,
    @Column(name = "transcript_id") var transcriptId: UUID?,
    @Column(nullable = false, columnDefinition = "text") var title: String,
    // A ClipSpecData
    @Column(name = "spec", nullable = false, columnDefinition = "jsonb") var specJson: String,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    var status: ClipStatus,
    @Column(nullable = false, columnDefinition = "text") val creatorId: String,
    @Column(columnDefinition = "text") val creator: String?,
) {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    // What's rendering, or rendered last, and which of its formats
    @Enumerated(EnumType.STRING)
    @Column(columnDefinition = "text")
    var quality: ClipQuality? = null

    @Column(nullable = false, columnDefinition = "text[]") var formats: Array<String> = emptyArray()

    // By tens, while it's rendering
    var percent: Int? = null

    @Column(columnDefinition = "text") var error: String? = null

    var renderId: UUID? = null

    // Seconds, as rendered
    var duration: Double? = null

    // ClipPreviewData, a format each
    @Column(name = "previews", nullable = false, columnDefinition = "jsonb") var previewsJson: String = "[]"

    // ClipCheckData, each format's latest
    @Column(name = "checks", nullable = false, columnDefinition = "jsonb") var checksJson: String = "[]"

    // Why an agent suggested it (ClipSuggestionData), for one an agent found (ClipSuggestions.kt); and when a person
    // took the suggestion, which is a clip like any other then
    @Column(name = "suggestion", columnDefinition = "jsonb") var suggestionJson: String? = null
    var acceptedAt: OffsetDateTime? = null

    // Who asked for its latest render
    @Column(columnDefinition = "text") var requesterId: String? = null
    @Column(columnDefinition = "text") var requester: String? = null

    @Column(nullable = false) val createdAt: OffsetDateTime = now()
    var queuedAt: OffsetDateTime? = null
    var renderedAt: OffsetDateTime? = null

    // The trigger sets it too (set_updated_at), to its transaction's time
    @Column(nullable = false) var updatedAt: OffsetDateTime = now()
    var deletedAt: OffsetDateTime? = null

    @PreUpdate
    fun touch() {
        updatedAt = now()
    }

    override fun equals(other: Any?) = this === other || (other is Clip && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "Clip(id=$id, title=$title, status=$status)"
}

/** A clip's render's workflow's ID: one render of a clip at a time */
val Clip.workflowId: String get() = ClipRenderWorkflow.workflowId(checkNotNull(id))

/** An agent's suggestion nobody has accepted yet (accept_clip) nor dismissed (removed) */
val Clip.isSuggestion: Boolean get() = suggestionJson != null && acceptedAt == null

/**
 * A video's cameras (CameraAnalysisWorkflow), one row a file, analysed again in place: its angles, as the clipper's
 * CameraAngles, a seat a person set (manual) with its personId; the others' people are their speakers' (see
 * [Clips.angles]).
 */
@Entity
@Table(name = "clip_analyses")
class ClipAnalysis(
    @Column(name = "episode_id", nullable = false) val episodeId: UUID,
    @Column(name = "media_id", nullable = false) val mediaId: UUID,
    @Column(nullable = false, columnDefinition = "text") val mediaName: String,
    @Column(nullable = false, columnDefinition = "text") val workflowId: String,
) {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    @Column(name = "transcript_id") var transcriptId: UUID? = null

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    var status: CameraAnalysisStatus = CameraAnalysisStatus.QUEUED

    var width: Int? = null
    var height: Int? = null

    @Column(name = "angles", nullable = false, columnDefinition = "jsonb") var anglesJson: String = "[]"

    @Column(columnDefinition = "text") var sheetPath: String? = null
    @Column(columnDefinition = "text") var error: String? = null
    @Column(columnDefinition = "text") var requesterId: String? = null
    @Column(columnDefinition = "text") var requester: String? = null

    @Column(nullable = false) val createdAt: OffsetDateTime = now()
    @Column(nullable = false) var queuedAt: OffsetDateTime = now()
    var startedAt: OffsetDateTime? = null
    var endedAt: OffsetDateTime? = null
    @Column(nullable = false) var updatedAt: OffsetDateTime = now()

    @PreUpdate
    fun touch() {
        updatedAt = now()
    }

    override fun equals(other: Any?) = this === other || (other is ClipAnalysis && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "ClipAnalysis(id=$id, mediaName=$mediaName, status=$status)"
}

interface ClipsRepository : JpaRepository<Clip, UUID> {
    fun findByIdAndDeletedAtIsNull(id: UUID): Clip?
    fun findByEpisodeIdInAndDeletedAtIsNullOrderByCreatedAtDesc(episodeIds: Collection<UUID>): List<Clip>

    /** A video's clips, removed ones too */
    fun findByMediaId(mediaId: UUID): List<Clip>

    @Query("select c from Clip c where c.deletedAt is null and c.status in :statuses order by c.createdAt desc")
    fun findLatest(statuses: Collection<ClipStatus>, page: Pageable): List<Clip>

    @Query("select c from Clip c where c.deletedAt is null and c.episodeId = :episodeId and c.status in :statuses order by c.createdAt desc")
    fun findLatestOf(episodeId: UUID, statuses: Collection<ClipStatus>, page: Pageable): List<Clip>

    /** Read to change, so two asking at once take turns: the second sees what the first did */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Clip c where c.id = :id and c.deletedAt is null")
    fun lock(id: UUID): Clip?

    /** Ends one that's still on, as [status], and says so; not one that's ended meanwhile */
    @Modifying
    @Transactional
    @Query(
        "update Clip c set c.status = :status, c.error = :error, c.percent = null, c.renderedAt = :at " +
            "where c.id = :id and c.status in :on"
    )
    fun endIfOn(id: UUID, status: ClipStatus, error: String?, at: OffsetDateTime, on: Collection<ClipStatus> = ClipStatus.ON): Int
}

interface ClipAnalysesRepository : JpaRepository<ClipAnalysis, UUID> {
    fun findByMediaId(mediaId: UUID): ClipAnalysis?
    fun findByMediaIdIn(mediaIds: Collection<UUID>): List<ClipAnalysis>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from ClipAnalysis a where a.mediaId = :mediaId")
    fun lockByMedia(mediaId: UUID): ClipAnalysis?

    @Modifying
    @Transactional
    @Query("update ClipAnalysis a set a.status = :status, a.error = :error, a.endedAt = :at where a.id = :id and a.status in :on")
    fun endIfOn(
        id: UUID, status: CameraAnalysisStatus, error: String?, at: OffsetDateTime,
        on: Collection<CameraAnalysisStatus> = CameraAnalysisStatus.ON,
    ): Int
}

/** MetaOS's own agents (OAuth client metaos-agents) make drafts and previews; a person renders finals and sends them out */
fun calledByAgents(): Boolean = currentJwt()?.getClaimAsString("azp") == AGENTS_CLIENT

const val AGENTS_MAKE_NO_FINALS = "MetaOS's agents don't render clips' finals, nor send clips to YouTube: a person does, " +
    "once they've seen its preview"

const val AGENTS_ACCEPT_NONE = "MetaOS's agents don't accept suggested clips: a person does, once they've seen its preview"

// What a suggestion is until a person takes it
private fun suggestedOnly(clip: Clip) = "\"${clip.title}\" is a suggestion: accept it first (accept_clip), then change it or render its finals"

/** Seconds as [h:]mm:ss, with its tenths where it has them, e.g. 12:30.5 */
fun clipTime(seconds: Double): String {
    val tenths = Math.round(seconds * 10)
    val whole = tenths / 10
    val clock = if (whole >= 3600) "%d:%02d:%02d".format(whole / 3600, whole % 3600 / 60, whole % 60)
    else "%d:%02d".format(whole / 60, whole % 60)
    return if (tenths % 10 == 0L) clock else "$clock.${tenths % 10}"
}

private fun range(piece: ClipPiece) = "${clipTime(piece.start)}-${clipTime(piece.end)}"

/** A time in a video as it's written: seconds (750.5), or [h:]mm:ss with a fraction (12:30.5, 1:02:03) */
fun parseClipTime(text: String): Double {
    val parts = text.trim().split(':')
    require(parts.size in 1..3 && parts.all { it.isNotBlank() }) { "\"$text\" isn't a time: seconds, or [h:]mm:ss" }
    val numbers = parts.map { requireNotNull(it.trim().toDoubleOrNull()) { "\"$text\" isn't a time: seconds, or [h:]mm:ss" } }
    require(numbers.dropLast(1).all { it == Math.floor(it) && it >= 0 } && (numbers.size == 1 || numbers.drop(1).all { it < 60 })) {
        "\"$text\" isn't a time: seconds, or [h:]mm:ss"
    }
    return numbers.fold(0.0) { total, part -> total * 60 + part }
}

/** Pieces as they're written, e.g. "12:30-13:05, 13:40.5-14:02": start-end, several by commas or semicolons */
fun parseClipPieces(text: String): List<ClipPiece> =
    text.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }.map { written ->
        val bounds = written.split(Regex("\\s*(?:–|—|\\.\\.|-)\\s*")).filter { it.isNotBlank() }
        require(bounds.size == 2) { "\"$written\" isn't a piece: start-end, e.g. 12:30-13:05" }
        ClipPiece(parseClipTime(bounds[0]), parseClipTime(bounds[1]))
    }

/** A name in a file's name: lowercase ASCII words, by dashes */
private fun slug(text: String, max: Int = 40): String =
    Normalizer.normalize(text, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase()
        .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(max).trim('-')

/** A final's file's name, e.g. S05E08-clip-zakaj-so-ure-lazne-vertical.mp4 */
fun clipFileName(code: String?, title: String, format: ClipFormat): String {
    val named = slug(title.removePrefix("$code:").ifBlank { title }).ifEmpty { "clip" }
    return listOfNotNull(code, "clip", named, format.name.lowercase()).joinToString("-") + ".mp4"
}

/**
 * Clips, for MCP (ClipsMCP) and GraphQL (ClipsGraphQL) alike: making and changing them, by an episode's video and its
 * transcript's words; rendering their previews and finals, in their workflow ([ClipRenderWorkflow]), which analyses the
 * video's cameras first ([CameraAnalysisWorkflow]); cancelling and removing them. The team's only. Rendering needs
 * Temporal (TEMPORAL_ADDRESS), the bucket and a clipper; making and reading need neither.
 */
@Component
class Clips(
    private val client: ObjectProvider<WorkflowClient>,
    private val storage: ObjectProvider<Storage>,
    private val episodes: EpisodesRepository,
    private val episodePeople: EpisodePeopleRepository,
    private val media: MediaFilesRepository,
    private val transcripts: TranscriptsRepository,
    private val transcriptions: Transcriptions,
    private val clips: ClipsRepository,
    private val analyses: ClipAnalysesRepository,
    private val accounts: Accounts,
    private val jsonMapper: JsonMapper,
    transactionManager: PlatformTransactionManager,
    @Value("\${metaos.clips.progress-every:15s}") private val progressEvery: Duration,
    @Value("\${metaos.clips.cameras-every:30s}") private val camerasEvery: Duration,
    @Value("\${metaos.clips.retry-after:30s}") private val retryAfter: Duration,
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    // Its own, for after a transaction's commit, when the one that committed can't take more
    private val separately = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    private fun workflows() = checkNotNull(client.ifAvailable) { "MetaOS runs no workflows (TEMPORAL_ADDRESS), so it can't render clips" }

    fun findEpisode(ref: String) = requireNotNull(episodes.findByRef(ref)) { "Episode $ref not found" }

    private fun Episode.label() = code ?: "\"$title\""

    /** A clip that isn't removed */
    fun find(id: UUID): Clip = requireNotNull(clips.findByIdAndDeletedAtIsNull(id)) { "No clip $id" }

    fun spec(clip: Clip): ClipSpecData = jsonMapper.readValue(clip.specJson)
    fun previews(clip: Clip): List<ClipPreviewData> = jsonMapper.readValue(clip.previewsJson)
    fun checks(clip: Clip): List<ClipCheckData> = jsonMapper.readValue(clip.checksJson)
    fun write(value: Any): String = jsonMapper.writeValueAsString(value)

    /** The episode's people who may be on screen: not its candidates */
    private fun onEpisode(episode: Episode): List<Person> =
        episodePeople.findByEpisodeWithPerson(episode).filter { it.role != Role.CANDIDATE }.map { it.person }.distinctBy { it.id }

    // The one asked for, else the episode's full video; never a clip, nor audio
    private fun pickVideo(episode: Episode, mediaId: UUID?): MediaFile {
        val files = media.findByEpisodeIdInOrderByUploadedAtAsc(listOf(checkNotNull(episode.id)))
        val file = if (mediaId != null) requireNotNull(files.find { it.id == mediaId }) { "${episode.label()} has no file $mediaId" }
        else requireNotNull(files.find { it.kind == MediaKind.FULL_VIDEO }) {
            "${episode.label()} has no full video to make a clip of: fetch it from its Dropbox, Koofr, YouTube's export or Patreon and " +
                "transcribe it (prepare_episode_for_clips), upload one on its page, or say which file"
        }
        require(file.kind != MediaKind.CLIP) { "${file.name} is a clip; a clip is made of the episode's own video" }
        require(file.kind.video) { "${file.name} is audio; a clip is made of video" }
        return file
    }

    /** The video a clip of [episode] would be of: [mediaId], else its full video; none while it has no full video */
    fun videoOf(episode: Episode, mediaId: UUID?): MediaFile? =
        if (mediaId == null && media.findByEpisodeIdInOrderByUploadedAtAsc(listOf(checkNotNull(episode.id))).none { it.kind == MediaKind.FULL_VIDEO }) null
        else pickVideo(episode, mediaId)

    /** The IDs of [episode]'s people who may be on screen */
    fun peopleOn(episode: Episode): Set<UUID> = onEpisode(episode).mapNotNull { it.id }.toSet()

    private fun hasSpeakers(transcript: Transcript) = jsonMapper.readValue<List<TranscriptSpeaker>>(transcript.speakers).isNotEmpty()

    /**
     * The transcript a clip of [mediaId] is cut by: of what's said in it, with its words; one that tells speakers apart
     * first (Soniox's), then the latest
     */
    fun sourceTranscript(mediaId: UUID): Transcript? =
        transcripts.findByMediaId(mediaId).filter { it.language == it.spokenLanguage && it.words > 0 }
            .sortedWith(compareByDescending<Transcript> { hasSpeakers(it) }.thenByDescending { it.createdAt })
            .firstOrNull()

    /** The transcript [clip] is cut by: its own, else, once that's removed, the file's now */
    fun transcriptOf(clip: Clip): Transcript? =
        clip.transcriptId?.let { transcripts.findByIdOrNull(it) } ?: sourceTranscript(clip.mediaId)

    private fun requireTranscript(file: MediaFile): Transcript = requireNotNull(sourceTranscript(checkNotNull(file.id))) {
        "${file.name} has no transcript with its words to cut a clip by: transcribe it first (prepare_episode_for_clips, " +
            "or transcribe_episode, by soniox to tell its speakers apart)"
    }

    /** The words said in [pieces] (each by where its middle is), in the video's seconds, by their speakers' labels */
    fun words(content: TranscriptContent, pieces: List<ClipPiece>): List<ClipWord> =
        content.segments.flatMap { segment ->
            segment.words.filter { word ->
                val middle = (word.start + word.end) / 2
                pieces.any { middle >= it.start && middle < it.end }
            }.map { ClipWord(it.start, it.end, it.text, segment.speaker) }
        }.sortedBy { it.start }

    /**
     * The words said from [WORDS_AROUND] seconds before each of [pieces] to as long after it, as the clipper is told
     * them when it renders: for the hold at its end and the edges of its cuts. What the clip says is [words]'.
     */
    fun wordsAround(content: TranscriptContent, pieces: List<ClipPiece>): List<ClipWord> =
        words(content, pieces.map { ClipPiece(maxOf(0.0, it.start - WORDS_AROUND), it.end + WORDS_AROUND) })

    /** [words] as they're written on the clip: each one a fix is for (whatever its case, without its punctuation) fixed */
    fun fixed(words: List<ClipWord>, fixes: List<ClipFix>): List<ClipWord> {
        if (fixes.isEmpty()) return words
        val byWord = fixes.associateBy { it.word.lowercase() }
        return words.map { word ->
            val core = word.text.trim { !it.isLetterOrDigit() }
            val fix = byWord[word.text.lowercase()]?.let { return@map word.copy(text = it.replacement) }
                ?: core.takeIf { it.isNotEmpty() }?.let { byWord[it.lowercase()] }
                ?: return@map word
            word.copy(text = word.text.replaceFirst(core, fix.replacement))
        }
    }

    /** What's said in [clip], fixes applied, from its transcript; none without one */
    fun words(clip: Clip): List<ClipWord> {
        val transcript = transcriptOf(clip) ?: return emptyList()
        val spec = spec(clip)
        return fixed(words(transcriptions.content(transcript), spec.pieces), spec.fixes)
    }

    /** Its words for several clips, each transcript read once */
    fun words(of: Collection<Clip>): Map<Clip, List<ClipWord>> {
        val contents = mutableMapOf<UUID, TranscriptContent?>()
        return of.associateWith { clip ->
            val transcript = transcriptOf(clip) ?: return@associateWith emptyList()
            val content = contents.getOrPut(checkNotNull(transcript.id)) { runCatching { transcriptions.content(transcript) }.getOrNull() }
                ?: return@associateWith emptyList()
            val spec = spec(clip)
            fixed(words(content, spec.pieces), spec.fixes)
        }
    }

    private fun text(value: String?, max: Int, what: String): String? = value?.trim()?.ifEmpty { null }?.also {
        require(it.length <= max) { "$what can be at most $max characters long" }
        require(it.none { char -> char.isISOControl() }) { "$what is on one line" }
    }

    /**
     * [spec] as it's kept, checked against the video [file], its [transcript] and the [episode]'s people: its pieces in
     * order, inside the video, at most three minutes together, with words in them; its texts trimmed, empty ones none;
     * who's on screen a speaker of the transcript or a person on the episode
     */
    private fun validated(spec: ClipSpecData, file: MediaFile, transcript: Transcript, episode: Episode): ClipSpecData {
        require(spec.pieces.isNotEmpty()) { "A clip needs a range of the video: where it starts and ends" }
        require(spec.pieces.size <= MAX_PIECES) { "A clip is up to $MAX_PIECES pieces of the video" }
        for (piece in spec.pieces) {
            require(piece.start.isFinite() && piece.end.isFinite() && piece.start >= 0) { "A piece is from a time in the video to a later one" }
            require(piece.end > piece.start) { "A piece ends after it starts, which ${range(piece)} doesn't" }
        }
        spec.pieces.zipWithNext().forEach { (before, after) ->
            require(after.start >= before.end) { "Pieces go in order and don't overlap: ${range(after)} starts before ${range(before)} ends" }
        }
        file.info.duration?.let { duration ->
            val last = spec.pieces.last()
            require(last.end <= duration + PAST_THE_END) { "${file.name} is ${clipTime(duration)} long, so ${range(last)} goes past its end" }
        }
        require(spec.seconds() <= MAX_CLIP_SECONDS + 1e-6) {
            "A clip is up to ${MAX_CLIP_SECONDS.toInt() / 60} minutes; these pieces are ${clipTime(spec.seconds())} together"
        }
        require(spec.formats.isNotEmpty()) { "A clip needs a format: VERTICAL, SQUARE or both" }
        require(spec.tight == null || (spec.tight > 0 && spec.tight <= MAX_TIGHT)) {
            "tight is the longest pause a clip keeps, in seconds, more than 0 and up to ${MAX_TIGHT.toInt()}; with none, it keeps them all"
        }

        val speakers = jsonMapper.readValue<List<TranscriptSpeaker>>(transcript.speakers).map { it.label }
        val people = onEpisode(episode).mapNotNull { it.id }.toSet()
        fun person(id: UUID): UUID = id.also {
            require(it in people) { "Person $it isn't on ${episode.label()}; who's on screen is someone on it, or a speaker" }
        }
        fun speaker(asked: String): String = speakerLabel(asked).also {
            require(it in speakers) {
                if (speakers.isEmpty()) "${transcript.mediaName}'s transcript by ${transcript.provider} doesn't tell its speakers apart"
                else "${transcript.mediaName}'s transcript has no ${speakerTitle(it)}; it has ${speakers.joinToString { label -> speakerTitle(label) }}"
            }
        }
        val focus = spec.focus?.trim()?.ifEmpty { null }?.let { asked -> asked.toUuidOrNull()?.let { person(it).toString() } ?: speaker(asked) }
        require(spec.who.size <= MAX_WHO) { "A clip says who's on screen at most $MAX_WHO times" }
        val who = spec.who.map {
            require(it.from.isFinite() && it.to.isFinite() && it.from >= 0 && it.to > it.from) { "Who's on screen is from a time in the video to a later one" }
            require((it.personId == null) != (it.speaker.isNullOrBlank())) { "Who's on screen is a person or a speaker, one of them" }
            ClipWho(it.from, it.to, it.personId?.let(::person), it.speaker?.takeIf { s -> s.isNotBlank() }?.let(::speaker))
        }.sortedBy { it.from }
        require(spec.fixes.size <= MAX_FIXES) { "A clip fixes at most $MAX_FIXES words" }
        val fixes = spec.fixes.map {
            ClipFix(
                requireNotNull(text(it.word, MAX_WORD_LENGTH, "A word to fix")) { "A fix needs the word it fixes" },
                requireNotNull(text(it.replacement, MAX_WORD_LENGTH, "A word's fix")) { "A fix needs how the word is written" },
            )
        }
        require(fixes.map { it.word.lowercase() }.distinct().size == fixes.size) { "A word is fixed once" }
        val sticker = spec.sticker?.let { sticker ->
            text(sticker.text, MAX_STICKER_LENGTH, "A sticker")?.let { ClipSticker(it, text(sticker.word, MAX_WORD_LENGTH, "A sticker's word")) }
        }

        val checked = spec.copy(
            formats = spec.formats.distinct(),
            headline = text(spec.headline, MAX_HEADLINE_LENGTH, "A headline"),
            sticker = sticker,
            focus = focus,
            who = who,
            fixes = fixes,
        )
        val heard = words(transcriptions.content(transcript), checked.pieces)
        require(heard.isNotEmpty()) {
            "Nobody speaks in ${checked.pieces.joinToString(", ") { range(it) }}, as ${transcript.mediaName}'s transcript has it; " +
                "a clip is cut at its words"
        }
        return checked
    }

    // A clip's title, else its episode's code and its headline (else the episode's title)
    private fun titled(title: String?, episode: Episode, headline: String?): String =
        text(title, MAX_TITLE_LENGTH, "A clip's title")
            ?: listOfNotNull(episode.code, headline ?: episode.title).joinToString(": ").take(MAX_TITLE_LENGTH)

    /**
     * Makes a clip of the episode's video ([mediaId], else its full video), by the spec, titled [title], else by its
     * episode's code and its headline; and renders its previews when it's to ([render])
     */
    @Transactional
    fun create(ref: String, mediaId: UUID?, title: String?, spec: ClipSpecData, render: Boolean): Clip {
        if (render) workflows()
        val jwt = checkNotNull(currentJwt()) { "Not signed in" }
        val episode = findEpisode(ref)
        val file = pickVideo(episode, mediaId)
        val transcript = requireTranscript(file)
        val checked = validated(spec, file, transcript, episode)
        val clip = clips.saveAndFlush(
            Clip(
                episodeId = checkNotNull(episode.id),
                mediaId = checkNotNull(file.id),
                mediaName = file.name,
                transcriptId = transcript.id,
                title = titled(title, episode, checked.headline),
                specJson = write(checked),
                status = ClipStatus.DRAFT,
                creatorId = checkNotNull(jwt.subject) { "The token doesn't say who's signed in" },
                creator = jwt.getClaimAsString("preferred_username"),
            )
        )
        return if (render) queue(clip, ClipQuality.PREVIEW, checked.formats) else clip
    }

    /**
     * Changes a clip's [title] (empty: back to its episode's code and headline) and [spec], when they're given; one
     * whose spec changed is a draft again, until it's rendered. Not while it's rendering.
     */
    @Transactional
    fun update(id: UUID, title: String?, spec: ClipSpecData?): Clip {
        val clip = requireNotNull(clips.lock(id)) { "No clip $id" }
        settle(clip)
        require(!clip.isSuggestion) { suggestedOnly(clip) }
        require(!clip.status.on) { "\"${clip.title}\" is rendering; cancel it first, or wait for it" }
        val episode = requireNotNull(episodes.findByIdOrNull(clip.episodeId)) { "\"${clip.title}\"'s episode was deleted" }
        val current = spec(clip)
        if (spec != null) {
            val file = requireNotNull(media.findByIdOrNull(clip.mediaId)) { "${clip.mediaName} was removed, so \"${clip.title}\" can't change" }
            val transcript = requireTranscript(file)
            val checked = validated(spec, file, transcript, episode)
            if (checked != current || transcript.id != clip.transcriptId) {
                clip.specJson = write(checked)
                clip.transcriptId = transcript.id
                clip.status = ClipStatus.DRAFT
                clip.error = null
            }
        }
        if (title != null) clip.title = titled(title, episode, spec(clip).headline)
        return clips.saveAndFlush(clip)
    }

    /**
     * Renders a clip: its previews, or its [final]s (not for MetaOS's agents), of [formats] (by default all of its own).
     * One that's rendering the same already is answered as it is; another render waits for it to end.
     */
    @Transactional
    fun render(id: UUID, final: Boolean, formats: List<ClipFormat>?): Clip {
        if (final && calledByAgents()) throw AccessDeniedException(AGENTS_MAKE_NO_FINALS)
        workflows()
        val quality = if (final) ClipQuality.FINAL else ClipQuality.PREVIEW
        val clip = requireNotNull(clips.lock(id)) { "No clip $id" }
        require(!(final && clip.isSuggestion)) { suggestedOnly(clip) }
        settle(clip)
        if (clip.status.on) {
            require(clip.quality == quality) {
                "\"${clip.title}\" is rendering its ${clip.quality?.name?.lowercase() ?: "preview"}s; wait for it, or cancel it first"
            }
            return clip
        }
        val spec = spec(clip)
        val asked = formats?.distinct()?.ifEmpty { null } ?: spec.formats
        require(spec.formats.containsAll(asked)) {
            "\"${clip.title}\" is ${spec.formats.joinToString(" and ") { it.name }}; add ${(asked - spec.formats.toSet()).joinToString(" and ") { it.name }} to its formats first"
        }
        val file = requireNotNull(media.findByIdOrNull(clip.mediaId)) { "${clip.mediaName} was removed, so \"${clip.title}\" can't be rendered" }
        // Its own transcript, else, once that's removed, the file's now
        if (clip.transcriptId?.let(transcripts::existsById) != true) clip.transcriptId = requireTranscript(file).id
        return queue(clip, quality, asked)
    }

    // Waiting for its turn, as whoever's signed in asked, else [by]; its workflow starts once that's in
    private fun queue(clip: Clip, quality: ClipQuality, formats: List<ClipFormat>, by: Actor? = null): Clip {
        val jwt = currentJwt()
        clip.status = ClipStatus.QUEUED
        clip.quality = quality
        clip.formats = formats.map { it.name }.toTypedArray()
        clip.percent = null
        clip.error = null
        clip.requesterId = jwt?.subject ?: by?.id
        clip.requester = jwt?.getClaimAsString("preferred_username") ?: by?.name
        clip.queuedAt = now()
        val queued = clips.saveAndFlush(clip)
        val order = RenderOrder(
            clipId = checkNotNull(queued.id),
            mediaId = queued.mediaId,
            quality = quality,
            formats = formats,
            requesterId = queued.requesterId,
            requester = queued.requester,
            progressMillis = progressEvery.toMillis(),
            camerasMillis = camerasEvery.toMillis(),
            retryMillis = retryAfter.toMillis(),
        )
        afterCommit { startRender(order) }
        return queued
    }

    private fun startRender(order: RenderOrder) {
        val workflow = workflows().newWorkflowStub(
            ClipRenderWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(ClipRenderWorkflow.workflowId(order.clipId))
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
                .build(),
        )
        try {
            WorkflowClient.start(workflow::render, order)
        } catch (e: WorkflowExecutionAlreadyStarted) {
            separately.execute { clips.endIfOn(order.clipId, ClipStatus.FAILED, "Its render before was still ending; render it again", now()) }
        } catch (e: RuntimeException) {
            logger.warn("The render of clip {} didn't start", order.clipId, e)
            separately.execute { clips.endIfOn(order.clipId, ClipStatus.FAILED, "Its workflow didn't start: ${e.message}", now()) }
        }
    }

    // Once the transaction that asked is in, so the workflow finds what it asked for; or right away without one
    private fun afterCommit(action: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return action()
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = action()
        })
    }

    /**
     * Saves an agent's [moments] of [file] as suggested clips of [episode], for [by], who asked for them
     * (ClipSuggestions.kt): each checked as one made by hand is, and left out where it isn't one, with why in the log;
     * titled by the episode's code and headline. Their previews render with [previews], each taking its turn at the
     * clipper. Best first.
     */
    fun suggest(
        episode: Episode,
        file: MediaFile,
        transcript: Transcript,
        moments: List<Pair<ClipSpecData, ClipSuggestionData>>,
        by: Actor,
        previews: Boolean,
    ): List<Clip> = moments.mapNotNull { (spec, suggestion) ->
        val checked = try {
            validated(spec, file, transcript, episode)
        } catch (e: IllegalArgumentException) {
            logger.info("Left out a moment of {}, {}: {}", file.name, spec.pieces.joinToString { range(it) }, e.message)
            return@mapNotNull null
        }
        val clip = clips.saveAndFlush(
            Clip(
                episodeId = checkNotNull(episode.id),
                mediaId = checkNotNull(file.id),
                mediaName = file.name,
                transcriptId = transcript.id,
                title = titled(null, episode, checked.headline),
                specJson = write(checked),
                status = ClipStatus.SUGGESTED,
                creatorId = by.id ?: AGENTS_CLIENT,
                creator = by.name,
            ).apply { suggestionJson = write(suggestion) }
        )
        if (previews && client.ifAvailable != null) queue(clip, ClipQuality.PREVIEW, checked.formats, by) else clip
    }

    /** What an agent said of a clip it suggested; none for one a person made */
    fun suggestion(clip: Clip): ClipSuggestionData? = clip.suggestionJson?.let { jsonMapper.readValue(it) }

    /**
     * Takes an agent's suggestion (not for MetaOS's agents): a clip like any other then, a draft until it's rendered,
     * with its previews and spec, and its suggestion, which says where it came from. One that's taken is as it is.
     */
    @Transactional
    fun accept(id: UUID): Clip {
        if (calledByAgents()) throw AccessDeniedException(AGENTS_ACCEPT_NONE)
        val clip = requireNotNull(clips.lock(id)) { "No clip $id" }
        require(clip.suggestionJson != null) { "\"${clip.title}\" isn't a suggestion: a person made it" }
        if (clip.acceptedAt != null) return clip
        clip.acceptedAt = now()
        if (clip.status == ClipStatus.SUGGESTED) clip.status = ClipStatus.DRAFT
        return clips.saveAndFlush(clip)
    }

    /**
     * The moments of [mediaId] a suggestion shouldn't be: its clips', and those of the suggestions a person dismissed
     * (removed without taking them)
     */
    fun taken(mediaId: UUID): List<Clip> =
        clips.findByMediaId(mediaId).filter { it.deletedAt == null || (it.suggestionJson != null && it.acceptedAt == null) }

    /** Stops a clip's render: its workflow, and with it the clipper; it keeps the previews it had */
    fun cancel(id: UUID): Clip {
        val clip = find(id)
        require(clip.status.on) { "\"${clip.title}\" isn't rendering" }
        val workflow = client.ifAvailable?.newUntypedWorkflowStub(clip.workflowId)
        val cancelling = workflow != null && !ended(clip.workflowId, clip.queuedAt ?: clip.createdAt) && try {
            workflow.cancel()
            true
        } catch (e: WorkflowNotFoundException) {
            false
        }
        if (!cancelling) clips.endIfOn(id, ClipStatus.CANCELLED, null, now())
        return find(id)
    }

    /**
     * Removes a clip, stopping its render; its finals stay the episode's files, until they're removed there. A suggestion
     * nobody took is dismissed so, and the next run that finds moments leaves its moment be (taken).
     */
    @Transactional
    fun remove(id: UUID): Clip {
        val clip = requireNotNull(clips.lock(id)) { "No clip $id" }
        if (clip.status.on) {
            client.ifAvailable?.let { workflows ->
                runCatching { workflows.newUntypedWorkflowStub(clip.workflowId).cancel() }
                    .onFailure { logger.info("Clip {}'s render wasn't on to cancel: {}", id, it.message) }
            }
            clip.status = ClipStatus.CANCELLED
            clip.percent = null
            clip.renderedAt = now()
        }
        clip.deletedAt = now()
        return clips.saveAndFlush(clip)
    }

    /**
     * Clips, the latest first: those in [statuses], of [episode] and in [style] where they're given, and with
     * [suggested], only the suggestions nobody's taken (true) or all but them (false), at most [limit]; those on whose
     * workflow ended without saying so (e.g. terminated) as failed
     */
    fun list(statuses: Collection<ClipStatus>, style: ClipStyle?, episode: UUID?, limit: Int, suggested: Boolean? = null): List<Clip> {
        fun find(): List<Clip> {
            // The style is in the spec: all are read then, as there are only so many; and so for suggestions
            val page = PageRequest.of(0, if (style == null && suggested == null) limit.coerceIn(1, 1000) else 5000)
            val found = if (episode != null) clips.findLatestOf(episode, statuses, page) else clips.findLatest(statuses, page)
            return found.filter { (style == null || spec(it).style == style) && (suggested == null || it.isSuggestion == suggested) }.take(limit)
        }
        val found = find()
        return if (found.filter { it.status.on }.count(::settled) > 0) find() else found
    }

    /** A clip by its ID, as it is now: one on whose workflow ended without saying so as failed */
    fun get(id: UUID): Clip {
        val clip = find(id)
        return if (clip.status.on && settled(clip)) find(id) else clip
    }

    /** Several episodes' clips, in one query, the latest first */
    fun of(episodes: Collection<Episode>): Map<Episode, List<Clip>> {
        val byEpisode = clips.findByEpisodeIdInAndDeletedAtIsNullOrderByCreatedAtDesc(episodes.mapNotNull { it.id }).groupBy { it.episodeId }
        return episodes.associateWith { byEpisode[it.id].orEmpty() }
    }

    /**
     * Whether a workflow's run that was asked for at [asked] ended: the latest run of [workflowId], which started once
     * it was asked for, no longer runs; or, with no such run (none yet, or an earlier one's), a minute after it was asked
     * for, as it starts once that's in
     */
    private fun ended(workflowId: String, asked: OffsetDateTime): Boolean {
        val workflows = client.ifAvailable ?: return false
        val run = try {
            workflows.newUntypedWorkflowStub(workflowId).describe()
        } catch (e: WorkflowNotFoundException) {
            null
        }
        // Give or take Temporal's clock against MetaOS's
        val ours = run != null && !run.startTime.isBefore(asked.toInstant().minusSeconds(5))
        return if (ours) run.status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        else asked.isBefore(now().minusMinutes(1))
    }

    // One that's on whose workflow ended without saying how it went, e.g. terminated, as failed; whether it was
    private fun settled(clip: Clip): Boolean = clip.status.on && ended(clip.workflowId, clip.queuedAt ?: clip.createdAt) &&
        clips.endIfOn(checkNotNull(clip.id), ClipStatus.FAILED, "Its workflow ended without saying how it went", now()) > 0

    // The same, on a clip that's being changed
    private fun settle(clip: Clip) {
        if (clip.status.on && ended(clip.workflowId, clip.queuedAt ?: clip.createdAt)) {
            clip.status = ClipStatus.FAILED
            clip.error = "Its workflow ended without saying how it went"
            clip.percent = null
        }
    }

    /**
     * Their places in line at the clipper, 1 next, of those QUEUED, as its slots have them (Slots.kt); one waiting for
     * its video's cameras goes by where their analysis is
     */
    fun places(of: Collection<Clip>): Map<UUID, Int> {
        val queued = of.filter { it.status == ClipStatus.QUEUED }
        if (queued.isEmpty()) return emptyMap()
        val workflows = client.ifAvailable ?: return emptyMap()
        val slots = runCatching {
            workflows.newWorkflowStub(SlotsWorkflow::class.java, SlotsWorkflow.workflowId(CLIPPER_SLOT)).state()
        }.getOrNull() ?: return emptyMap()
        return queued.mapNotNull { clip ->
            val cameras = CameraAnalysisWorkflow.workflowId(clip.mediaId)
            val place = slots.waiting.indexOf(clip.workflowId).takeIf { it >= 0 }?.plus(1)
                ?: slots.waiting.indexOf(cameras).takeIf { it >= 0 }?.plus(1)
                ?: 1.takeIf { cameras in slots.holders }
            place?.let { checkNotNull(clip.id) to it }
        }.toMap()
    }

    /** Who made each, by their Keycloak user ID: their person's name, or else their username */
    fun creators(of: Collection<Clip>): Map<Clip, String> {
        val people = accounts.people(of.map { it.creatorId })
        return of.associateWith { people[it.creatorId]?.name ?: it.creator ?: "Someone" }
    }

    /** A clip's previews, with links signed for an hour; none without the bucket */
    fun previewDtos(clip: Clip): List<ClipPreviewDto> {
        val bucket = storage.ifAvailable
        fun signed(path: String?) = path?.let { bucket?.downloadUrl(it, LINKS_FOR)?.toString() }
        return previews(clip).sortedBy { it.format }.map {
            ClipPreviewDto(it.format, it.width, it.height, it.size, signed(it.path), signed(it.gridPath), signed(it.coverPath))
        }
    }

    /** The finals of several clips, the episode's files of kind CLIP, a format each */
    fun finals(of: Collection<Clip>): Map<Clip, List<MediaFile>> {
        val byClip = media.findByEpisodeIdInOrderByUploadedAtAsc(of.map { it.episodeId }.toSet())
            .filter { it.clipId != null }.groupBy { it.clipId }
        return of.associateWith { clip -> byClip[clip.id].orEmpty().sortedBy { it.clipFormat } }
    }

    // ---- The cameras

    fun angles(analysis: ClipAnalysis): List<CameraAngle> = jsonMapper.readValue(analysis.anglesJson)

    /** A video's camera analysis, as it is now: one on whose workflow ended without saying so as failed */
    fun analysis(mediaId: UUID): ClipAnalysis? {
        val analysis = analyses.findByMediaId(mediaId) ?: return null
        if (analysis.status.on && ended(analysis.workflowId, analysis.queuedAt)) {
            analyses.endIfOn(checkNotNull(analysis.id), CameraAnalysisStatus.FAILED, "Its workflow ended without saying how it went", now())
            return analyses.findByMediaId(mediaId)
        }
        return analysis
    }

    /**
     * Its angles with who sits in each seat: the person set there, else the person its speaker is in the transcript
     * it was matched to, once they're named
     */
    fun anglesWithPeople(analysis: ClipAnalysis): List<CameraAngle> {
        val stored = angles(analysis)
        val named = analysis.transcriptId?.let { transcripts.findByIdOrNull(it) }?.let { transcriptions.speakers(it) }.orEmpty()
            .mapNotNull { speaker -> speaker.personId?.let { speaker.label to it.toString() } }.toMap()
        return stored.map { angle ->
            angle.copy(seats = angle.seats.map { seat -> if (seat.manual) seat else seat.copy(personId = seat.speaker?.let(named::get)) })
        }
    }

    /** The episode's video [mediaId], to analyse its cameras: video, not a clip */
    fun video(mediaId: UUID): MediaFile {
        val file = requireNotNull(media.findByIdOrNull(mediaId)) { "No video file $mediaId" }
        require(file.kind != MediaKind.CLIP) { "${file.name} is a clip; its episode's own video has the cameras" }
        require(file.kind.video) { "${file.name} is audio, with no cameras" }
        return file
    }

    /** One of the episode's videos: [mediaId]'s, else its full video */
    fun video(ref: String, mediaId: UUID?): MediaFile = pickVideo(findEpisode(ref), mediaId)

    /**
     * Analyses a video's cameras, in its workflow: again only when it's to be ([again]), or when it failed or was
     * cancelled; one that's on is answered as it is
     */
    @Transactional
    fun analyse(mediaId: UUID, again: Boolean): ClipAnalysis {
        workflows()
        val jwt = currentJwt()
        return requestAnalysis(video(mediaId), again, Actor(jwt?.subject, jwt?.getClaimAsString("preferred_username")))
    }

    /** As [analyse], for [actor], e.g. the render that needs it; in a transaction, after which its workflow starts */
    fun requestAnalysis(file: MediaFile, again: Boolean, actor: Actor): ClipAnalysis {
        val fileId = checkNotNull(file.id)
        val had = analyses.lockByMedia(fileId)
        if (had != null) {
            if (had.status.on && !ended(had.workflowId, had.queuedAt)) return had
            if (had.status == CameraAnalysisStatus.DONE && !again) return had
        }
        val analysis = had ?: ClipAnalysis(file.episodeId, fileId, file.name, CameraAnalysisWorkflow.workflowId(fileId))
        analysis.status = CameraAnalysisStatus.QUEUED
        analysis.error = null
        analysis.transcriptId = sourceTranscript(fileId)?.id
        analysis.requesterId = actor.id
        analysis.requester = actor.name
        analysis.queuedAt = now()
        analysis.startedAt = null
        analysis.endedAt = null
        val saved = try {
            analyses.saveAndFlush(analysis)
        } catch (e: DataIntegrityViolationException) {
            // Another asked for it at the same time, and it's theirs
            throw IllegalStateException("${file.name}'s cameras are being analysed already", e)
        }
        val order = AnalysisOrder(checkNotNull(saved.id), fileId, saved.requesterId, saved.requester, retryAfter.toMillis())
        afterCommit { startAnalysis(order) }
        return saved
    }

    private fun startAnalysis(order: AnalysisOrder) {
        val workflow = workflows().newWorkflowStub(
            CameraAnalysisWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(CameraAnalysisWorkflow.workflowId(order.mediaId))
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                .build(),
        )
        try {
            WorkflowClient.start(workflow::analyse, order)
        } catch (e: RuntimeException) {
            logger.warn("The camera analysis of {} didn't start", order.mediaId, e)
            separately.execute {
                analyses.endIfOn(order.analysisId, CameraAnalysisStatus.FAILED, "Its workflow didn't start: ${e.message}", now())
            }
        }
    }

    /**
     * Says [person] sits in [seat] of [angle] (A1, ...), which analysing the video again keeps; with none, the seat
     * goes by its speaker again
     */
    @Transactional
    fun setSeat(analysisId: UUID, angle: String, seat: Int, person: UUID?): ClipAnalysis {
        val analysis = requireNotNull(analyses.findByIdOrNull(analysisId)) { "No camera analysis $analysisId" }
        val angles = angles(analysis)
        require(angles.isNotEmpty()) { "${analysis.mediaName}'s cameras aren't analysed yet" }
        val chosen = requireNotNull(angles.find { it.id.equals(angle.trim(), ignoreCase = true) }) {
            "${analysis.mediaName} has no camera angle $angle; it has ${angles.joinToString { it.id }}"
        }
        require(chosen.seats.any { it.id == seat }) { "Angle ${chosen.id} has no seat $seat; it has ${chosen.seats.joinToString { it.id.toString() }}" }
        if (person != null) {
            val episode = requireNotNull(episodes.findByIdOrNull(analysis.episodeId)) { "${analysis.mediaName}'s episode was deleted" }
            require(onEpisode(episode).any { it.id == person }) { "Person $person isn't on ${episode.label()}" }
        }
        analysis.anglesJson = write(angles.map { each ->
            if (each.id != chosen.id) each
            else each.copy(seats = each.seats.map { if (it.id == seat) it.copy(personId = person?.toString(), manual = person != null) else it })
        })
        return analyses.saveAndFlush(analysis)
    }

    private companion object {
        val LINKS_FOR: Duration = Duration.ofHours(1)
    }
}

/**
 * The seats a person set in [had], kept in [found], a new analysis of the same video: each angle as the one with the
 * nearest signature, each seat as the one nearest where it was (within a sixth of the frame); those it can't place go
 */
fun keepManualSeats(had: List<CameraAngle>, found: List<CameraAngle>): List<CameraAngle> {
    val manual = had.filter { angle -> angle.seats.any { it.manual } }
    if (manual.isEmpty() || found.isEmpty()) return found
    fun distance(a: List<Double>, b: List<Double>) =
        if (a.size != b.size || a.isEmpty()) Double.MAX_VALUE else sqrt(a.zip(b).sumOf { (x, y) -> (x - y) * (x - y) })
    fun centre(seat: Seat) = (seat.x + seat.w / 2) to (seat.y + seat.h / 2)
    var kept = found
    for (old in manual) {
        val match = found.minByOrNull { distance(it.signature, old.signature) }?.takeIf { distance(it.signature, old.signature) < Double.MAX_VALUE }
            ?: found.find { it.id == old.id } ?: continue
        for (seat in old.seats.filter { it.manual }) {
            val (x, y) = centre(seat)
            val nearest = match.seats.minByOrNull { val (cx, cy) = centre(it); abs(cx - x) + abs(cy - y) } ?: continue
            val (cx, cy) = centre(nearest)
            if (abs(cx - x) > 1.0 / 6 || abs(cy - y) > 1.0 / 6) continue
            kept = kept.map { angle ->
                if (angle.id != match.id) angle
                else angle.copy(seats = angle.seats.map { if (it.id == nearest.id) it.copy(personId = seat.personId, manual = true) else it })
            }
        }
    }
    return kept
}
