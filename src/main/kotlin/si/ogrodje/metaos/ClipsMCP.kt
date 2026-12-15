package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** One of a clip's finals, the episode's file of kind CLIP, with a link that downloads it for an hour */
data class ClipFinalDto(
    val id: UUID,
    val format: ClipFormat?,
    val name: String,
    // Bytes; seconds
    val size: Long,
    val duration: Double?,
    val uploadedAt: OffsetDateTime,
    val downloadUrl: String?,
)

/** A clip as MCP clients get it: what it's of, its spec, how its render is, its previews and finals */
data class ClipDto(
    val id: UUID,
    // Its episode's code, else its title; its video and the transcript it's cut by
    val episode: String?,
    val episodeId: UUID,
    val title: String,
    val media: String,
    val mediaId: UUID,
    val transcriptId: UUID?,
    val status: ClipStatus,
    // What's rendering, or was rendered last, and of which formats
    val quality: ClipQuality?,
    val formatsRendered: List<ClipFormat>,
    // While QUEUED, its place in line at the clipper, 1 next; while RENDERING, how far, by tens
    val queued: Int?,
    val percent: Int?,
    val error: String?,
    // Its pieces as create_clip and update_clip take them, and how long they are together, in seconds
    val pieces: String,
    val seconds: Double,
    val spec: ClipSpecData,
    // Seconds, once rendered
    val duration: Double?,
    val previews: List<ClipPreviewDto>,
    val finals: List<ClipFinalDto>,
    val checks: List<ClipCheckData>,
    // What's said in it, fixes applied, a line a speaker's turn; get_clip's only
    val text: String?,
    // Why an agent suggested it, where one did (suggest_clips), and whether a person took it (accept_clip)
    val suggestion: ClipSuggestionDto?,
    val createdBy: String,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
)

/** Why an agent suggested a clip: its run, its rank among the run's (1 the best), why and its score, 0-100; and when a person took it */
data class ClipSuggestionDto(
    val runId: UUID,
    val rank: Int,
    val reason: String,
    val score: Int?,
    val accepted: Boolean,
    val acceptedAt: OffsetDateTime?,
)

fun clipSuggestionDto(clip: Clip, suggestion: ClipSuggestionData?): ClipSuggestionDto? = suggestion?.let {
    ClipSuggestionDto(it.runId, it.rank, it.reason, it.score, clip.acceptedAt != null, clip.acceptedAt)
}

/** A clip that was removed, and its finals, which stay the episode's files */
data class RemovedClipDto(val id: UUID, val title: String, val finalsKept: List<String>)

data class CameraSeatDto(
    val id: Int,
    val x: Double,
    val y: Double,
    val w: Double,
    val h: Double,
    val speaker: String?,
    // Who sits there: the person set, else the speaker's, once named
    val personId: UUID?,
    val person: String?,
    val confidence: Double?,
    val manual: Boolean,
)

data class CameraAngleDto(val id: String, val share: Double, val seats: List<CameraSeatDto>)

/** A video's cameras as MCP clients get them, with a link to its contact sheet for an hour */
data class CameraAnalysisDto(
    val id: UUID,
    val media: String,
    val mediaId: UUID,
    val status: CameraAnalysisStatus,
    val width: Int?,
    val height: Int?,
    val angles: List<CameraAngleDto>,
    val sheetUrl: String?,
    val error: String?,
    val requestedBy: String?,
    val createdAt: OffsetDateTime,
    val endedAt: OffsetDateTime?,
)

private const val PIECES =
    "The ranges of the video it's cut from, in order, as start-end, several by commas: seconds or [h:]mm:ss, e.g. " +
        "\"12:30-13:05, 13:40.5-14:02\"; at most 180 s together, where someone speaks (its transcript's word times, as " +
        "get_episode_transcript prints them, say where)"
private const val WHO =
    "Who's on screen when, rather than whoever speaks: each start-end=who, the who a person's ID (on the episode) or a " +
        "speaker's label, e.g. \"12:31-12:40=Speaker 2\""
