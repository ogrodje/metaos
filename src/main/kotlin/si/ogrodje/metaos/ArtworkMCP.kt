package si.ogrodje.metaos

import io.modelcontextprotocol.spec.McpSchema
import net.coobird.thumbnailator.Thumbnails
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID

/** A draft as MCP clients get it: which picture it's for, which variant, its words, and a link to it for a few hours */
data class ArtworkDraftDto(
    val id: UUID,
    val kind: EpisodeImage,
    val variant: Int,
    val text: String?,
    val width: Int,
    val height: Int,
    val url: String,
    val cost: BigDecimal?,
    // The episode's picture it was set as, once it was
    val usedAs: EpisodeImage?,
    val usedAt: OffsetDateTime?,
)

/** A generation as MCP clients get it: what it drafts, how far it is, and the drafts it made */
data class ArtworkGenerationDto(
    val id: UUID,
    val episodeId: UUID,
    val kinds: List<EpisodeImage>,
    val variants: Int,
    val model: String,
    val note: String?,
    val status: ArtworkStatus,
    // While it's QUEUED: its place in line, 1 next
    val queued: Int?,
    val total: Int,
    val made: Int,
    val failed: Int,
    // In US dollars, as OpenRouter charged
    val cost: BigDecimal?,
    // Why it failed, or the last draft that did
    val error: String?,
    val requestedBy: String?,
    val createdAt: OffsetDateTime,
    val startedAt: OffsetDateTime?,
    val finishedAt: OffsetDateTime?,
    val drafts: List<ArtworkDraftDto>,
)

/** A draft set as the episode's picture */
data class ArtworkDraftUsedDto(val draft: ArtworkDraftDto, val set: EpisodeImageSetDto)

// What view_artwork_draft shows: big enough to judge a picture by, small enough for a model to take in
private const val VIEW_WIDTH = 1024

/**
 * Drafting episodes' pictures over MCP (Artwork.kt, as ArtworkGraphQL has it): starting, listing and cancelling
 * generations, looking at their drafts, and setting one as the episode's picture
 */
@Component
@ConditionalOnStorage
class ArtworkMCP(private val artwork: Artwork) {

    private fun dtos(of: List<ArtworkGeneration>): List<ArtworkGenerationDto> {
        val places = artwork.places(of)
        val names = artwork.requesters(of)
        val drafts = artwork.drafts(of.mapNotNull { it.id }).groupBy { it.generationId }
        return of.map { generation ->
            ArtworkGenerationDto(
                checkNotNull(generation.id), generation.episodeId, generation.kinds, generation.variants, generation.model,
                generation.note, generation.status, places[generation.id], generation.total, generation.made, generation.failed,
                generation.cost, generation.error, generation.requesterId?.let { names[it] } ?: generation.requester,
                generation.createdAt, generation.startedAt, generation.finishedAt,
                drafts[generation.id].orEmpty().map(::dto),
            )
        }
    }

    private fun dto(draft: ArtworkDraft) = ArtworkDraftDto(
        checkNotNull(draft.id), draft.kind, draft.variant, draft.text, draft.width, draft.height, artwork.draftUrl(draft),
        draft.cost, draft.usedAs, draft.usedAt,
    )

    @McpTool(
        name = "generate_episode_artwork",
        annotations = McpTool.McpAnnotations(
            title = "Generate episode artwork",
            readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false
        ),
        description = "Draft an episode's pictures with an image model (Google's Nano Banana, through OpenRouter), in a " +
            "durable workflow on Temporal: its web picture, its thumbnails (B and C where it has titles B and C) and its " +
            "cover, or those asked for, a few variants of each. The model is shown its guests' avatars, as photos of them, " +
            "and the latest released episodes' pictures, as Ogrodje's style; each variant's thumbnails and cover are made " +
            "from its web picture. A picture takes half a minute or so, and costs some cents; a few episodes' are drafted " +
            "at once, the rest wait their turn. The drafts are the team's, in MetaOS's private bucket, sized as the " +
            "episode's pictures are: get_artwork_generation lists them, view_artwork_draft shows one, and " +
            "use_artwork_draft sets one as the episode's picture. An episode's artwork is drafted once at a time"
    )
    fun generateEpisodeArtwork(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(
            description = "Which of its pictures: WEB, THUMBNAIL, THUMBNAIL_B, THUMBNAIL_C, COVER; by default all it can have",
            required = false,
        ) kinds: List<String>?,
        @McpToolParam(description = "How many variants of each, 1 to $MAX_ARTWORK_VARIANTS; 2 by default", required = false) variants: Int?,
        @McpToolParam(description = "Anything else for the model, e.g. \"the pink brackets, not the wordmark\"", required = false) note: String?,
        @McpToolParam(description = "OpenRouter's image model, e.g. google/gemini-3-pro-image; by default MetaOS's", required = false) model: String?,
    ): ArtworkGenerationDto = dtos(listOf(artwork.start(code, kinds, variants, note, model))).single()

