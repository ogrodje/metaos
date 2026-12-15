package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Google's exports of the channel's videos over MCP (YouTubeExports.kt, as YouTubeExportsGraphQL has them): asking for
 * one, how it is and what's in it, and fetching every released episode's missing full video from it. Never the
 * export's links. Exporting needs the bot's Data Portability token (GOOGLE_PORTABILITY_REFRESH_TOKEN) and Temporal.
 */
@Component
class YouTubeExportsMCP(private val exports: YouTubeExports) {

    @McpTool(
        name = "export_youtube_videos",
        annotations = McpTool.McpAnnotations(
            title = "Export YouTube videos",
            readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Ask Google for an export of Ogrodje's YouTube channel's public and unlisted videos, their " +
            "original files as uploaded, through its Data Portability API, which YouTube's own API never hands out, in " +
            "a durable workflow on Temporal: Google makes it in minutes to hours, then MetaOS reads where each video is " +
            "in it, without downloading it, and which of the channel's videos and episodes each is. Then an episode's " +
            "full video can be fetched from it (list_episode_video_sources, fetch_episode_video, " +
            "fetch_missing_episode_videos). Google allows one a day: it's refused within a day of the last, saying when " +
            "the next can be asked for, and while one is on. It answers at once; get_youtube_export says how it's going. " +
            "Its links expire after some days, and then it's exported again"
    )
    fun exportYouTubeVideos(): YouTubeExportDto = exports.dto(exports.start(), files = false)

    @McpTool(
        name = "get_youtube_export",
        annotations = McpTool.McpAnnotations(
            title = "Get YouTube export",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Google's latest export of the channel's videos (export_youtube_videos), or one by its ID, as it is " +
            "now: STARTING, PREPARING (Google's making it), INDEXING (MetaOS reading its parts, with how many it has), " +
            "READY or FAILED (with why); when the channel was exported, how many video files it has, how many are known " +
            "to be the channel's videos (matched) and of those an episode's, whether it can still be fetched from " +
            "(usable: its links expire), and when the next export can be asked for (nextAt). With files, each video " +
            "file: its name and size, the video it is and how that's known (its ID or title in its name, or its size or " +
            "name as uploaded), or why it couldn't be told for sure, and the episode the video is. Never the links"
    )
    fun getYouTubeExport(
        @McpToolParam(description = "The export's ID; by default the latest", required = false) id: UUID?,
        @McpToolParam(description = "List its video files too; true by default", required = false) files: Boolean?,
    ): YouTubeExportState {
        val state = exports.state()
        val export = id?.let(exports::get) ?: exports.latest()
        return state.copy(latest = export?.let { exports.dto(it, files = files != false) })
    }

    @McpTool(
        name = "fetch_missing_episode_videos",
        annotations = McpTool.McpAnnotations(
            title = "Fetch missing episode videos",
            readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Fetch every released episode's missing full video from Google's latest export of the channel " +
            "(export_youtube_videos), each in its own durable workflow, as fetch_episode_video does: those whose video " +
            "on the channel is in the export and looks like the whole episode (the video its YouTube link is to, or one " +
            "as long as its full audio). Fetches take turns, two at once; list_media_imports says how they're going. " +
            "Episodes with a full video, or whose video is being fetched, are left as they are, never replaced. It " +
            "answers which it's fetching and which it left, and why, e.g. no video on the channel or not in the " +
            "export. With dryRun, it only says what it would do"
    )
    fun fetchMissingEpisodeVideos(
        @McpToolParam(description = "Only say which it would fetch and which it would leave; false by default", required = false) dryRun: Boolean?,
    ): MissingVideos = exports.fetchMissing(dryRun == true)
}
