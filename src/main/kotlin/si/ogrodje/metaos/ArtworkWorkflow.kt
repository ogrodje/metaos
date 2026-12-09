package si.ogrodje.metaos

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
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
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

/**
 * What to draft, and for whom: the episode, by ID, what's on its pictures, the pictures the model is shown, as the
 * workflow keeps them, and its row in artwork_generations (Artwork.kt), which the workflow keeps up to date
 */
data class ArtworkRequest(
    val generationId: UUID,
    val episodeId: UUID,
    val code: String?,
    val title: String,
    val guests: List<String>,
    // Photos of the guests, their avatars
    val photos: List<ArtworkReference>,
    // The latest released episodes' pictures of each kind, as the style
    val styles: Map<EpisodeImage, List<ArtworkReference>>,
    // The words on each picture: the thumbnails' titles, the cover's guests
    val texts: Map<EpisodeImage, String>,
    val kinds: List<EpisodeImage>,
    val variants: Int,
    val model: String,
    val note: String?,
    val requesterId: String?,
    val requester: String?,
)

/** A draft made: its row, and where it is in the private bucket, for the next of its variant to work from */
data class DraftMade(val id: UUID, val path: String)

data class ArtworkResult(val made: Int, val failed: Int)

/**
 * Drafts of an episode's pictures by an image model, as many variants of each as asked for: each variant's web picture
 * first, from the guests' photos, then its thumbnails and cover from it, so the variant's pictures go together, as the
 * designer's do; without a web picture to draft, each from the photos. Each picture is an activity of its own, tried
 * again when the model is busy; one that fails leaves the rest. Its ID is the episode's ([workflowId]), so an episode's
 * pictures are drafted once at a time; so many episodes' at once (Slots.kt, metaos.slots.artwork), the rest waiting
 * their turn. Cancelled, it stops; the drafts it made stay.
 */
@WorkflowInterface
interface ArtworkWorkflow : SlotHolder {
    @WorkflowMethod
    fun draft(request: ArtworkRequest): ArtworkResult

    companion object {
        fun workflowId(episodeId: UUID) = "artwork-$episodeId"
    }
}

@ActivityInterface
interface ArtworkActivities {
    /** The generation's row says it's [status], and, failed, why */
    fun markArtwork(generationId: UUID, status: ArtworkStatus, error: String?)

    /**
     * Has the model draft one picture, the [kind] of [variant], from the picture to work from ([base], a draft of the
     * same variant) where there is one; keeps it, at the episode's picture's size, as a draft, and the row counts it.
     * The one it made already, when it's tried again.
     */
    fun draftArtwork(request: ArtworkRequest, kind: EpisodeImage, variant: Int, base: String?): DraftMade

    /** The row counts a draft that failed, and why */
    fun artworkFailed(generationId: UUID, error: String)

    /** Ends the generation: done with what it made, or failed when it made none */
    fun finishArtwork(generationId: UUID): ArtworkResult
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class ArtworkWorkflowImpl : ArtworkWorkflow {

    private val granted = mutableSetOf<String>()

    private val quick = Workflow.newActivityStub(
        ArtworkActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(1))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).setDoNotRetry(*FINAL).build())
            .build(),
    )

    // A picture takes the model half a minute or so; a model that's busy or down is asked again, a few times
    private val drafting = Workflow.newActivityStub(
        ArtworkActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(4))
            .setRetryOptions(
                RetryOptions.newBuilder()
                    .setInitialInterval(Duration.ofSeconds(20)).setBackoffCoefficient(2.0).setMaximumInterval(Duration.ofMinutes(5))
                    .setMaximumAttempts(4).setDoNotRetry(*FINAL).build()
            )
            .build(),
    )

    override fun granted(resource: String) {
        granted += resource
    }

    override fun draft(request: ArtworkRequest): ArtworkResult {
        val id = request.generationId
        try {
            withSlot(Artwork.ARTWORK_SLOTS, granted) {
                quick.markArtwork(id, ArtworkStatus.GENERATING, null)
                // The variants at once, each in order: its web picture, then the rest from it, at once
                val variants = (1..request.variants).map { variant -> Async.procedure { variant(request, variant) } }
                Promise.allOf(variants).get()
            }
            return quick.finishArtwork(id)
        } catch (failed: TemporalFailure) {
            val cancelled = CancellationScope.current().isCancelRequested
            Workflow.newDetachedCancellationScope {
                quick.markArtwork(id, if (cancelled) ArtworkStatus.CANCELLED else ArtworkStatus.FAILED, if (cancelled) null else why(failed))
            }.run()
            throw failed
        }
    }

    private fun variant(request: ArtworkRequest, variant: Int) {
        val base = if (EpisodeImage.WEB in request.kinds) one(request, EpisodeImage.WEB, variant, null)?.path else null
        val rest = request.kinds.filter { it != EpisodeImage.WEB }
            .map { kind -> Async.function { one(request, kind, variant, base) } }
        Promise.allOf(rest).get()
    }

    // One picture; one that fails is counted and left, unless the workflow was cancelled
    private fun one(request: ArtworkRequest, kind: EpisodeImage, variant: Int, base: String?): DraftMade? = try {
        drafting.draftArtwork(request, kind, variant, base)
    } catch (failed: ActivityFailure) {
        if (CancellationScope.current().isCancelRequested) throw failed
        quick.artworkFailed(request.generationId, "${kind.label}, variant $variant: ${why(failed)}")
        null
    }

    // What went wrong, as the activity or model said it, without Temporal's wrapping
    private fun why(failure: Throwable): String {
        var cause: Throwable? = failure
        while (cause is ActivityFailure) cause = cause.cause
        return ((cause as? ApplicationFailure)?.originalMessage ?: cause?.message ?: failure.message ?: "It failed").take(2000)
    }

    private companion object {
        // What trying again won't change: a request that's wrong, or the model refusing it
        val FINAL = arrayOf(IllegalArgumentException::class.java.name, ImageGeneratorRefused::class.java.name)
    }
}

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

