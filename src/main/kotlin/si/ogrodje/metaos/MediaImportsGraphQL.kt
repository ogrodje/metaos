package si.ogrodje.metaos

import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Controller
import java.util.UUID

// Fetching episodes' full videos and getting them ready for clips over GraphQL, for MetaOS's pages, as MediaImportsMCP
// has it over MCP (MediaImports.kt, VideoSources.kt, ClipSource.kt). It's the team's: reading needs a signed-in user,
// changes metaos:write. Lists may ask for their episodes, files and who asked for them, so those are batched.
@Controller
class MediaImportsGraphQL(
    private val imports: MediaImports,
    private val clipSources: ClipSources,
    private val episodes: EpisodesRepository,
    private val media: MediaFilesRepository,
) {

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun episodeVideoSources(@Argument episode: String): VideoSourceList = imports.sources(episode)

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun mediaImports(@Argument episode: String?, @Argument statuses: List<MediaImportStatus>?, @Argument limit: Int): List<MediaImport> =
        imports.list(statuses ?: MediaImportStatus.entries, episode?.let { imports.findEpisode(it).id }, limit.coerceIn(1, 500))

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun clipSource(@Argument episode: String): ClipSourceState = clipSources.state(clipSources.findEpisode(episode))

    @MutationMapping
    @PreAuthorize(WRITES)
    fun fetchEpisodeVideo(@Argument episode: String, @Argument source: String?, @Argument replace: Boolean): MediaImport =
        imports.start(episode, source, replace)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun cancelMediaImport(@Argument id: UUID): MediaImport = imports.cancel(id)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun prepareEpisodeForClips(@Argument episode: String, @Argument source: String?, @Argument provider: String?): ClipSourceState =
        clipSources.prepare(episode, null, source, provider)

    @SchemaMapping(typeName = "MediaImport")
    fun source(job: MediaImport): VideoSourceKind = job.sourceKind

    @SchemaMapping(typeName = "MediaImport")
    fun name(job: MediaImport): String = job.sourceName

    @SchemaMapping(typeName = "MediaImport")
    fun ref(job: MediaImport): String = job.sourceRef

    @SchemaMapping(typeName = "MediaImport")
    fun where(job: MediaImport): String? = job.sourceWhere

    @BatchMapping(typeName = "MediaImport", field = "episode")
    fun importEpisodes(of: List<MediaImport>): Map<MediaImport, Episode> {
        val byId = episodes.findAllById(of.map { it.episodeId }.toSet()).associateBy { it.id }
        return of.mapNotNull { job -> byId[job.episodeId]?.let { job to it } }.toMap()
    }

    @BatchMapping(typeName = "MediaImport", field = "media")
    fun importMedia(of: List<MediaImport>): Map<MediaImport, MediaFile> {
        val byId = media.findAllById(of.mapNotNull { it.mediaId }.toSet()).associateBy { it.id }
        return of.mapNotNull { job -> job.mediaId?.let(byId::get)?.let { job to it } }.toMap()
    }

    @BatchMapping(typeName = "MediaImport", field = "exportAt")
    fun exportAt(of: List<MediaImport>): Map<MediaImport, String> = imports.exportAt(of).mapValues { it.value.toString() }

    @BatchMapping(typeName = "MediaImport", field = "queued")
    fun queued(of: List<MediaImport>): Map<MediaImport, Int> {
        val places = imports.places(of)
        return of.mapNotNull { job -> places[job.id]?.let { job to it } }.toMap()
    }

    @BatchMapping(typeName = "MediaImport", field = "requestedBy")
    fun importRequesters(of: List<MediaImport>): Map<MediaImport, String> = imports.requesters(of)
}