private const val FIXES = "How words are written, whatever their case in the transcript: each word=Written, e.g. \"gams=GaMS\""
private const val FOCUS = "A speaker's label (e.g. Speaker 1) or a person's ID to keep on screen throughout; by default whoever speaks"

/**
 * Clips of episodes' videos and the videos' cameras over MCP (Clips.kt, as ClipsGraphQL has them). Changes are
 * transactions of their own, so the audit log has the tool's name (AuditingTransactionManager); renders start once
 * theirs is in.
 */
@Component
class ClipsMCP(
    private val clips: Clips,
    private val transcriptions: Transcriptions,
    private val mediaFiles: ObjectProvider<MediaFiles>,
    private val storage: ObjectProvider<Storage>,
    private val episodes: EpisodesRepository,
    private val people: PeopleRepository,
) {

    private fun toDtos(of: List<Clip>, text: Boolean = false): List<ClipDto> {
        val places = clips.places(of)
        val finals = clips.finals(of)
        val creators = clips.creators(of)
        val labels = episodes.findAllById(of.map { it.episodeId }.toSet()).associate { it.id to (it.code ?: it.title) }
        val words = if (text) clips.words(of) else emptyMap()
        return of.map { clip ->
            val spec = clips.spec(clip)
            ClipDto(
                id = checkNotNull(clip.id),
                episode = labels[clip.episodeId],
                episodeId = clip.episodeId,
                title = clip.title,
                media = clip.mediaName,
                mediaId = clip.mediaId,
                transcriptId = clip.transcriptId,
                status = clip.status,
                quality = clip.quality,
                formatsRendered = clip.formats.mapNotNull { name -> ClipFormat.entries.find { it.name == name } },
                queued = places[clip.id],
                percent = clip.percent,
                error = clip.error,
                pieces = spec.pieces.joinToString(", ") { "${clipTime(it.start)}-${clipTime(it.end)}" },
                seconds = spec.seconds(),
                spec = spec,
                duration = clip.duration,
                previews = clips.previewDtos(clip),
                finals = finals[clip].orEmpty().map { file ->
                    ClipFinalDto(
                        checkNotNull(file.id), file.clipFormat, file.name, file.size, file.info.duration, file.uploadedAt,
                        mediaFiles.ifAvailable?.downloadUrl(file)?.toString(),
                    )
                },
                checks = clips.checks(clip),
                text = words[clip]?.let(::said),
                suggestion = clipSuggestionDto(clip, clips.suggestion(clip)),
                createdBy = creators[clip] ?: "Someone",
                createdAt = clip.createdAt,
                updatedAt = clip.updatedAt,
            )
        }
    }

    // A line a speaker's turn, from where it starts: "[12:30] Speaker 1: ..."
    private fun said(words: List<ClipWord>): String =
        words.fold(mutableListOf<MutableList<ClipWord>>()) { turns, word ->
            if (turns.lastOrNull()?.last()?.speaker == word.speaker && turns.isNotEmpty()) turns.last() += word
            else turns += mutableListOf(word)
            turns
        }.joinToString("\n") { turn ->
            val who = turn.first().speaker?.let { "${speakerTitle(it)}: " }.orEmpty()
            "[${clipTime(turn.first().start)}] $who${turn.joinToString(" ") { it.text }}"
        }

    private fun toDto(clip: Clip, text: Boolean = false) = toDtos(listOf(clip), text).single()

    private fun toDto(analysis: ClipAnalysis): CameraAnalysisDto {
        val angles = clips.anglesWithPeople(analysis)
        val names = people.findAllById(angles.flatMap { it.seats }.mapNotNull { it.personId?.toUuidOrNull() }.toSet())
            .associate { it.id to it.name }
        return CameraAnalysisDto(
            id = checkNotNull(analysis.id),
            media = analysis.mediaName,
            mediaId = analysis.mediaId,
            status = analysis.status,
            width = analysis.width,
            height = analysis.height,
            angles = angles.map { angle ->
                CameraAngleDto(angle.id, angle.share, angle.seats.map {
                    val person = it.personId?.toUuidOrNull()
                    CameraSeatDto(it.id, it.x, it.y, it.w, it.h, it.speaker, person, names[person], it.confidence, it.manual)
                })
            },
            sheetUrl = analysis.sheetPath?.let { storage.ifAvailable?.downloadUrl(it, Duration.ofHours(1))?.toString() },
            error = analysis.error,
            requestedBy = analysis.requesterId?.let { transcriptions.requesters(listOf(it to analysis.requester))[it] } ?: analysis.requester,
            createdAt = analysis.createdAt,
            endedAt = analysis.endedAt,
        )
    }

    private fun tightOf(tight: Double?, otherwise: Double?): Double? = when (tight) {
        null -> otherwise
        0.0 -> null
        else -> tight
    }

    private fun whoOf(written: List<String>): List<ClipWho> = written.map { it.trim() }.filter { it.isNotEmpty() }.map { span ->
        val (times, who) = span.split('=', limit = 2).map { it.trim() }.takeIf { it.size == 2 && it[1].isNotEmpty() }
            ?: throw IllegalArgumentException("\"$span\" isn't who's on screen when: start-end=person ID or speaker")
        val piece = parseClipPieces(times).singleOrNull() ?: throw IllegalArgumentException("\"$span\" has one start-end")
        val person = who.toUuidOrNull()
        ClipWho(piece.start, piece.end, person, who.takeIf { person == null })
    }

    private fun fixesOf(written: List<String>): List<ClipFix> = written.map { it.trim() }.filter { it.isNotEmpty() }.map { fix ->
        val (word, replacement) = fix.split('=', limit = 2).takeIf { it.size == 2 }
            ?: throw IllegalArgumentException("\"$fix\" isn't a fix: word=Written")
        ClipFix(word, replacement)
    }

    private fun parseStatuses(status: String?): Collection<ClipStatus> = when (status?.trim()?.lowercase()) {
        null, "", "all" -> ClipStatus.entries
        "on" -> ClipStatus.ON
        else -> listOf(
            requireNotNull(ClipStatus.entries.find { it.name.equals(status.trim(), ignoreCase = true) }) {
                "A clip is on, suggested, draft, queued, rendering, ready, failed or cancelled, not $status"
            }
        )
    }

    @McpTool(
        name = "list_clips",
        annotations = McpTool.McpAnnotations(
            title = "List clips",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "Clips of episodes' videos, the latest first: each with its episode, title, pieces, style and " +
            "formats, and how far it is: SUGGESTED (an agent's, not rendered), DRAFT (not rendered as it is), QUEUED " +
            "(waiting for its video's cameras or its turn at the clipper, with its place in line), RENDERING (with how " +
            "far, by tens), READY, FAILED (with why) or CANCELLED; its previews' links, for an hour, and its finals, the " +
            "episode's files; and for one an agent suggested (suggest_clips), its suggestion: its rank, why and its " +
            "score, and whether a person accepted it. get_clip adds what's said in it"
    )
    fun listClips(
        @McpToolParam(description = "Only those of this episode: $EPISODE_REF", required = false) code: String?,
        @McpToolParam(description = "Which: on (queued or rendering), suggested, draft, ready, failed, cancelled or all; all by default", required = false) status: String?,
        @McpToolParam(description = "Only those in this style: CHILL or BOLD", required = false) style: ClipStyle?,
        @McpToolParam(description = "At most this many, up to 500; 20 by default", required = false) limit: Int?,
        @McpToolParam(
            description = "true: only agents' suggestions nobody has accepted or dismissed yet, whatever their status; false: all but them",
            required = false,
        ) suggested: Boolean?,
    ): List<ClipDto> {
        val episode = code?.let { clips.findEpisode(it).id }
        return toDtos(clips.list(parseStatuses(status), style, episode, (limit ?: 20).coerceIn(1, 500), suggested))
    }

    @McpTool(
        name = "get_clip",
        annotations = McpTool.McpAnnotations(
            title = "Get clip",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "One clip by its ID, as it is now, e.g. to watch it render: its spec, status, what the clipper's " +
            "checks found in each format (ISSUE or NOTE, at a time in the clip), each format's preview (a link for an " +
            "hour, with its grid of a frame a second and its cover), its finals, and what's said in it, a line a turn"
    )
    fun getClip(@McpToolParam(description = "The clip's ID, from create_clip or list_clips") id: UUID): ClipDto = toDto(clips.get(id), text = true)

    @Transactional
    @McpTool(
        name = "create_clip",
        annotations = McpTool.McpAnnotations(
            title = "Create clip",
            readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false
        ),
        description = "Make a short clip of one of an episode's videos (by default its full video), cut at its " +
            "transcript's words (it needs one; Soniox's tells speakers apart, so the clipper shows whoever speaks), with " +
            "pauses cut out: VERTICAL (1080 × 1920) and/or SQUARE (1080 × 1080), CHILL or BOLD, with a headline, captions " +
            "and an end card. Then, by default, its previews render, in a durable workflow on Temporal: the video's " +
            "cameras are analysed first, once a file, and the clipper renders one clip at a time, so others wait their " +
            "turn; get_clip says how it's going and links the previews. Its title is the episode's code and the headline, " +
            "unless given. render_clip renders the finals, once a person has seen the previews"
    )
    fun createClip(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(description = PIECES) pieces: String,
        @McpToolParam(description = "CHILL (captions under the speaker, a quiet headline) or BOLD (big words, a sticker); CHILL by default", required = false) style: ClipStyle?,
        @McpToolParam(description = "VERTICAL, SQUARE or both; VERTICAL by default", required = false) formats: List<ClipFormat>?,
        @McpToolParam(description = "What it says on top, up to 120 characters", required = false) headline: String?,
        @McpToolParam(description = "Its title; by default the episode's code and the headline", required = false) title: String?,
        @McpToolParam(description = "The video's ID, from list_episode_media; by default the episode's full video", required = false) media: UUID?,
        @McpToolParam(description = "BOLD's sticker, up to 40 characters", required = false) sticker: String?,
        @McpToolParam(description = "The word the sticker comes on with; by default from the start", required = false) stickerWord: String?,
        @McpToolParam(description = FOCUS, required = false) focus: String?,
        @McpToolParam(description = WHO, required = false) who: List<String>?,
        @McpToolParam(description = FIXES, required = false) fixes: List<String>?,
        @McpToolParam(description = "Pauses longer than this many seconds are cut; 0 keeps them all; 0.45 by default", required = false) tight: Double?,
        @McpToolParam(description = "Whether it ends with the episode's card; true by default", required = false) endCard: Boolean?,
        @McpToolParam(description = "Render its previews now; true by default", required = false) render: Boolean?,
    ): ClipDto {
        val spec = ClipSpecData(
            pieces = parseClipPieces(pieces),
            tight = tightOf(tight, DEFAULT_TIGHT),
            style = style ?: ClipStyle.CHILL,
            formats = formats?.ifEmpty { null } ?: listOf(ClipFormat.VERTICAL),
            headline = headline,
            sticker = sticker?.let { ClipSticker(it, stickerWord) },
            focus = focus,
            who = whoOf(who.orEmpty()),
            fixes = fixesOf(fixes.orEmpty()),
            endCard = endCard ?: true,
        )
        return toDto(clips.create(code, media, title, spec, render ?: true))
    }

    @Transactional
    @McpTool(
        name = "update_clip",
        annotations = McpTool.McpAnnotations(
            title = "Update clip",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Change a clip: its title, pieces, style, formats, headline, sticker, who's on screen, spelling " +
            "or end card; what's left out stays as it is, and empty text clears it (an empty title is the episode's code " +
            "and the headline again). A clip whose spec changed is a DRAFT until it's rendered again (render_clip); its " +
            "previews stay till then. Not while it's rendering, nor an agent's suggestion until it's accepted (accept_clip)"
    )
    fun updateClip(
        @McpToolParam(description = "The clip's ID, from create_clip or list_clips") id: UUID,
        @McpToolParam(description = "Its title", required = false) title: String?,
        @McpToolParam(description = PIECES, required = false) pieces: String?,
        @McpToolParam(description = "CHILL or BOLD", required = false) style: ClipStyle?,
        @McpToolParam(description = "VERTICAL, SQUARE or both", required = false) formats: List<ClipFormat>?,
        @McpToolParam(description = "What it says on top, up to 120 characters", required = false) headline: String?,
        @McpToolParam(description = "BOLD's sticker, up to 40 characters", required = false) sticker: String?,
        @McpToolParam(description = "The word the sticker comes on with; empty: from the start", required = false) stickerWord: String?,
        @McpToolParam(description = FOCUS, required = false) focus: String?,
        @McpToolParam(description = "$WHO; these in place of those it has, none clearing them", required = false) who: List<String>?,
        @McpToolParam(description = "$FIXES; these in place of those it has, none clearing them", required = false) fixes: List<String>?,
        @McpToolParam(description = "Pauses longer than this many seconds are cut; 0 keeps them all", required = false) tight: Double?,
        @McpToolParam(description = "Whether it ends with the episode's card", required = false) endCard: Boolean?,
    ): ClipDto {
        val clip = clips.find(id)
        val current = clips.spec(clip)
        val changed = listOf(pieces, style, formats, headline, sticker, stickerWord, focus, who, fixes, tight, endCard).any { it != null }
        val spec = if (!changed) null else current.copy(
            pieces = pieces?.let(::parseClipPieces) ?: current.pieces,
            tight = tightOf(tight, current.tight),
            style = style ?: current.style,
            formats = formats?.ifEmpty { null } ?: current.formats,
            headline = if (headline != null) headline else current.headline,
            sticker = when {
                sticker != null -> sticker.takeIf { it.isNotBlank() }?.let { ClipSticker(it, stickerWord ?: current.sticker?.word) }
                stickerWord != null -> current.sticker?.copy(word = stickerWord)
                else -> current.sticker
            },
            focus = if (focus != null) focus else current.focus,
            who = who?.let(::whoOf) ?: current.who,
            fixes = fixes?.let(::fixesOf) ?: current.fixes,
            endCard = endCard ?: current.endCard,
        )
        return toDto(clips.update(id, title, spec))
    }

    @Transactional
    @McpTool(
        name = "render_clip",
        annotations = McpTool.McpAnnotations(
            title = "Render clip",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Render a clip again: its previews (half size, under 10 MB, in place of those it had), or its " +
            "finals (full size, 30 fps), which become the episode's video files of kind CLIP, one a format, in place of " +
            "the ones it had, for YouTube (upload_youtube_video, by the file's ID) or to download. A person renders the " +
            "finals, once they've seen the previews: MetaOS's own agents may not, nor of a suggestion nobody accepted. By " +
            "default all of its formats; one that's rendering the same already is answered as it is"
    )
    fun renderClip(
        @McpToolParam(description = "The clip's ID, from create_clip or list_clips") id: UUID,
        @McpToolParam(description = "Its finals rather than previews; false by default", required = false) final: Boolean?,
        @McpToolParam(description = "Only these of its formats: VERTICAL, SQUARE", required = false) formats: List<ClipFormat>?,
    ): ClipDto = toDto(clips.render(id, final == true, formats))

    @Transactional
    @McpTool(
        name = "cancel_clip",
        annotations = McpTool.McpAnnotations(
            title = "Cancel clip",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Stop a clip's render, waiting or on; the clipper stops at its next heartbeat. The clip keeps the " +
            "previews and finals it had"
    )
    fun cancelClip(@McpToolParam(description = "The clip's ID, from list_clips") id: UUID): ClipDto = toDto(clips.cancel(id))

    @Transactional
    @McpTool(
        name = "remove_clip",
        annotations = McpTool.McpAnnotations(
            title = "Remove clip",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Remove a clip, stopping its render; the history keeps that it was there. Its finals stay the " +
            "episode's files until they're removed there (remove_episode_media). Removing an agent's suggestion nobody " +
            "accepted dismisses it, and suggest_clips doesn't suggest its moment again"
    )
    fun removeClip(@McpToolParam(description = "The clip's ID, from list_clips") id: UUID): RemovedClipDto {
        val removed = clips.remove(id)
        return RemovedClipDto(checkNotNull(removed.id), removed.title, clips.finals(listOf(removed))[removed].orEmpty().map { it.name })
    }

    @Transactional
    @McpTool(
        name = "accept_clip",
        annotations = McpTool.McpAnnotations(
            title = "Accept clip",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Accept a clip an agent suggested (suggest_clips), once a person has looked at it: a clip like any " +
            "other then, a DRAFT until it's rendered, with its previews and spec, which update_clip changes and " +
            "render_clip renders the finals of. Not for MetaOS's agents: a person decides. Dismissing one is remove_clip"
    )
    fun acceptClip(@McpToolParam(description = "The suggested clip's ID, from list_clips") id: UUID): ClipDto = toDto(clips.accept(id))

    @McpTool(
        name = "get_episode_cameras",
        annotations = McpTool.McpAnnotations(
            title = "Get episode cameras",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "One of an episode's videos' camera analysis, as the clipper made it for its clips: its angles " +
            "(A1, A2, ..., the one on screen most first, with its share of the time), each with its seats (where a face " +
            "usually is, from the left, as fractions of the frame), the transcript's speaker matched to each and who sits " +
            "there (the person set_camera_seat set, else the speaker's, once named), and a link to its contact sheet, " +
            "for an hour"
    )
    fun getEpisodeCameras(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(description = "The video's ID, from list_episode_media; by default the episode's full video", required = false) media: UUID?,
    ): CameraAnalysisDto {
        val file = clips.video(code, media)
        val analysis = requireNotNull(clips.analysis(checkNotNull(file.id))) {
            "${file.name}'s cameras aren't analysed yet: rendering a clip of it does that first, or analyse_cameras"
        }
        return toDto(analysis)
    }

    @Transactional
    @McpTool(
        name = "analyse_cameras",
        annotations = McpTool.McpAnnotations(
            title = "Analyse cameras",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Analyse one of an episode's videos' camera angles and who sits where, in a durable workflow, at " +
            "its turn at the clipper; rendering a clip does it first anyway, once a file. Again only with again, which " +
            "keeps the seats set_camera_seat set; one that's on is answered as it is. get_episode_cameras says how it went"
    )
    fun analyseCameras(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(description = "The video's ID, from list_episode_media; by default the episode's full video", required = false) media: UUID?,
        @McpToolParam(description = "Analyse it again, if it's analysed; false by default", required = false) again: Boolean?,
    ): CameraAnalysisDto = toDto(clips.analyse(checkNotNull(clips.video(code, media).id), again == true))

    @Transactional
    @McpTool(
        name = "set_camera_seat",
        annotations = McpTool.McpAnnotations(
            title = "Set camera seat",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Say who sits in a seat of a video's camera angle, as get_episode_cameras lists them: a person on " +
            "the episode, which analysing it again keeps; without one, the seat goes by its speaker again. Clips rendered " +
            "since show them there"
    )
    fun setCameraSeat(
        @McpToolParam(description = "The camera analysis's ID, from get_episode_cameras") analysis: UUID,
        @McpToolParam(description = "The angle, e.g. A1") angle: String,
        @McpToolParam(description = "The seat, 1 the leftmost") seat: Int,
        @McpToolParam(description = "The person's ID, from list_episode_people; none to go by the speaker", required = false) person: UUID?,
    ): CameraAnalysisDto = toDto(clips.setSeat(analysis, angle, seat, person))
}
