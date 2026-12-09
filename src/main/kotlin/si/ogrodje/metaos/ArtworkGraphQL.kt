package si.ogrodje.metaos

import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Controller
import java.util.UUID

/** A draft set as the episode's picture, as GraphQL's ArtworkDraftUsed has it */
data class ArtworkDraftUsed(val draft: ArtworkDraft, val set: EpisodeImageSetDto)

// Artwork drafts over GraphQL, for MetaOS's pages, as ArtworkMCP has them over MCP (Artwork.kt). They're the team's: an
// episode's are empty for anyone else. Lists may ask for their episodes, drafts, who asked for them and their places in
// line, so those are batched.
@Controller
class ArtworkGraphQL(
    private val artwork: Artwork,
    private val generations: ArtworkGenerationsRepository,
    private val episodes: EpisodesRepository,
) {

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun artworkGenerations(@Argument statuses: List<ArtworkStatus>?, @Argument limit: Int): List<ArtworkGeneration> =
        artwork.list(statuses ?: ArtworkStatus.entries, null, limit.coerceIn(1, 100))

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun artworkGeneration(@Argument id: UUID): ArtworkGeneration? =
        try {
            artwork.get(id)
        } catch (_: IllegalArgumentException) {
            null
        }

    @BatchMapping(typeName = "Episode", field = "artworkGenerations")
    fun episodeArtwork(of: List<Episode>): Map<Episode, List<ArtworkGeneration>> {
        val byEpisode = if (signedIn()) generations.findByEpisodeIdInOrderByCreatedAtDesc(of.mapNotNull { it.id }).groupBy { it.episodeId }
        else emptyMap()
        return of.associateWith { byEpisode[it.id].orEmpty() }
    }

    @BatchMapping(typeName = "ArtworkGeneration", field = "episode")
    fun generationEpisodes(of: List<ArtworkGeneration>): Map<ArtworkGeneration, Episode> {
        val byId = episodes.findAllById(of.map { it.episodeId }.toSet()).associateBy { it.id }
        return of.mapNotNull { generation -> byId[generation.episodeId]?.let { generation to it } }.toMap()
    }

    @BatchMapping(typeName = "ArtworkGeneration", field = "drafts")
    fun drafts(of: List<ArtworkGeneration>): Map<ArtworkGeneration, List<ArtworkDraft>> {
        val byGeneration = artwork.drafts(of.mapNotNull { it.id }).groupBy { it.generationId }
        return of.associateWith { byGeneration[it.id].orEmpty() }
    }

    @BatchMapping(typeName = "ArtworkGeneration", field = "queued")
    fun queued(of: List<ArtworkGeneration>): Map<ArtworkGeneration, Int> {
        val places = artwork.places(of)
        return of.mapNotNull { generation -> places[generation.id]?.let { generation to it } }.toMap()
    }

    @BatchMapping(typeName = "ArtworkGeneration", field = "requestedBy")
    fun requesters(of: List<ArtworkGeneration>): Map<ArtworkGeneration, String> {
        val names = artwork.requesters(of)
        return of.mapNotNull { generation -> (generation.requesterId?.let { names[it] } ?: generation.requester)?.let { generation to it } }.toMap()
    }

    // Signed here, which takes no call to the bucket
    @SchemaMapping(typeName = "ArtworkDraft")
    fun url(draft: ArtworkDraft): String = artwork.draftUrl(draft)

    @SchemaMapping(typeName = "ArtworkDraft")
    fun previewUrl(draft: ArtworkDraft): String = artwork.previewUrl(draft)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun generateArtwork(
        @Argument ref: String,
        @Argument kinds: List<EpisodeImage>?,
        @Argument variants: Int?,
        @Argument note: String?,
        @Argument model: String?,
    ): ArtworkGeneration = artwork.start(ref, kinds?.map { it.name }, variants, note, model)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun cancelArtworkGeneration(@Argument id: UUID): ArtworkGeneration = artwork.cancel(id)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun useArtworkDraft(@Argument id: UUID, @Argument kind: EpisodeImage?, @Argument replace: Boolean): ArtworkDraftUsed {
        val (draft, set) = artwork.use(id, kind, replace)
        return ArtworkDraftUsed(draft, set)
    }
}
