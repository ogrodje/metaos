package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Fetching episodes' full videos into MetaOS over MCP (MediaImports.kt, VideoSources.kt, as MediaImportsGraphQL has
 * them): where an episode's video can be fetched from, fetching it, and watching and cancelling that; and getting an
 * episode ready for clips (ClipSource.kt), its video and a transcript of it. Fetching needs Temporal (TEMPORAL_ADDRESS)
 * and the bucket.
 */
@Component
class MediaImportsMCP(
    private val imports: MediaImports,
    private val clipSources: ClipSources,
) {

    @McpTool(
        name = "list_episode_video_sources",
        annotations = McpTool.McpAnnotations(
            title = "List episode video sources",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Where an episode's full video can be fetched from into MetaOS (fetch_episode_video), for one " +
            "that has none, e.g. to make clips of: the videos (MP4, MOV) in its linked Dropbox and Koofr folders and the " +
            "folders right in them, then in its recording session's, then its videos on YouTube as they were uploaded, " +
            "public and unlisted: those in Google's latest export of the channel (export_youtube_videos), then those no " +
            "export that can be fetched from has yet (needsExport, e.g. as there's none, or they were uploaded since), " +
            "which fetching asks Google to export first, as their size is known only then. Patreon's videos aren't fetched. " +
            "Each with its ref, to fetch it by, its size where it's known, and a guess at whether it's the whole " +
            "episode, with why: not a bonus, short, clip or a camera's own file; one with the episode's code or title in " +
            "its name, or the largest in its own folders; on YouTube, the video its YouTube link is to, or one as long " +
            "as its full audio. The best guess is marked best, and fetched when none is named. problems says what " +
            "couldn't be looked at, e.g. a folder that's gone or an export whose links have expired"
    )
    fun listEpisodeVideoSources(@McpToolParam(description = EPISODE_REF) code: String): VideoSourceList = imports.sources(code)

    @McpTool(
        name = "fetch_episode_video",
        annotations = McpTool.McpAnnotations(
            title = "Fetch episode video",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Fetch an episode's full video into MetaOS's bucket, in a durable workflow on Temporal, from one " +
            "of its sources (list_episode_video_sources), by default the best guess: it streams the file through " +
            "MetaOS in chunks, going on where it broke off, then ffprobe reads it and it's the episode's full video, as " +
            "if it were uploaded on its page. It answers at once; list_media_imports and get_media_import say how it's " +
            "going (its place in line, how much is there), cancel_media_import stops it. Fetches take turns. A video " +
            "on YouTube that no export has yet (needsExport) is EXPORTING first: MetaOS asks Google to export the " +
            "channel's videos, once none is on and Google allows another (one a day), and waits for it, which takes " +
            "minutes to hours. An episode that has a full video gets another only with replace, which replaces it. " +
            "Nothing in Dropbox, Koofr or YouTube changes"
    )
    fun fetchEpisodeVideo(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(description = "Which video, by its ref from list_episode_video_sources; by default the best guess", required = false) source: String?,
        @McpToolParam(description = "Replace the episode's full video, if it has one; false by default", required = false) replace: Boolean?,
    ): MediaImportDto = imports.dtos(listOf(imports.start(code, source, replace == true))).single()

    @McpTool(
        name = "list_media_imports",
        annotations = McpTool.McpAnnotations(
            title = "List video fetches",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Fetches of episodes' full videos into MetaOS (fetch_episode_video, prepare_episode_for_clips), " +
            "the latest first: each with its episode, where it's from, and how far it is: EXPORTING (waiting for Google's " +
            "export of the YouTube channel, which has its video, with exportAt, when MetaOS asks Google for it, where " +
            "it waits for that), QUEUED (waiting for its turn, with its place in line), FETCHING (with how much is in " +
            "the bucket, by tens), PROBING (ffprobe reading it), DONE (with the file it made, mediaId), FAILED (with " +
            "why) or CANCELLED"
    )
    fun listMediaImports(
        @McpToolParam(description = "Which: on (exporting, queued, fetching or probing), done, failed, cancelled or all; all by default", required = false) status: String?,
        @McpToolParam(description = "Only those of this episode: $EPISODE_REF", required = false) code: String?,
        @McpToolParam(description = "At most this many, up to 500; 20 by default", required = false) limit: Int?,
    ): List<MediaImportDto> {
        val statuses = when (status?.trim()?.lowercase()) {
            null, "", "all" -> MediaImportStatus.entries
            "on" -> MediaImportStatus.ON
            else -> listOf(
                requireNotNull(MediaImportStatus.entries.find { it.name.equals(status.trim(), ignoreCase = true) }) {
                    "A fetch is on, done, failed or cancelled, not $status"
                }
            )
        }
        val episode = code?.let { imports.findEpisode(it).id }
        return imports.dtos(imports.list(statuses, episode, (limit ?: 20).coerceIn(1, 500)))
    }

    @McpTool(
        name = "get_media_import",
        annotations = McpTool.McpAnnotations(
            title = "Get video fetch",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "One fetch of an episode's video by its ID, from fetch_episode_video or list_media_imports, as it " +
            "is now, to watch it: EXPORTING (waiting for Google's export of the YouTube channel, with exportAt where " +
            "MetaOS waits to ask for it), QUEUED (with its place in line), FETCHING (with how much is in the bucket), " +
            "PROBING, DONE (with the file it made, mediaId), FAILED (with why) or CANCELLED. An episode's video takes " +
            "minutes to an hour, and Google's export hours, so asking every few minutes is enough"
    )
    fun getMediaImport(@McpToolParam(description = "The fetch's ID, from fetch_episode_video or list_media_imports") id: UUID): MediaImportDto =
        imports.dtos(listOf(imports.get(id))).single()

    @McpTool(
        name = "cancel_media_import",
        annotations = McpTool.McpAnnotations(
            title = "Cancel video fetch",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Cancel a fetch of an episode's video that's on (exporting, queued, fetching or probing): it stops, " +
            "and what was sent to the bucket goes; Google's export of the channel goes on. The episode keeps the full " +
            "video it had"
    )
    fun cancelMediaImport(@McpToolParam(description = "The fetch's ID, from fetch_episode_video or list_media_imports") id: UUID): MediaImportDto =
        imports.dtos(listOf(imports.cancel(id))).single()

    @McpTool(
        name = "prepare_episode_for_clips",
        annotations = McpTool.McpAnnotations(
            title = "Prepare episode for clips",
            readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Get an episode ready for clips (create_clip), in a durable workflow on Temporal: its full video, " +
            "fetched from its Dropbox or Koofr folders or YouTube when MetaOS has none (fetch_episode_video; source " +
            "names which, by default the best guess; from YouTube once Google has exported the channel's videos, which " +
            "MetaOS asks for where no export has it, and which takes hours), and a transcript of it with its words, " +
            "transcribed when it has none, by " +
            "soniox unless told another (transcribe_episode). What's on already is waited for, not started again; " +
            "nothing it has is replaced. It answers at once with how ready it is: ready once both are there, else " +
            "what's missing, and the fetch and transcription with how far they are; asked again, it says the same, so " +
            "call it every few minutes till it's ready"
    )
    fun prepareEpisodeForClips(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(description = "The video to make clips of, by its file's ID (list_episode_media); by default the full video", required = false) media: UUID?,
        @McpToolParam(description = "Where to fetch the full video from, by its ref from list_episode_video_sources; by default the best guess", required = false) source: String?,
        @McpToolParam(description = "Who transcribes it: google or soniox; soniox by default, which tells speakers apart", required = false) provider: String?,
    ): ClipSourceDto = clipSources.dto(clipSources.prepare(code, media, source, provider))
}
