package si.ogrodje.metaos

import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import jakarta.persistence.*
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

/** How far a generation is: waiting for its turn, drafting; then done, failed or cancelled */
enum class ArtworkStatus {
    QUEUED, GENERATING, DONE, FAILED, CANCELLED;

    /** Still on: waiting for its turn, or drafting */
    val on get() = this in ON

    companion object {
        val ON = setOf(QUEUED, GENERATING)
    }
}

/**
 * Some of an episode's pictures to be drafted by an image model (V48__artwork.sql), from when it's asked for till it's
 * done, failed or cancelled, as its workflow goes (ArtworkWorkflow.kt), which keeps this up to date, as transcriptions
 * are kept
 */
@Entity
@Table(name = "artwork_generations")
class ArtworkGeneration(
    @Column(name = "episode_id", nullable = false) val episodeId: UUID,
    // EpisodeImage's, comma-separated
    @Column(name = "kinds", nullable = false, columnDefinition = "text") val kindNames: String,
    @Column(nullable = false) val variants: Int,
    @Column(nullable = false, columnDefinition = "text") val model: String,
    @Column(columnDefinition = "text") val note: String?,
    @Column(nullable = false) val total: Int,
    @Column(nullable = false, columnDefinition = "text") val workflowId: String,
    @Column(columnDefinition = "text") val requesterId: String?,
    @Column(columnDefinition = "text") val requester: String?,
) {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    var status: ArtworkStatus = ArtworkStatus.QUEUED

    @Column(nullable = false) var made: Int = 0
    @Column(nullable = false) var failed: Int = 0
    var cost: BigDecimal? = null
    @Column(columnDefinition = "text") var error: String? = null

    @Column(nullable = false) val createdAt: OffsetDateTime = now()
    var startedAt: OffsetDateTime? = null
    var finishedAt: OffsetDateTime? = null

    val kinds get() = kindNames.split(',').map(EpisodeImage::valueOf)

    override fun equals(other: Any?) = this === other || (other is ArtworkGeneration && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "ArtworkGeneration(id=$id, episodeId=$episodeId, status=$status)"
}

interface ArtworkGenerationsRepository : JpaRepository<ArtworkGeneration, UUID> {
    fun findByEpisodeIdOrderByCreatedAtDesc(episodeId: UUID): List<ArtworkGeneration>
    fun findByEpisodeIdInOrderByCreatedAtDesc(episodeIds: Collection<UUID>): List<ArtworkGeneration>
    fun findByStatusInOrderByCreatedAtDesc(statuses: Collection<ArtworkStatus>, page: Pageable): List<ArtworkGeneration>
    fun findByEpisodeIdAndStatusIn(episodeId: UUID, statuses: Collection<ArtworkStatus>): ArtworkGeneration?

    /** Counts a draft made, and what it cost: in one statement, as a generation's drafts are made at once */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update ArtworkGeneration g set g.made = g.made + 1, g.cost = coalesce(g.cost, 0) + coalesce(:cost, 0) where g.id = :id")
    fun madeOne(id: UUID, cost: BigDecimal?): Int

    /** Counts a draft that failed, and why, as [madeOne] counts one made */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update ArtworkGeneration g set g.failed = g.failed + 1, g.error = :error where g.id = :id")
    fun failedOne(id: UUID, error: String): Int

    /** Ends one that's still on, as [status], and says so; not one that's ended meanwhile */
    @Modifying
    @Transactional
    @Query(
        "update ArtworkGeneration g set g.status = :status, g.error = coalesce(:error, g.error), g.finishedAt = :at " +
            "where g.id = :id and g.status in :on"
    )
    fun endIfOn(id: UUID, status: ArtworkStatus, error: String?, at: OffsetDateTime, on: Collection<ArtworkStatus> = ArtworkStatus.ON): Int
}

/** One picture drafted for an episode, exactly the size of the picture it's for, in MetaOS's private bucket */
@Entity
@Table(name = "artwork_drafts")
class ArtworkDraft(
    @Column(name = "generation_id", nullable = false) val generationId: UUID,
    @Column(name = "episode_id", nullable = false) val episodeId: UUID,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text") val kind: EpisodeImage,
    @Column(nullable = false) val variant: Int,
    @Column(columnDefinition = "text") val text: String?,
    @Column(nullable = false, columnDefinition = "text") val path: String,
    // A JPEG of it 640 px wide, for pages that show many at once
    @Column(nullable = false, columnDefinition = "text") val previewPath: String,
    @Column(nullable = false, columnDefinition = "text") val contentType: String,
    @Column(nullable = false) val width: Int,
    @Column(nullable = false) val height: Int,
    @Column(nullable = false) val size: Long,
    @Column(nullable = false, columnDefinition = "text") val model: String,
    val cost: BigDecimal?,
    @Column(nullable = false, columnDefinition = "text") val prompt: String,
) {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    // The episode's picture it was last set as
    @Enumerated(EnumType.STRING)
    @Column(columnDefinition = "text") var usedAs: EpisodeImage? = null
    var usedAt: OffsetDateTime? = null

    @Column(nullable = false) val createdAt: OffsetDateTime = now()

    override fun equals(other: Any?) = this === other || (other is ArtworkDraft && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "ArtworkDraft(id=$id, kind=$kind, variant=$variant)"
}

interface ArtworkDraftsRepository : JpaRepository<ArtworkDraft, UUID> {
    fun findByGenerationIdOrderByVariantAscKindAsc(generationId: UUID): List<ArtworkDraft>
    fun findByGenerationIdInOrderByVariantAscKindAsc(generationIds: Collection<UUID>): List<ArtworkDraft>
    fun findByGenerationIdAndKindAndVariant(generationId: UUID, kind: EpisodeImage, variant: Int): ArtworkDraft?
}

/** A picture the model is shown: where it is (https: or, from the private bucket, its path) and what it is, as the prompt says */
data class ArtworkReference(val what: String, val url: String? = null, val path: String? = null)

// How many of each at most, as each costs, and a generation of all five kinds takes a while
const val MAX_ARTWORK_VARIANTS = 8

// How long the team's links to drafts last: a page shows them, and loads again after a break
private val DRAFT_LINKS_FOR = Duration.ofHours(6)

/** Its file's name, as the Artwork folder in Dropbox names them, so Upload artwork and the history say what it is */
fun EpisodeImage.fileSuffix() = when (this) {
    EpisodeImage.THUMBNAIL -> "thumb1"
    EpisodeImage.THUMBNAIL_B -> "thumb2"
    EpisodeImage.THUMBNAIL_C -> "thumb3"
    EpisodeImage.WEB -> "web"
    EpisodeImage.COVER -> "cover"
}

/**
 * Drafting episodes' pictures with an image model, for MCP (ArtworkMCP) and GraphQL (ArtworkGraphQL) alike, as
 * Transcriptions has transcribing: starting a generation in its workflow (ArtworkWorkflow.kt), and its row; listing and
 * cancelling them; the drafts they made, and setting one as the episode's picture. The model is shown the guests'
 * avatars, as photos of them, and the latest released episodes' pictures, as the style; it needs Temporal
 * (TEMPORAL_ADDRESS), the buckets and OpenRouter's key (OPENROUTER_API_KEY).
 */
@Component
class Artwork(
    private val client: ObjectProvider<WorkflowClient>,
    private val generator: ObjectProvider<ImageGenerator>,
    private val storage: ObjectProvider<Storage>,
    private val uploads: ObjectProvider<ImageUploads>,
    private val images: ObjectProvider<Images>,
    private val imagesRepository: ImagesRepository,
    private val episodes: EpisodesRepository,
    private val episodePeople: EpisodePeopleRepository,
    private val generations: ArtworkGenerationsRepository,
    private val drafts: ArtworkDraftsRepository,
    private val transcriptions: Transcriptions,
) {

    private fun workflows() = checkNotNull(client.ifAvailable) { "MetaOS runs no workflows (TEMPORAL_ADDRESS), so it can't draft artwork" }

    private fun generator() = checkNotNull(generator.ifAvailable) { "MetaOS has no image model (OPENROUTER_API_KEY), so it can't draft artwork" }

    private fun storage() = checkNotNull(storage.ifAvailable) { "MetaOS has no bucket for drafts (GOOGLE_STORAGE_KEY)" }

    private fun images() = checkNotNull(images.ifAvailable) { "MetaOS has no public bucket for pictures (METAOS_MEDIA_BUCKET)" }

    fun findEpisode(ref: String) = requireNotNull(episodes.findByRef(ref)) { "Episode $ref not found" }

    /** The words on each of the episode's pictures: a thumbnail's title, the cover's guests; none on the web picture */
    private fun texts(episode: Episode, guests: List<String>): Map<EpisodeImage, String> = listOfNotNull(
        EpisodeImage.THUMBNAIL to episode.title,
        episode.titleB?.trim()?.ifEmpty { null }?.let { EpisodeImage.THUMBNAIL_B to it },
        episode.titleC?.trim()?.ifEmpty { null }?.let { EpisodeImage.THUMBNAIL_C to it },
        guests.takeIf { it.isNotEmpty() }?.let { EpisodeImage.COVER to it.joinToString(", ") },
    ).toMap()

    /**
     * What it drafts of [asked] (EpisodeImage's names, any case), else all it can: the web picture, its thumbnails (B and
     * C where it has titles B and C) and its cover
     */
    private fun kinds(asked: Collection<String>?, texts: Map<EpisodeImage, String>): List<EpisodeImage> {
        val possible = EpisodeImage.entries.filter { it == EpisodeImage.WEB || it == EpisodeImage.COVER || it in texts }
        val named = asked.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
        if (named.isEmpty()) return possible
        return named.map { name ->
            val kind = requireNotNull(EpisodeImage.entries.find { it.name.equals(name, ignoreCase = true) }) {
                "$name isn't one of an episode's pictures: ${EpisodeImage.entries.joinToString(", ")}"
            }
            require(kind in possible) { "The episode has no ${if (kind == EpisodeImage.THUMBNAIL_B) "title B" else "title C"} for its ${kind.label}" }
            kind
        }.distinct().sortedBy { it.ordinal }
    }

    /** The latest released episodes' pictures of each kind, at most [count], as the style; B and C go by thumbnails */
    private fun styles(count: Int, except: UUID): Map<EpisodeImage, List<ArtworkReference>> {
        val released = episodes.findLatestAiredByStatus(EpisodeStatus.PUBLISHED, PageRequest.of(0, count + 1)).filter { it.id != except }.take(count)
        val byId = imagesRepository.findAllById(released.flatMap { listOfNotNull(it.thumbnailImageId, it.webImageId, it.coverImageId) }.toSet())
            .associateBy { it.id }
        fun of(kind: EpisodeImage) = released.mapNotNull { episode ->
            byId[episode.imageId(kind)]?.let { image ->
                ArtworkReference("episode ${episode.code ?: episode.title}'s ${kind.label}, for its style", url = publicCopy(image))
            }
        }
        val thumbnails = of(EpisodeImage.THUMBNAIL)
        return mapOf(
            EpisodeImage.WEB to of(EpisodeImage.WEB),
            EpisodeImage.THUMBNAIL to thumbnails,
            EpisodeImage.THUMBNAIL_B to thumbnails,
            EpisodeImage.THUMBNAIL_C to thumbnails,
            EpisodeImage.COVER to of(EpisodeImage.COVER),
        )
    }

    // Its copy 1280 px wide, else the widest it has, else the original: enough to go by, and never 16 MB
    private fun publicCopy(image: Image): String {
        val dto = images().toDto(image)
        return (dto.sizes.find { it.width == 1280 } ?: dto.sizes.lastOrNull())?.url ?: dto.url
    }

    /**
     * Starts drafting [kinds] of the episode's pictures (by default all it can), [variants] of each, with [model], else
     * MetaOS's (metaos.artwork.model), and a [note] for the model; none while another of its generations is on. Its
     * guests need avatars, which the model is shown as photos of them, as it would make people up otherwise.
     */
    fun start(ref: String, kinds: Collection<String>?, variants: Int?, note: String?, model: String?): ArtworkGeneration {
        val workflows = workflows()
        val images = generator()
        storage()
        val episode = findEpisode(ref)
        val episodeId = checkNotNull(episode.id)
        val count = variants ?: 2
        require(count in 1..MAX_ARTWORK_VARIANTS) { "Between 1 and $MAX_ARTWORK_VARIANTS of each" }
        val told = note?.trim()?.ifEmpty { null }
        require(told == null || told.length <= 2000) { "A note is at most 2000 characters" }
        generations.findByEpisodeIdAndStatusIn(episodeId, ArtworkStatus.ON)?.let { on ->
            reconcile(listOf(on))
            require(generations.findByIdOrNull(checkNotNull(on.id))?.status?.on != true) {
                "${episode.code ?: episode.title}'s artwork is being drafted already; cancel that, or wait for it"
            }
        }

        val guests = episodePeople.findByEpisodeWithPerson(episode).filter { it.role == Role.GUEST }.map { it.person }.distinctBy { it.id }
        val avatars = imagesRepository.findAllById(guests.mapNotNull { it.avatarImageId }.toSet()).associateBy { it.id }
        val photos = guests.mapNotNull { guest -> avatars[guest.avatarImageId]?.let { ArtworkReference("a photo of ${guest.name}", url = publicCopy(it)) } }
        require(photos.isNotEmpty()) {
            if (guests.isEmpty()) "${episode.code ?: episode.title} has no guests to draw; add them to the episode first"
            else "None of ${episode.code ?: episode.title}'s guests (${guests.joinToString { it.name }}) has an avatar, which the " +
                "model needs as a photo of them, or it makes people up; set one on their page"
        }
        val texts = texts(episode, guests.map { it.name })
        val drafting = kinds(kinds, texts)
        val asked = model?.trim()?.ifEmpty { null } ?: images.model

        val jwt = currentJwt()
        val workflowId = ArtworkWorkflow.workflowId(episodeId)
        val generation = generations.saveAndFlush(
            ArtworkGeneration(
                episodeId, drafting.joinToString(",") { it.name }, count, asked, told, drafting.size * count, workflowId,
                jwt?.subject, jwt?.getClaimAsString("preferred_username"),
            )
        )
        val request = ArtworkRequest(
            generationId = checkNotNull(generation.id),
            episodeId = episodeId,
            code = episode.code,
            title = episode.title,
            guests = guests.map { it.name },
            photos = photos,
            styles = styles(STYLE_EPISODES, episodeId),
            texts = texts,
            kinds = drafting,
            variants = count,
            model = asked,
            note = told,
            requesterId = generation.requesterId,
            requester = generation.requester,
        )
        val workflow = workflows.newWorkflowStub(
            ArtworkWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(workflowId)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
                .build(),
        )
        try {
            WorkflowClient.start(workflow::draft, request)
        } catch (e: WorkflowExecutionAlreadyStarted) {
            generations.endIfOn(checkNotNull(generation.id), ArtworkStatus.FAILED, "Its artwork was being drafted already", now())
            throw IllegalArgumentException("${episode.code ?: episode.title}'s artwork is being drafted already")
        } catch (e: RuntimeException) {
            generations.endIfOn(checkNotNull(generation.id), ArtworkStatus.FAILED, "Its workflow didn't start: ${e.message}", now())
            throw e
        }
        return generation
    }

    /** Cancels a generation that's on: its workflow stops; the drafts it made stay */
    fun cancel(id: UUID): ArtworkGeneration {
        val generation = requireNotNull(generations.findByIdOrNull(id)) { "No artwork generation $id" }
        require(generation.status.on) { "That generation is ${generation.status.name.lowercase()} already" }
        val workflow = client.ifAvailable?.newUntypedWorkflowStub(generation.workflowId)
        val cancelling = workflow != null && !ended(generation) && try {
            workflow.cancel()
            true
        } catch (e: WorkflowNotFoundException) {
            false
        }
        if (!cancelling) generations.endIfOn(id, ArtworkStatus.CANCELLED, null, now())
        return checkNotNull(generations.findByIdOrNull(id))
    }

    /** Generations, the latest first: those in [statuses], of [episode] where it's given, at most [limit] */
    fun list(statuses: Collection<ArtworkStatus>, episode: UUID?, limit: Int): List<ArtworkGeneration> {
        fun find(): List<ArtworkGeneration> =
            if (episode != null) generations.findByEpisodeIdOrderByCreatedAtDesc(episode).filter { it.status in statuses }.take(limit)
            else generations.findByStatusInOrderByCreatedAtDesc(statuses, PageRequest.of(0, limit.coerceIn(1, 500)))
        val found = find()
        return if (reconcile(found.filter { it.status.on }) > 0) find() else found
    }

    /** A generation by its ID, as it is now: one on whose workflow ended without saying so (terminated) as failed */
    fun get(id: UUID): ArtworkGeneration {
        val generation = requireNotNull(generations.findByIdOrNull(id)) { "No artwork generation $id" }
        return if (generation.status.on && reconcile(listOf(generation)) > 0) checkNotNull(generations.findByIdOrNull(id)) else generation
    }

    /** Whether its workflow ended, as a transcription's is told (Transcriptions.ended) */
    private fun ended(generation: ArtworkGeneration): Boolean {
        val workflows = client.ifAvailable ?: return false
        val run = try {
            workflows.newUntypedWorkflowStub(generation.workflowId).describe()
        } catch (e: WorkflowNotFoundException) {
            null
        }
        val ours = run != null && !run.startTime.isBefore(generation.createdAt.toInstant().minusSeconds(5))
        return if (ours) run.status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        else generation.createdAt.isBefore(now().minusMinutes(1))
    }

    // Those on whose workflow ended without saying how it went, e.g. terminated, as failed. How many.
    private fun reconcile(on: List<ArtworkGeneration>): Int {
        if (client.ifAvailable == null) return 0
        return on.filter(::ended).sumOf {
            generations.endIfOn(checkNotNull(it.id), ArtworkStatus.FAILED, "Its workflow ended without saying how it went", now())
        }
    }

    /** Their places in line, 1 next, of those QUEUED, as the slots have them (Slots.kt) */
    fun places(of: Collection<ArtworkGeneration>): Map<UUID, Int> {
        val queued = of.filter { it.status == ArtworkStatus.QUEUED }
        if (queued.isEmpty()) return emptyMap()
        val workflows = client.ifAvailable ?: return emptyMap()
        val waiting = runCatching {
            workflows.newWorkflowStub(SlotsWorkflow::class.java, SlotsWorkflow.workflowId(ARTWORK_SLOTS)).state().waiting
        }.getOrDefault(emptyList())
        return queued.mapNotNull { generation -> waiting.indexOf(generation.workflowId).takeIf { it >= 0 }?.let { checkNotNull(generation.id) to it + 1 } }.toMap()
    }

    fun requesters(of: Collection<ArtworkGeneration>) = transcriptions.requesters(of.map { it.requesterId to it.requester })

    /** A link to a draft for the team, signed for a few hours, as the bucket is private */
    fun draftUrl(draft: ArtworkDraft): String = storage().downloadUrl(draft.path, DRAFT_LINKS_FOR).toString()

    /** A link to its preview, a JPEG 640 px wide, as [draftUrl] */
    fun previewUrl(draft: ArtworkDraft): String = storage().downloadUrl(draft.previewPath, DRAFT_LINKS_FOR).toString()

    fun drafts(of: Collection<UUID>): List<ArtworkDraft> = if (of.isEmpty()) emptyList() else drafts.findByGenerationIdInOrderByVariantAscKindAsc(of)

    fun draft(id: UUID): ArtworkDraft = requireNotNull(drafts.findByIdOrNull(id)) { "No artwork draft $id" }

    /** What the draft looks like, as it is in the bucket */
    fun read(draft: ArtworkDraft): ByteArray = storage().read(draft.path, MAX_IMAGE_BYTES)

    /**
     * Sets a draft as the episode's picture of its kind, or [kind], one of the same size (a 16:9 draft as any of the
     * thumbnails or the web picture), as an upload is set (ImageUploads): published, in the episode's Dropbox folder
     * where it has one, and in its history. One the episode has there already only with [replace].
     */
    fun use(id: UUID, kind: EpisodeImage?, replace: Boolean): Pair<ArtworkDraft, EpisodeImageSetDto> {
        val draft = draft(id)
        val episode = requireNotNull(episodes.findByIdOrNull(draft.episodeId)) { "The draft's episode was deleted" }
        val target = kind ?: draft.kind
        require(target.width == draft.width && target.height == draft.height) {
            "A ${draft.width} × ${draft.height} draft can't be the episode's ${target.label}, which is ${target.width} × ${target.height}"
        }
        val uploads = checkNotNull(uploads.ifAvailable) { "MetaOS has no public bucket for pictures (METAOS_MEDIA_BUCKET)" }
        // Named as the Artwork folder names them, and as drafted, which the history then says
        val name = "${episode.code ?: "episode"}-${target.fileSuffix()}-draft${draft.variant}.png"
        val set = uploads.setEpisodeImage(checkNotNull(episode.id).toString(), target, PictureFrom.Data(read(draft), name), replace)
        draft.usedAs = target
        draft.usedAt = now()
        return drafts.saveAndFlush(draft) to set
    }

    companion object {
        // How many released episodes' pictures the model is shown as the style
        const val STYLE_EPISODES = 4

        // The slots' resource, metaos.slots.artwork
        const val ARTWORK_SLOTS = "artwork"
    }
}

/**
 * What the model is asked for each picture, in English, as image models follow it best: Ogrodje's style, as its
 * pictures show it, which the model is shown too, and what this one is
 */
object ArtworkPrompts {

    private val HOUSE = """
        Ogrodje is a Slovenian podcast about software, engineering and technology. Its episode artwork has one house
        style, which the reference artwork shows: a near-black background; behind the people, one big flat graphic in
        Ogrodje's brand, e.g. its tall, blocky, pixel-like OGRODJE wordmark in acid yellow, or huge pink curly brackets
        with pink blocks; the people as real photographs, cut out and placed in front of it, graded pink and magenta;
        heavy, visible film grain and noise and a little chromatic aberration over everything, as in a print. Flat,
        bold, editorial, like a poster, not 3D, not glossy, no gradients, no stock-photo look. No badges, labels, logos
        or watermarks but the OGRODJE wordmark.
    """.trimIndent().replace("\n", " ")

    private val LIKENESS = "Keep every person exactly as they are in their photos: their face, hair, glasses, build and " +
        "clothes. Never invent, beautify or change a face, and add no one who isn't in the photos."

    private fun listed(references: List<ArtworkReference>) =
        references.mapIndexed { i, reference -> "Image ${i + 1}: ${reference.what}." }.joinToString("\n")

    private fun note(note: String?) = note?.let { "\n\n$it" }.orEmpty()

    private fun names(guests: List<String>) = guests.joinToString(" and ")

    /** The web picture: the guests over the graphic, no words, the left half calm for the title */
    fun web(title: String, guests: List<String>, references: List<ArtworkReference>, note: String?) = """
        |$HOUSE
        |
        |${listed(references)}
        |
        |Make a new 16:9 picture for the episode "$title"${if (guests.isEmpty()) "" else ", with ${names(guests)}"}, in exactly this style, as one more in the series. $LIKENESS Put the people to the right of the middle, large, cropped at the chest or waist, with a podcast microphone where it fits. No text: no letters, titles or names, but the OGRODJE wordmark when it's the graphic. Leave the left half calm, as the title goes there on the thumbnail.${note(note)}
    """.trimMargin()

    /** A thumbnail: [text] on the picture to work from (image 1), or a new one in the style */
    fun thumbnail(text: String, references: List<ArtworkReference>, fromBase: Boolean, note: String?) = """
        |$HOUSE
        |
        |${listed(references)}
        |
        |${if (fromBase) "Add the title to image 1, changing nothing else in it." else "Make a new 16:9 thumbnail for the episode, in exactly this style, as one more in the series. $LIKENESS"}
        |The title is, exactly, letter for letter: «$text»
        |Set it as the reference thumbnails do: huge, as big as theirs, its lines filling most of the image's height on the left half, left-aligned, on up to five lines, readable on a phone, in a bold geometric sans-serif, in their pink, with their slight cyan and green colour fringe. Where it starts with a name and a colon, that part may be pink and the rest white, as in one of them. Spell the letters (č, š, ž, ć, đ) exactly as given; add no other text.${note(note)}
    """.trimMargin()

    /** The cover: the picture to work from made square, or a new one, with the guests' names small */
    fun cover(guests: List<String>, references: List<ArtworkReference>, fromBase: Boolean, note: String?) = """
        |$HOUSE
        |
        |${listed(references)}
        |
        |${if (fromBase) "Make a square 1:1 cover from image 1, as the reference covers are made from their episodes' pictures: the same people and graphic, recomposed for a square, the people large." else "Make a new square 1:1 cover for the episode, in exactly the style of the reference covers. $LIKENESS"}
        |${if (guests.isEmpty()) "No text" else "Write ${names(guests)}'s name small, in white, in the lower right, on two lines, as the reference covers do, letter for letter: «${guests.joinToString(", ")}». No other text"} but the OGRODJE wordmark when it's the graphic.${note(note)}
    """.trimMargin()
}