    @McpTool(
        name = "list_artwork_generations",
        annotations = McpTool.McpAnnotations(
            title = "List artwork generations",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Drafts of episodes' pictures, by generation, the latest first: each with what it drafts and how " +
            "far it is: QUEUED (waiting for its turn, with its place in line), GENERATING (with how many it made of how " +
            "many), DONE, FAILED (with why) or CANCELLED; and its drafts, each with a link for a few hours"
    )
    fun listArtworkGenerations(
        @McpToolParam(description = "Only those of this episode: $EPISODE_REF", required = false) code: String?,
        @McpToolParam(description = "Which: on (queued or generating), done, failed, cancelled or all; all by default", required = false) status: String?,
        @McpToolParam(description = "At most this many, up to 100; 10 by default", required = false) limit: Int?,
    ): List<ArtworkGenerationDto> {
        val statuses = when (status?.trim()?.lowercase()) {
            null, "", "all" -> ArtworkStatus.entries
            "on" -> ArtworkStatus.ON
            else -> listOf(
                requireNotNull(ArtworkStatus.entries.find { it.name.equals(status.trim(), ignoreCase = true) }) {
                    "A generation is on, done, failed or cancelled, not $status"
                }
            )
        }
        val episode = code?.let { artwork.findEpisode(it).id }
        return dtos(artwork.list(statuses, episode, (limit ?: 10).coerceIn(1, 100)))
    }

    @McpTool(
        name = "get_artwork_generation",
        annotations = McpTool.McpAnnotations(
            title = "Get artwork generation",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "One generation of drafts by its ID, from generate_episode_artwork, as it is now, to watch it, " +
            "with the drafts it made so far. Each picture takes half a minute or so, so asking every minute is enough"
    )
    fun getArtworkGeneration(@McpToolParam(description = "The generation's ID") id: UUID): ArtworkGenerationDto =
        dtos(listOf(artwork.get(id))).single()

    @McpTool(
        name = "cancel_artwork_generation",
        annotations = McpTool.McpAnnotations(
            title = "Cancel artwork generation",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Cancel a generation of drafts that's on: its workflow stops; the drafts it made stay"
    )
    fun cancelArtworkGeneration(@McpToolParam(description = "The generation's ID") id: UUID): ArtworkGenerationDto =
        dtos(listOf(artwork.cancel(id))).single()

    // An image, as MCP clients show them to their model, rather than JSON
    @McpTool(
        name = "view_artwork_draft",
        annotations = McpTool.McpAnnotations(
            title = "View artwork draft",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Look at a draft of an episode's picture, e.g. to check its words letter for letter before using " +
            "it: a JPEG of it, $VIEW_WIDTH px wide"
    )
    fun viewArtworkDraft(@McpToolParam(description = "The draft's ID, from get_artwork_generation") id: UUID): McpSchema.CallToolResult {
        val draft = artwork.draft(id)
        val out = ByteArrayOutputStream()
        Thumbnails.of(artwork.read(draft).inputStream()).width(VIEW_WIDTH).outputFormat("jpg").outputQuality(0.85f).toOutputStream(out)
        return McpSchema.CallToolResult.builder()
            .addTextContent("Draft of the ${draft.kind.label}, variant ${draft.variant}${draft.text?.let { ": «$it»" }.orEmpty()}")
            .addContent(McpSchema.ImageContent.builder(Base64.getEncoder().encodeToString(out.toByteArray()), "image/jpeg").build())
            .build()
    }

    @McpTool(
        name = "use_artwork_draft",
        annotations = McpTool.McpAnnotations(
            title = "Use artwork draft",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Set a draft as the episode's picture, as an upload is set: published at MetaOS's public bucket, " +
            "saved in the episode's Dropbox folder where it has one, and in its history. As the picture it was drafted " +
            "for, or another of the same size (a 16:9 draft as any thumbnail or the web picture). One the episode has " +
            "there already is replaced only with replace"
    )
    fun useArtworkDraft(
        @McpToolParam(description = "The draft's ID, from get_artwork_generation") id: UUID,
        @McpToolParam(description = "Which picture: THUMBNAIL, THUMBNAIL_B, THUMBNAIL_C, WEB or COVER; by default the one it was drafted for", required = false) kind: EpisodeImage?,
        @McpToolParam(description = "Replace the picture the episode has there; false by default", required = false) replace: Boolean?,
    ): ArtworkDraftUsedDto {
        val (draft, set) = artwork.use(id, kind, replace == true)
        return ArtworkDraftUsedDto(dto(draft), set)
    }
}
