package si.ogrodje.metaos

import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Controller
import java.util.UUID

// Finding moments to clip over GraphQL, for MetaOS's pages, as ClipSuggestionsMCP has them over MCP (ClipSuggestions.kt),
// and a clip's suggestion. They're the team's: an episode's runs are empty for anyone else, and the rest needs a
// signed-in user. Lists may ask for their episodes, who asked for them and their places in line, so those are batched.
@Controller
class ClipSuggestionsGraphQL(
    private val suggestions: ClipSuggestions,
    private val clips: Clips,
    private val episodes: EpisodesRepository,
) {

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun clipSuggestionRuns(
        @Argument episode: UUID?,
        @Argument statuses: List<ClipSuggestionStatus>?,
        @Argument limit: Int,
    ): List<ClipSuggestionRun> = suggestions.list(statuses ?: ClipSuggestionStatus.entries, episode, limit.coerceIn(1, 500))

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun clipSuggestionRun(@Argument id: UUID): ClipSuggestionRun? =
        try {
            suggestions.get(id)
        } catch (_: IllegalArgumentException) {
            null
        }

    @BatchMapping(typeName = "Episode", field = "clipSuggestionRuns")
    fun episodeRuns(of: List<Episode>): Map<Episode, List<ClipSuggestionRun>> =
        if (signedIn()) suggestions.of(of) else of.associateWith { emptyList() }

    @BatchMapping(typeName = "ClipSuggestionRun", field = "episode")
    fun runEpisodes(of: List<ClipSuggestionRun>): Map<ClipSuggestionRun, Episode> {
        val byId = episodes.findAllById(of.map { it.episodeId }.toSet()).associateBy { it.id }
        return of.mapNotNull { run -> byId[run.episodeId]?.let { run to it } }.toMap()
    }

    @BatchMapping(typeName = "ClipSuggestionRun", field = "queued")
    fun queued(of: List<ClipSuggestionRun>): Map<ClipSuggestionRun, Int> {
        val places = suggestions.places(of)
        return of.mapNotNull { run -> places[run.id]?.let { run to it } }.toMap()
    }

    @BatchMapping(typeName = "ClipSuggestionRun", field = "requestedBy")
    fun requestedBy(of: List<ClipSuggestionRun>): Map<ClipSuggestionRun, String> {
        val names = suggestions.requesters(of)
        return of.mapNotNull { run -> names[run.id]?.let { run to it } }.toMap()
    }

    @SchemaMapping(typeName = "Clip", field = "suggestion")
    fun suggestion(clip: Clip): ClipSuggestionDto? = clipSuggestionDto(clip, clips.suggestion(clip))

    @MutationMapping
    @PreAuthorize(WRITES)
    fun suggestClips(
        @Argument episode: String,
        @Argument media: UUID?,
        @Argument count: Int?,
        @Argument notes: String?,
    ): ClipSuggestionRun = suggestions.suggest(episode, media, count, notes)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun cancelClipSuggestions(@Argument id: UUID): ClipSuggestionRun = suggestions.cancel(id)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun acceptClip(@Argument id: UUID): Clip = clips.accept(id)
}
