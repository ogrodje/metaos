package si.ogrodje.metaos

import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Controller

// Google's exports of the channel's videos over GraphQL, for the YouTube page, as YouTubeExportsMCP has them over MCP
// (YouTubeExports.kt). The team's: reading needs a signed-in user, changes metaos:write. Never the export's links.
@Controller
class YouTubeExportsGraphQL(
    private val exports: YouTubeExports,
    private val episodes: EpisodesRepository,
    private val jobs: MediaImportsRepository,
) {

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun youtubeExport(): YouTubeExportState = exports.state()

    @MutationMapping
    @PreAuthorize(WRITES)
    fun exportYouTubeVideos(): YouTubeExportState {
        exports.start()
        return exports.state()
    }

    @MutationMapping
    @PreAuthorize(WRITES)
    fun fetchMissingEpisodeVideos(@Argument dryRun: Boolean): MissingVideos = exports.fetchMissing(dryRun)

    // What fetching every released episode's missing video would do, only when it's asked for
    @SchemaMapping(typeName = "YouTubeExportState")
    fun missing(state: YouTubeExportState): MissingVideos = exports.fetchMissing(dryRun = true)

    @SchemaMapping(typeName = "YouTubeExport")
    fun files(export: YouTubeExportDto): List<YouTubeExportFileDto> =
        export.files ?: exports.dto(exports.get(export.id), files = true).files.orEmpty()

    @BatchMapping(typeName = "YouTubeExportFile", field = "episode")
    fun fileEpisodes(of: List<YouTubeExportFileDto>): Map<YouTubeExportFileDto, Episode> {
        val byId = episodes.findAllById(of.mapNotNull { it.episodeId }.toSet()).associateBy { it.id }
        return of.mapNotNull { file -> file.episodeId?.let(byId::get)?.let { file to it } }.toMap()
    }

    @BatchMapping(typeName = "MissingVideoFetch", field = "episode")
    fun fetchEpisodes(of: List<MissingVideoFetch>): Map<MissingVideoFetch, Episode> {
        val byId = episodes.findAllById(of.map { it.episodeId }.toSet()).associateBy { it.id }
        return of.mapNotNull { one -> byId[one.episodeId]?.let { one to it } }.toMap()
    }

    @SchemaMapping(typeName = "MissingVideoFetch", field = "code")
    fun fetchCode(one: MissingVideoFetch): String = one.episode

    @BatchMapping(typeName = "MissingVideoFetch", field = "fetch")
    fun fetches(of: List<MissingVideoFetch>): Map<MissingVideoFetch, MediaImport> {
        val byId = jobs.findAllById(of.mapNotNull { it.importId }.toSet()).associateBy { it.id }
        return of.mapNotNull { one -> one.importId?.let(byId::get)?.let { one to it } }.toMap()
    }

    @BatchMapping(typeName = "SkippedVideoFetch", field = "episode")
    fun skippedEpisodes(of: List<SkippedVideoFetch>): Map<SkippedVideoFetch, Episode> {
        val byId = episodes.findAllById(of.map { it.episodeId }.toSet()).associateBy { it.id }
        return of.mapNotNull { one -> byId[one.episodeId]?.let { one to it } }.toMap()
    }

    @SchemaMapping(typeName = "SkippedVideoFetch", field = "code")
    fun skippedCode(one: SkippedVideoFetch): String = one.episode
}
