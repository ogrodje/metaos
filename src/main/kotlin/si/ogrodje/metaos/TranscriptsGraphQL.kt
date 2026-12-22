package si.ogrodje.metaos

import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Controller
import java.util.UUID

// Transcriptions and transcripts over GraphQL, for MetaOS's pages, as TranscriptsMCP has them over MCP (Transcriptions.kt).
// They're the team's: an episode's transcripts are empty for anyone else. Lists may ask for their episodes, transcripts,
// who asked for them and their places in line, so those are batched.
@Controller
class TranscriptsGraphQL(
    private val transcriptions: Transcriptions,
    private val transcripts: TranscriptsRepository,
    private val episodes: EpisodesRepository,
    private val people: PeopleRepository,
    private val edits: TranscriptEdits,
) {

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun transcriptions(
        @Argument statuses: List<TranscriptionStatus>?,
        @Argument provider: String?,
        @Argument limit: Int,
    ): List<Transcription> = transcriptions.list(statuses ?: TranscriptionStatus.entries, provider, null, limit.coerceIn(1, 500))

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun transcription(@Argument id: UUID): Transcription? =
        try {
            transcriptions.get(id)
        } catch (_: IllegalArgumentException) {
            null
        }

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun transcript(@Argument id: UUID): Transcript? = transcripts.findByIdOrNull(id)

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun transcriptEdits(@Argument transcript: UUID): List<TranscriptEditDto> = edits.list(transcript)

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun speechProviders(): List<SpeechProviderDto> = transcriptions.providerList()

    @BatchMapping(typeName = "Episode", field = "transcripts")
    fun episodeTranscripts(of: List<Episode>): Map<Episode, List<Transcript>> {
        val byEpisode = if (signedIn()) transcripts.findByEpisodeIdInOrderByCreatedAtDesc(of.mapNotNull { it.id }).groupBy { it.episodeId }
        else emptyMap()
        return of.associateWith { byEpisode[it.id].orEmpty() }
    }

    private fun episodesOf(ids: Collection<UUID>) = episodes.findAllById(ids.toSet()).associateBy { it.id }

    @BatchMapping(typeName = "Transcription", field = "episode")
    fun transcriptionEpisodes(of: List<Transcription>): Map<Transcription, Episode> {
        val byId = episodesOf(of.map { it.episodeId })
        return of.mapNotNull { job -> byId[job.episodeId]?.let { job to it } }.toMap()
    }

    @BatchMapping(typeName = "Transcript", field = "episode")
    fun transcriptEpisodes(of: List<Transcript>): Map<Transcript, Episode> {
        val byId = episodesOf(of.map { it.episodeId })
        return of.mapNotNull { transcript -> byId[transcript.episodeId]?.let { transcript to it } }.toMap()
    }

    @BatchMapping(typeName = "Transcription", field = "queued")
    fun queued(of: List<Transcription>): Map<Transcription, Int> {
        val places = transcriptions.places(of)
        return of.mapNotNull { job -> places[job.id]?.let { job to it } }.toMap()
    }

    @BatchMapping(typeName = "Transcription", field = "transcript")
    fun made(of: List<Transcription>): Map<Transcription, Transcript> {
        val byId = transcripts.findAllById(of.mapNotNull { it.transcriptId }.toSet()).associateBy { it.id }
        return of.mapNotNull { job -> byId[job.transcriptId]?.let { job to it } }.toMap()
    }

    @BatchMapping(typeName = "Transcription", field = "requestedBy")
    fun transcriptionRequesters(of: List<Transcription>): Map<Transcription, String> {
        val names = transcriptions.requesters(of.map { it.requesterId to it.requester })
        return of.mapNotNull { job -> (job.requesterId?.let { names[it] } ?: job.requester)?.let { job to it } }.toMap()
    }

    @BatchMapping(typeName = "Transcript", field = "requestedBy")
    fun transcriptRequesters(of: List<Transcript>): Map<Transcript, String> {
        val names = transcriptions.requesters(of.map { it.requesterId to it.requester })
        return of.mapNotNull { transcript -> (transcript.requesterId?.let { names[it] } ?: transcript.requester)?.let { transcript to it } }.toMap()
    }

    @SchemaMapping(typeName = "Transcript")
    fun speakers(transcript: Transcript): List<TranscriptSpeaker> = transcriptions.speakers(transcript)

    // Its speakers' people, for all of a list's transcripts at once
    @BatchMapping(typeName = "TranscriptSpeaker", field = "person")
    fun speakerPeople(of: List<TranscriptSpeaker>): Map<TranscriptSpeaker, Person> {
        val byId = people.findAllById(of.mapNotNull { it.personId }.toSet()).associateBy { it.id }
        return of.mapNotNull { speaker -> speaker.personId?.let { byId[it] }?.let { speaker to it } }.toMap()
    }

    // From the database, one transcript at a time: a page asks for what one says when it shows it
    @SchemaMapping(typeName = "Transcript")
    fun lines(transcript: Transcript): List<TranscriptLine> = edits.lines(transcript)

    // While it's on: the corrections of the transcript it'll replace, which it drops
    @SchemaMapping(typeName = "Transcription")
    fun replacedEdits(job: Transcription): Int =
        if (!job.status.on) 0 else transcripts.findSpoken(job.mediaId, job.provider)?.let(edits::manualEdits) ?: 0

    @MutationMapping
    @PreAuthorize(WRITES)
    fun transcribeEpisode(
        @Argument ref: String,
        @Argument media: UUID?,
        @Argument provider: String?,
        @Argument language: String?,
        @Argument batch: Boolean,
        @Argument replace: Boolean,
    ): Transcription = transcriptions.start(ref, media, provider, language, batch, replace)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun cancelTranscription(@Argument id: UUID): Transcription = transcriptions.cancel(id)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun nameTranscriptSpeaker(
        @Argument id: UUID,
        @Argument label: String,
        @Argument person: UUID?,
        @Argument name: String?,
    ): Transcript = transcriptions.nameSpeaker(id, label, person, name)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun removeTranscript(@Argument id: UUID): UUID = checkNotNull(transcriptions.removeTranscript(id).id)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun updateTranscriptSegments(@Argument transcript: UUID, @Argument changes: List<SegmentChange>): TranscriptChangeDto =
        edits.update(transcript, changes)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun replaceInTranscript(
        @Argument transcript: UUID,
        @Argument find: String,
        @Argument replacement: String,
        @Argument regex: Boolean,
        @Argument ignoreCase: Boolean,
        @Argument dryRun: Boolean,
    ): TranscriptReplacementDto = edits.replace(transcript, find, replacement, regex, ignoreCase, dryRun)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun undoTranscriptChange(@Argument change: UUID): TranscriptChangeDto = edits.undo(change)
}
