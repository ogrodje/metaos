package si.ogrodje.metaos

import org.springframework.beans.factory.ObjectProvider
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Controller
import java.time.Duration
import java.util.UUID

/**
 * A clip's spec as GraphQL's ClipSpecInput has it, a map, so a tight that's left out (the default) and one that's null
 * (keeping the pauses) aren't the same
 */
fun clipSpecOf(input: Map<String, Any?>): ClipSpecData {
    fun maps(key: String) = (input[key] as? List<*>).orEmpty().map { it as Map<*, *> }
    fun number(map: Map<*, *>, key: String) = (map[key] as Number).toDouble()
    return ClipSpecData(
        pieces = maps("pieces").map { ClipPiece(number(it, "start"), number(it, "end")) },
        tight = if ("tight" in input) (input["tight"] as Number?)?.toDouble() else DEFAULT_TIGHT,
        style = ClipStyle.valueOf(input["style"].toString()),
        formats = (input["formats"] as? List<*>).orEmpty().map { ClipFormat.valueOf(it.toString()) },
        headline = input["headline"] as String?,
        sticker = (input["sticker"] as Map<*, *>?)?.let { ClipSticker(it["text"].toString(), it["word"] as String?) },
        focus = input["focus"] as String?,
        who = maps("who").map {
            val person = it["person"]?.toString()?.let { id -> requireNotNull(id.toUuidOrNull()) { "$id isn't a person's ID" } }
            ClipWho(number(it, "from"), number(it, "to"), person, it["speaker"] as String?)
        },
        fixes = maps("fixes").map { ClipFix(it["word"].toString(), it["replacement"].toString()) },
        endCard = input["endCard"] as Boolean? ?: true,
    )
}

// Clips and videos' cameras over GraphQL, for MetaOS's pages, as ClipsMCP has them over MCP (Clips.kt). They're the
// team's: an episode's clips are empty for anyone else, and the rest needs a signed-in user. Lists may ask for their
// episodes, finals, words, who made them and their places in line, so those are batched.
@Controller
class ClipsGraphQL(
    private val clips: Clips,
    private val episodes: EpisodesRepository,
    private val people: PeopleRepository,
    private val storage: ObjectProvider<Storage>,
) {

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun clips(
        @Argument statuses: List<ClipStatus>?,
        @Argument style: ClipStyle?,
        @Argument episode: UUID?,
        @Argument limit: Int,
        @Argument suggested: Boolean?,
    ): List<Clip> = clips.list(statuses ?: ClipStatus.entries, style, episode, limit.coerceIn(1, 1000), suggested)

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun clip(@Argument id: UUID): Clip? =
        try {
            clips.get(id)
        } catch (_: IllegalArgumentException) {
            null
        }

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun cameraAnalysis(@Argument media: UUID): ClipAnalysis? = clips.analysis(media)

    @BatchMapping(typeName = "Episode", field = "clips")
    fun episodeClips(of: List<Episode>): Map<Episode, List<Clip>> =
        if (signedIn()) clips.of(of) else of.associateWith { emptyList() }

    // Null once it's deleted
    @BatchMapping(typeName = "Clip", field = "episode")
    fun clipEpisodes(of: List<Clip>): Map<Clip, Episode> {
        val byId = episodes.findAllById(of.map { it.episodeId }.toSet()).associateBy { it.id }
        return of.mapNotNull { clip -> byId[clip.episodeId]?.let { clip to it } }.toMap()
    }

    @BatchMapping(typeName = "Clip", field = "queued")
    fun queued(of: List<Clip>): Map<Clip, Int> {
        val places = clips.places(of)
        return of.mapNotNull { clip -> places[clip.id]?.let { clip to it } }.toMap()
    }

    @SchemaMapping(typeName = "Clip", field = "spec")
    fun spec(clip: Clip): ClipSpecData = clips.spec(clip)

    @SchemaMapping(typeName = "Clip", field = "previews")
    fun previews(clip: Clip): List<ClipPreviewDto> = clips.previewDtos(clip)

    @SchemaMapping(typeName = "Clip", field = "checks")
    fun checks(clip: Clip): List<ClipCheckData> = clips.checks(clip)

    @BatchMapping(typeName = "Clip", field = "finals")
    fun finals(of: List<Clip>): Map<Clip, List<MediaFile>> = clips.finals(of)

    @BatchMapping(typeName = "Clip", field = "words")
    fun words(of: List<Clip>): Map<Clip, List<ClipWord>> = clips.words(of)

    @BatchMapping(typeName = "Clip", field = "createdBy")
    fun createdBy(of: List<Clip>): Map<Clip, String> = clips.creators(of)

    // People by their IDs, for those of several things at once
    private fun peopleOf(ids: Collection<UUID?>): Map<UUID?, Person> = people.findAllById(ids.filterNotNull().toSet()).associateBy { it.id }

    @BatchMapping(typeName = "ClipWho", field = "person")
    fun whoPeople(of: List<ClipWho>): Map<ClipWho, Person> {
        val byId = peopleOf(of.map { it.personId })
        return of.mapNotNull { who -> byId[who.personId]?.let { who to it } }.toMap()
    }

    @SchemaMapping(typeName = "CameraAnalysis", field = "angles")
    fun angles(analysis: ClipAnalysis): List<CameraAngle> = clips.anglesWithPeople(analysis)

    @SchemaMapping(typeName = "CameraAnalysis", field = "sheetUrl")
    fun sheetUrl(analysis: ClipAnalysis): String? =
        analysis.sheetPath?.let { storage.ifAvailable?.downloadUrl(it, Duration.ofHours(1))?.toString() }

    @BatchMapping(typeName = "CameraSeat", field = "person")
    fun seatPeople(of: List<Seat>): Map<Seat, Person> {
        val byId = peopleOf(of.map { it.personId?.toUuidOrNull() })
        return of.mapNotNull { seat -> byId[seat.personId?.toUuidOrNull()]?.let { seat to it } }.toMap()
    }

    @MutationMapping
    @PreAuthorize(WRITES)
    fun createClip(
        @Argument episode: String,
        @Argument media: UUID?,
        @Argument title: String?,
        @Argument spec: Map<String, Any?>,
        @Argument render: Boolean,
    ): Clip = clips.create(episode, media, title, clipSpecOf(spec), render)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun updateClip(@Argument id: UUID, @Argument title: String?, @Argument spec: Map<String, Any?>?): Clip =
        clips.update(id, title, spec?.let(::clipSpecOf))

    @MutationMapping
    @PreAuthorize(WRITES)
    fun renderClip(@Argument id: UUID, @Argument final: Boolean, @Argument formats: List<ClipFormat>?): Clip =
        clips.render(id, final, formats)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun cancelClip(@Argument id: UUID): Clip = clips.cancel(id)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun removeClip(@Argument id: UUID): UUID = checkNotNull(clips.remove(id).id)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun analyseCameras(@Argument media: UUID, @Argument again: Boolean): ClipAnalysis = clips.analyse(media, again)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun setCameraSeat(@Argument analysis: UUID, @Argument angle: String, @Argument seat: Int, @Argument person: UUID?): ClipAnalysis =
        clips.setSeat(analysis, angle, seat, person)
}
