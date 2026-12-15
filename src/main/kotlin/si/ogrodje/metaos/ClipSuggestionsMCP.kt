package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Finding moments to clip over MCP (ClipSuggestions.kt, as ClipSuggestionsGraphQL has them): asking an agent for them,
 * watching and cancelling its run. What it finds are clips (ClipsMCP): list_clips with suggested lists them, accept_clip
 * takes one, remove_clip dismisses it.
 */
@Component
class ClipSuggestionsMCP(private val suggestions: ClipSuggestions) {

    @McpTool(
        name = "suggest_clips",
        annotations = McpTool.McpAnnotations(
            title = "Suggest clips",
            readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false
        ),
        description = "Ask MetaOS's agent for moments to clip in one of an episode's videos: it reads the video's " +
            "transcript and picks those that stand on their own (a setup and a payoff, 20 to 60 s by default), each " +
            "with a headline in the episode's language, a style, who's on screen, why and a score; MetaOS cuts them at " +
            "the transcript's words, leaves out what the video's clips have and what the team dismissed before, and " +
            "keeps the best as SUGGESTED clips, whose previews then render. Where the episode has no full video in " +
            "MetaOS, or it no transcript with its words, they're got first (PREPARING). Answers at once, with the run; " +
            "get_clip_suggestions watches it, list_clips with suggested lists what it found, which a person accepts " +
            "(accept_clip) or dismisses (remove_clip). It takes a few minutes, more to get the video first"
    )
    fun suggestClips(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(description = "The video's ID, from list_episode_media; by default its full video", required = false) media: UUID?,
        @McpToolParam(description = "How many moments to keep, 1 to $MAX_MOMENTS; $DEFAULT_MOMENTS by default", required = false) count: Int?,
        @McpToolParam(
            description = "What to look for, in your words, e.g. \"the story about the outage\" or \"short ones, 15 to 30 s\"",
            required = false,
        ) notes: String?,
    ): ClipSuggestionRunDto = suggestions.dtos(listOf(suggestions.suggest(code, media, count, notes))).single()

    @McpTool(
        name = "get_clip_suggestions",
        annotations = McpTool.McpAnnotations(
            title = "Get clip suggestions",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "One run that finds moments to clip, by its ID from suggest_clips, as it is now: QUEUED (waiting " +
            "for its turn among MetaOS's agents, with its place in line), PREPARING (getting the episode's video or its " +
            "transcript first), RUNNING (the agent reading it), DONE (with how many moments it kept, found, which " +
            "list_clips with suggested lists), FAILED (with why) or CANCELLED. Asking every minute or so is enough"
    )
    fun getClipSuggestions(@McpToolParam(description = "The run's ID, from suggest_clips") id: UUID): ClipSuggestionRunDto =
        suggestions.dtos(listOf(suggestions.get(id))).single()

    @McpTool(
        name = "cancel_clip_suggestions",
        annotations = McpTool.McpAnnotations(
            title = "Cancel clip suggestions",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Stop a run that finds moments (queued, preparing or running): the agent stops, and so does the " +
            "video's preparation it started; the clips suggested before stay"
    )
    fun cancelClipSuggestions(@McpToolParam(description = "The run's ID, from suggest_clips") id: UUID): ClipSuggestionRunDto {
        val run = suggestions.cancel(id)
        return suggestions.dtos(listOf(run), if (run.status.on) "Cancelling: it stops in a moment" else null).single()
    }
}