@Component
@ConditionalOnStorage
@ActivityImpl(taskQueues = [WORKFLOWS_QUEUE])
class ArtworkActivitiesImpl(
    private val storage: Storage,
    private val generators: ObjectProvider<ImageGenerator>,
    private val generations: ArtworkGenerationsRepository,
    private val drafts: ArtworkDraftsRepository,
    transactionManager: PlatformTransactionManager,
) : ArtworkActivities {

    private val transaction = TransactionTemplate(transactionManager)

    // The generation's row, changed as whoever asked for it, in the audit log
    private fun <T> changing(id: UUID, change: (ArtworkGeneration) -> T): T? {
        val generation = generations.findByIdOrNull(id) ?: return null
        return actingFor(Actor(generation.requesterId, generation.requester)) {
            transaction.execute { change(checkNotNull(generations.findByIdOrNull(id))).also { generations.flush() } }
        }
    }

    override fun markArtwork(generationId: UUID, status: ArtworkStatus, error: String?) {
        changing(generationId) { generation ->
            // One that ended stays as it ended
            if (generation.status.on) {
                generation.status = status
                if (error != null) generation.error = error
                if (status == ArtworkStatus.GENERATING) generation.startedAt = now()
                if (!status.on) generation.finishedAt = now()
            }
        }
    }

    override fun draftArtwork(request: ArtworkRequest, kind: EpisodeImage, variant: Int, base: String?): DraftMade {
        drafts.findByGenerationIdAndKindAndVariant(request.generationId, kind, variant)?.let { return DraftMade(checkNotNull(it.id), it.path) }
        val from = base?.let { ArtworkReference("the picture to work from", path = it) }
        val text = request.texts[kind]
        val (prompt, references, aspect) = when (kind) {
            EpisodeImage.WEB -> (request.photos + request.styles[kind].orEmpty()).let {
                Triple(ArtworkPrompts.web(request.title, request.guests, it, request.note), it, "16:9")
            }
            EpisodeImage.COVER -> (listOfNotNull(from) + request.photos + request.styles[kind].orEmpty()).let {
                Triple(ArtworkPrompts.cover(request.guests, it, from != null, request.note), it, "1:1")
            }
            // A thumbnail from the web picture needs no photos: they're in it
            else -> (if (from != null) listOf(from) else request.photos).plus(request.styles[kind].orEmpty()).let {
                Triple(ArtworkPrompts.thumbnail(checkNotNull(text) { "The episode has no title for its ${kind.label}" }, it, from != null, request.note), it, "16:9")
            }
        }
        // MetaOS's own drafts go inline, as the bucket is private; the rest are public pictures the model fetches
        val urls = references.map { reference ->
            reference.url ?: "data:image/png;base64," + Base64.getEncoder().encodeToString(storage.read(checkNotNull(reference.path), MAX_IMAGE_BYTES))
        }
        val generator = checkNotNull(generators.ifAvailable) { "MetaOS has no image model (OPENROUTER_API_KEY)" }
        val made = generator.generate(request.model, prompt, urls, aspect, if (aspect == "1:1") "4K" else "2K")
        val png = try {
            fitted(made.bytes, kind.width, kind.height)
        } catch (e: Exception) {
            throw IllegalArgumentException("The model's picture isn't one MetaOS can read (${made.contentType}): ${e.message}")
        }
        val path = "artwork-drafts/${request.episodeId}/${request.generationId}/${request.code ?: "episode"}-${kind.fileSuffix()}-v$variant.png"
        storage.upload(path, "image/png", png.inputStream(), overwrite = true)
        val preview = path.removeSuffix(".png") + "-preview.jpg"
        storage.upload(preview, "image/jpeg", previewOf(png).inputStream(), overwrite = true)
        val cost = made.cost?.let { BigDecimal(it).setScale(4, RoundingMode.HALF_UP) }
        val draft = checkNotNull(actingFor(Actor(request.requesterId, request.requester)) {
            transaction.execute {
                drafts.saveAndFlush(
                    ArtworkDraft(
                        request.generationId, request.episodeId, kind, variant, if (kind == EpisodeImage.WEB) null else text, path,
                        preview, "image/png", kind.width, kind.height, png.size.toLong(), request.model, cost, prompt,
                    )
                // Counted in the database, as the variant's other pictures are drafted at once
                ).also { generations.madeOne(request.generationId, cost) }
            }
        })
        return DraftMade(checkNotNull(draft.id), draft.path)
    }

    override fun artworkFailed(generationId: UUID, error: String) {
        val generation = generations.findByIdOrNull(generationId) ?: return
        actingFor(Actor(generation.requesterId, generation.requester)) {
            transaction.executeWithoutResult { generations.failedOne(generationId, error) }
        }
    }

    override fun finishArtwork(generationId: UUID): ArtworkResult = checkNotNull(changing(generationId) { generation ->
        if (generation.status.on) {
            generation.status = if (generation.made > 0) ArtworkStatus.DONE else ArtworkStatus.FAILED
            if (generation.made == 0 && generation.error == null) generation.error = "It made no drafts"
            generation.finishedAt = now()
        }
        ArtworkResult(generation.made, generation.failed)
    })
}
