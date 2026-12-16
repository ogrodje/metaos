package si.ogrodje.metaos

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.ChildWorkflowFailure
import io.temporal.failure.TemporalFailure
import io.temporal.spring.boot.ActivityImpl
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.workflow.Async
import io.temporal.workflow.CancellationScope
import io.temporal.workflow.ChildWorkflowOptions
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import jakarta.persistence.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.time.Duration
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.roundToInt

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

/** How many moments a run keeps, unless it's asked for another number, and at most */
const val DEFAULT_MOMENTS = 5
const val MAX_MOMENTS = 10

// The agent is asked for a few more than are kept, as some won't hold up: the best of them are kept
private const val MORE_ASKED = 2

// A moment is a clip's length, at least this many seconds; up to a clip's three minutes
private const val SHORTEST_MOMENT = 5.0
private const val MAX_NOTES_LENGTH = 2000
private const val MAX_REASON_LENGTH = 500
private const val MAX_HEADLINE = 120
private const val MAX_STICKER = 40
// Pieces of a moment less than this far apart, in seconds, are one: a cut there would only take out a breath
private const val JOINED_UNDER = 1.0

/** Where a run is: waiting for the agent's turn, getting the video and its transcript first, being read; then how it ended */
enum class ClipSuggestionStatus(val on: Boolean) {
    QUEUED(true), PREPARING(true), RUNNING(true), DONE(false), FAILED(false), CANCELLED(false);

    companion object {
        val ON = entries.filter { it.on }
    }
}

/**
 * Why an agent suggested a clip, kept with it (clips.suggestion): the run it came from, its place among that run's
 * (1 the best), why, in the episode's language, and how sure the agent was, 0 to 100, where it said
 */
data class ClipSuggestionData(val runId: UUID, val rank: Int, val reason: String, val score: Int? = null)

/**
 * One time an agent read one of an episode's videos' transcript for moments to clip (V51__clip_suggestions.sql), from
 * when it's asked for till it's done, as its workflow ([ClipSuggestionsWorkflow]) keeps it; asked by [requesterId]
 * (their Keycloak user ID, and their username then). The video is none till it's known, while the episode has none.
 */
@Entity
@Table(name = "clip_suggestion_runs")
class ClipSuggestionRun(
    @Column(name = "episode_id", nullable = false) val episodeId: UUID,
    @Column(name = "media_id") var mediaId: UUID?,
    @Column(columnDefinition = "text") var mediaName: String?,
    @Column(name = "count", nullable = false) val count: Int,
    @Column(columnDefinition = "text") val notes: String?,
    @Column(nullable = false, columnDefinition = "text") val workflowId: String,
    @Column(columnDefinition = "text") val requesterId: String?,
    @Column(columnDefinition = "text") val requester: String?,
) {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    @Column(name = "transcript_id") var transcriptId: UUID? = null

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    var status: ClipSuggestionStatus = ClipSuggestionStatus.QUEUED

    @Column(columnDefinition = "text") var model: String? = null
    var found: Int? = null
    @Column(columnDefinition = "text") var error: String? = null

    @Column(nullable = false) val createdAt: OffsetDateTime = now()
    var startedAt: OffsetDateTime? = null
    var finishedAt: OffsetDateTime? = null

    // The trigger sets it too (set_updated_at), to its transaction's time
    @Column(nullable = false) var updatedAt: OffsetDateTime = now()

    @PreUpdate
    fun touch() {
        updatedAt = now()
    }

    override fun equals(other: Any?) = this === other || (other is ClipSuggestionRun && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "ClipSuggestionRun(id=$id, mediaName=$mediaName, status=$status)"
}

interface ClipSuggestionRunsRepository : JpaRepository<ClipSuggestionRun, UUID> {
    fun findByEpisodeIdInOrderByCreatedAtDesc(episodeIds: Collection<UUID>): List<ClipSuggestionRun>
    fun findByEpisodeIdAndStatusIn(episodeId: UUID, statuses: Collection<ClipSuggestionStatus>): List<ClipSuggestionRun>

    @Query("select r from ClipSuggestionRun r where r.status in :statuses order by r.createdAt desc")
    fun findLatest(statuses: Collection<ClipSuggestionStatus>, page: Pageable): List<ClipSuggestionRun>

    @Query("select r from ClipSuggestionRun r where r.episodeId = :episodeId and r.status in :statuses order by r.createdAt desc")
    fun findLatestOf(episodeId: UUID, statuses: Collection<ClipSuggestionStatus>, page: Pageable): List<ClipSuggestionRun>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ClipSuggestionRun r where r.id = :id")
    fun lock(id: UUID): ClipSuggestionRun?

    /** Ends one that's still on, as [status], and says so; not one that's ended meanwhile */
    @Modifying
    @Transactional
    @Query(
        "update ClipSuggestionRun r set r.status = :status, r.error = :error, r.finishedAt = :at " +
            "where r.id = :id and r.status in :on"
    )
    fun endIfOn(
        id: UUID, status: ClipSuggestionStatus, error: String?, at: OffsetDateTime,
        on: Collection<ClipSuggestionStatus> = ClipSuggestionStatus.ON,
    ): Int
}

// ---- What the agent answers, and what's kept of it

/** A moment as the agent answered it, before it's checked: where it is in the video, what's to be on it, and why */
data class MomentCandidate(
    val pieces: List<ClipPiece>,
    val headline: String?,
    val style: ClipStyle,
    val sticker: String?,
    val stickerWord: String?,
    val focus: String?,
    val rank: Int,
    val score: Int?,
    val reason: String,
)

/** A moment that holds up: as it's made into a clip, and why it was picked, its rank among those kept */
data class PickedMoment(val spec: ClipSpecData, val rank: Int, val score: Int?, val reason: String)

// Seconds as the agent wrote them: a number, or a time as [h:]mm:ss
private fun seconds(value: Any?): Double? = when (value) {
    is Number -> value.toDouble()
    is String -> runCatching { parseClipTime(value) }.getOrNull()
    else -> null
}?.takeIf { it.isFinite() && it >= 0 }

private fun textOf(value: Any?): String? = (value as? String)?.replace(Regex("\\s+"), " ")?.trim()?.ifEmpty { null }

// Its pieces, each as [start, end] or {start, end}; else its start and end; none where one doesn't end after it starts
private fun piecesOf(moment: Map<*, *>): List<ClipPiece>? {
    val bounds = (moment["pieces"] as? List<*>)?.takeIf { it.isNotEmpty() }?.map { piece ->
        when (piece) {
            is List<*> -> seconds(piece.getOrNull(0)) to seconds(piece.getOrNull(1))
            is Map<*, *> -> seconds(piece["start"]) to seconds(piece["end"])
            else -> null to null
        }
    } ?: listOf(seconds(moment["start"]) to seconds(moment["end"]))
    return bounds.map { (start, end) -> if (start == null || end == null || end <= start) return null else ClipPiece(start, end) }
        .sortedBy { it.start }
}

/**
 * The moments in the agent's answer, its JSON as it parsed: {"moments": [...]}, or the list itself. Leniently, as a
 * model writes it: times as seconds or [h:]mm:ss, a style it doesn't know CHILL, its rank its place in the list where
 * it gives none; a moment without a range left out.
 */
fun momentsIn(answer: Any?): List<MomentCandidate> {
    val moments = when (answer) {
        is Map<*, *> -> answer["moments"] as? List<*> ?: answer["clips"] as? List<*> ?: emptyList<Any>()
        is List<*> -> answer
        else -> emptyList<Any>()
    }
    return moments.mapIndexedNotNull { index, item ->
        val moment = item as? Map<*, *> ?: return@mapIndexedNotNull null
        MomentCandidate(
            pieces = piecesOf(moment) ?: return@mapIndexedNotNull null,
            headline = textOf(moment["headline"]),
            style = textOf(moment["style"])?.let { style -> ClipStyle.entries.find { it.name.equals(style, ignoreCase = true) } }
                ?: ClipStyle.CHILL,
            sticker = textOf(moment["sticker"]),
            stickerWord = textOf(moment["stickerWord"] ?: moment["sticker_word"]),
            focus = textOf(moment["focus"]),
            rank = (moment["rank"] as? Number)?.toInt() ?: (index + 1),
            score = (moment["score"] as? Number)?.toDouble()?.takeIf { it.isFinite() }?.roundToInt()?.coerceIn(0, 100),
            reason = textOf(moment["reason"])?.let { shortened(it, MAX_REASON_LENGTH) }.orEmpty(),
        )
    }
}

/**
 * [pieces] cut at [words] (in order): each from the start of the first word that ends after it starts, to the end of
 * the last word that starts before it ends, as the agent reads the transcript a stretch a line, from the second it
 * starts; those that run into each other then, or are less than a second apart, one. None where no one speaks in them.
 */
fun snapToWords(pieces: List<ClipPiece>, words: List<TranscriptWord>): List<ClipPiece>? {
    val snapped = pieces.mapNotNull { piece ->
        val first = words.firstOrNull { it.end > piece.start } ?: return@mapNotNull null
        val last = words.lastOrNull { it.start < piece.end } ?: return@mapNotNull null
        if (last.end <= first.start) null else ClipPiece(first.start, last.end)
    }.sortedBy { it.start }
    val joined = mutableListOf<ClipPiece>()
    for (piece in snapped) {
        val before = joined.lastOrNull()
        if (before != null && piece.start - before.end < JOINED_UNDER) joined[joined.lastIndex] = ClipPiece(before.start, maxOf(before.end, piece.end))
        else joined += piece
    }
    return joined.ifEmpty { null }
}

/** How long two clips' pieces are both in, in seconds */
fun overlap(a: List<ClipPiece>, b: List<ClipPiece>): Double =
    a.sumOf { x -> b.sumOf { y -> maxOf(0.0, minOf(x.end, y.end) - maxOf(x.start, y.start)) } }

// Whether they're the same moment, more or less: over half the shorter one is in the other
private fun sameMoment(a: List<ClipPiece>, b: List<ClipPiece>) =
    overlap(a, b) > minOf(a.sumOf { it.end - it.start }, b.sumOf { it.end - it.start }) / 2

/** [text] cut to at most [max] characters, at a word, with an ellipsis */
fun shortened(text: String, max: Int): String =
    if (text.length <= max) text
    else text.take(max - 1).let { cut -> cut.substringBeforeLast(' ').ifBlank { cut } }.trimEnd(' ', ',', ';', ':', '-') + "…"

// A word without the punctuation around it, for telling words apart however they're written
private fun core(word: String) = word.trim { !it.isLetterOrDigit() }.lowercase()

/**
 * Who the agent said is on screen: one of [speakers], by their label (Speaker 2, or 2) or name, as the transcript has
 * them; none for anyone else, as whoever speaks is then
 */
fun focusOf(asked: String?, speakers: List<TranscriptSpeaker>): String? {
    val focus = asked?.trim()?.ifEmpty { null } ?: return null
    return speakers.find { it.label == speakerLabel(focus) }?.label
        ?: speakers.find { it.name?.equals(focus, ignoreCase = true) == true }?.label
}

/**
 * The best [count] of the agent's [moments] that hold up, best first, ranked again 1 to [count]: by the agent's rank,
 * then its score; each cut at the transcript's [words], inside the video ([duration]), from [SHORTEST_MOMENT] seconds
 * to a clip's three minutes, and not the same moment as one [taken] (the video's clips, and suggestions dismissed) nor
 * one kept before it. What's on it is made to fit: its headline cut at a word, a sticker only on a BOLD one and at a
 * word said in it, who's on screen one of the transcript's [speakers], else whoever speaks.
 */
fun pickMoments(
    moments: List<MomentCandidate>,
    words: List<TranscriptWord>,
    speakers: List<TranscriptSpeaker>,
    taken: List<List<ClipPiece>>,
    count: Int,
    duration: Double?,
): List<PickedMoment> {
    val kept = mutableListOf<PickedMoment>()
    for (moment in moments.sortedWith(compareBy<MomentCandidate> { it.rank }.thenByDescending { it.score ?: -1 })) {
        if (kept.size >= count) break
        val pieces = snapToWords(moment.pieces, words) ?: continue
        val seconds = pieces.sumOf { it.end - it.start }
        if (seconds < SHORTEST_MOMENT || seconds > MAX_CLIP_SECONDS) continue
        if (duration != null && pieces.last().end > duration + 0.5) continue
        if ((taken + kept.map { it.spec.pieces }).any { sameMoment(pieces, it) }) continue

        val said = words.filter { word -> pieces.any { (word.start + word.end) / 2 >= it.start && (word.start + word.end) / 2 < it.end } }
        val sticker = moment.sticker?.takeIf { moment.style == ClipStyle.BOLD }?.let { shortened(it, MAX_STICKER) }?.let { text ->
            val at = moment.stickerWord?.let(::core)?.let { word -> said.find { core(it.text) == word }?.text }
            ClipSticker(text, at)
        }
        val spec = ClipSpecData(
            pieces = pieces,
            style = moment.style,
            headline = moment.headline?.let { shortened(it, MAX_HEADLINE) },
            sticker = sticker,
            focus = focusOf(moment.focus, speakers),
        )
        kept += PickedMoment(spec, kept.size + 1, moment.score, moment.reason)
    }
    return kept
}

// ---- What the agent is told

/** Who the agent is, for every run: what Ogrodje is, what makes a moment, and how its headlines are written */
private val MOMENTS_SYSTEM = """
    You find moments in episodes of Ogrodje's podcasts to cut into short vertical clips for social media (Instagram,
    TikTok, YouTube Shorts, LinkedIn). Ogrodje is a Slovenian podcast about software, technology and the people who
    make them: developers, founders, researchers and engineers talking with its hosts, mostly in Slovenian, some shows
    in English. Its audience are people who build software; the clips bring them to the whole episode.

    Read the whole transcript before you choose. A good moment:
    - stands on its own: someone who hasn't heard the episode gets it without what came before it, so no "as I said",
      no "that" pointing at something earlier, no answer without its question.
    - has a turn: a setup, then a payoff (a surprising fact or number, a strong opinion argued well, a confession, a
      story told well, a joke that lands, advice people will remember), and ends right after the payoff.
    - starts a breath before its setup, at the start of a sentence, never in the middle of a thought nor inside someone
      else's sentence; ends at the end of a sentence.
    - is one thing: not a summary of the episode, not a dry explanation, not small talk, not the introduction, the
      supporters or the goodbyes.
    - is 20 to 60 seconds long, unless you're asked otherwise; never over 180.
    Prefer moments of different kinds, from different parts of the episode, and of different people where it has them.
    Never pick what a clip of the video has already, nor a moment the team turned down before.

    For each, write a headline for the top of the clip, in the episode's language, as a person on the team would write
    it, not a marketer: a hook in plain words that makes you want to hear the rest, at most 7 words (two short lines),
    in sentence case, without hashtags, emoji, a colon twist or hype words (shocking, insane, you won't believe). No
    clickbait: it says what the moment says, and any fact or number in it is what was said. Tease the situation, not a
    person, and nothing that would embarrass the guest.

    Its style is CHILL (captions under the speaker, a quiet headline) for a calm, thoughtful moment, or BOLD (big words
    and a sticker) for a punchy, funny or surprising one. A BOLD one may have a sticker: one or two words in the
    episode's language that pop up at the moment's key word (stickerWord, that word as the transcript has it).
    Its focus is who's on screen throughout, as the transcript names them (e.g. Speaker 2), where one person carries
    the moment; else none, and the clip shows whoever speaks.

    You only read: you change nothing in MetaOS. Answer with the moments you'd pick, the best first.
""".trimIndent()

/** The shape of the agent's answer, which the workflow reads */
private val MOMENTS_ANSWER = """
    {"moments": [{"start": 754.0, "end": 801.5, "headline": "...", "style": "CHILL", "sticker": null,
      "stickerWord": null, "focus": "Speaker 1", "score": 85, "reason": "..."}]}
    - start and end: where it starts and ends, in seconds from the start of the video, as the transcript's [h:mm:ss]
      times are; for a moment with a stretch cut out of it, "pieces": [[start, end], [start, end]] instead, in order.
    - score: how good a clip it makes, 0 to 100.
    - reason: why it's worth clipping, in a sentence, in the episode's language.
    - sticker, stickerWord and focus may be null.
""".trimIndent()

/** What the agent's asked to do in a run, of what's known of the episode, its video, transcript and clips */
fun momentsPrompt(
    episode: Episode,
    people: List<String>,
    file: MediaFile,
    transcript: Transcript,
    clipped: List<Clip>,
    dismissed: List<Clip>,
    asked: Int,
    notes: String?,
    spec: (Clip) -> ClipSpecData,
): String {
    val code = episode.code ?: episode.id.toString()
    fun listed(of: List<Clip>) = of.joinToString("\n") { clip ->
        "- ${spec(clip).pieces.joinToString(", ") { "${clipTime(it.start)}-${clipTime(it.end)}" }}: ${clip.title}"
    }
    return buildString {
        appendLine("Find the $asked best moments to clip in ${episode.code ?: "the episode"} \"${episode.title}\"" +
            (episode.show?.name?.let { ", of the show $it" } ?: "") + ".")
        appendLine("It's spoken in ${languageName(episode.language)}: write the headlines, stickers and reasons in ${languageName(episode.language)}.")
        if (people.isNotEmpty()) appendLine("On it: ${people.joinToString(", ")}.")
        appendLine("The video is ${file.name}" + (file.info.duration?.let { ", ${clipTime(it)} long" } ?: "") + ".")
        appendLine()
        appendLine("1. Call get_episode with code \"$code\" for what it's about.")
        appendLine("2. Call get_episode_transcript with code \"$code\", media \"${file.id}\" and provider \"${transcript.provider}\": " +
            "the transcript, a line a stretch, each from the second it starts: [h:mm:ss] Speaker: text.")
        appendLine("3. Read all of it, then answer.")
        if (clipped.isNotEmpty()) {
            appendLine()
            appendLine("The video's clips so far, which list_clips has too; don't pick these moments again:")
            appendLine(listed(clipped))
        }
        if (dismissed.isNotEmpty()) {
            appendLine()
            appendLine("Moments the team turned down before; don't pick them again:")
            appendLine(listed(dismissed))
        }
        notes?.let {
            appendLine()
            appendLine("What the team asked for, which goes before the rules above where they differ:")
            appendLine(it)
        }
    }.trim()
}

// ---- The workflow

// When the workflow first looks whether its agent has its turn
private const val FIRST_CHECK_MILLIS = 2_000L

/**
 * A run, as it was asked for: of an episode's video ([mediaId], else its full video, which it may not have yet), how
 * many moments to keep and what the person said to look for; whether their previews render then; the task queues of
 * the agent and of the video's preparation, and how often it looks at them; for whom
 */
data class SuggestOrder(
    val runId: UUID,
    val episodeId: UUID,
    val mediaId: UUID?,
    val count: Int,
    val notes: String?,
    val previews: Boolean,
    val agentsQueue: String = WORKFLOWS_QUEUE,
    val sourcesQueue: String = WORKFLOWS_QUEUE,
    val checkMillis: Long = 15_000,
    val requesterId: String?,
    val requester: String?,
)

/** What a run reads: the video, and the transcript its moments are cut by */
data class SuggestionSource(val mediaId: UUID, val transcriptId: UUID)

/** What a run kept: the suggested clips, best first */
data class SuggestionsFound(val clipIds: List<UUID>)

/**
 * Finding moments to clip in one of an episode's videos (ClipSuggestions.suggest): where the episode has no full video
 * or the video no transcript with its words, they're got first ([ClipSourceWorkflow], a child, PREPARING); then an
 * agent ([AgentWorkflow], a child, at its turn among the agents) reads the transcript with MetaOS's tools that only
 * read, and answers with moments, which MetaOS checks, cuts at the transcript's words and keeps the best of, as
 * suggested clips, whose previews then render, each at its turn at the clipper. One a video at a time, or an episode
 * while it has none ([workflowId]). Cancelled, it stops the agent, or the preparation it started.
 */
@WorkflowInterface
interface ClipSuggestionsWorkflow {
    @WorkflowMethod
    fun suggest(order: SuggestOrder): SuggestionsFound

    companion object {
        fun workflowId(mediaOrEpisode: UUID) = "clip-suggest-$mediaOrEpisode"
        fun agentId(runId: UUID) = "clip-suggest-agent-$runId"
    }
}

@ActivityInterface
interface ClipSuggestionActivities {
    /** The run's row says it's [status], and, failed, why */
    fun markRun(runId: UUID, status: ClipSuggestionStatus, error: String?)

    /**
     * The video and transcript the run reads, once the episode has both, which the row then says; none while it hasn't,
     * and the row then says it's PREPARING
     */
    fun source(order: SuggestOrder): SuggestionSource?

    /** Whether the episode's video is still being got and transcribed, by a preparation someone else started */
    fun preparing(episodeId: UUID): Boolean

    /** What the agent's asked: the moments' rules, and the episode, video, transcript and clips it's about */
    fun task(order: SuggestOrder, source: SuggestionSource): AgentTask

    /** Whether the agent has its turn now, and the row then says it's RUNNING */
    fun agentStarted(runId: UUID, agentWorkflowId: String): Boolean

    /** The agent's moments, checked and the best kept, as suggested clips; the row says it's DONE; their previews asked for */
    fun save(order: SuggestOrder, source: SuggestionSource, answer: AgentAnswer): SuggestionsFound
}

// What trying again won't change: a request that's wrong, e.g. its episode or video removed
private val SUGGESTING_FINAL = arrayOf(IllegalArgumentException::class.java.name)

private val SUGGESTING: ActivityOptions = ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofMinutes(2))
    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).setDoNotRetry(*SUGGESTING_FINAL).build())
    .build()

// Only now and then, and it's no matter when it can't say
private val GLANCE: ActivityOptions = ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofSeconds(30))
    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
    .build()

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class ClipSuggestionsWorkflowImpl : ClipSuggestionsWorkflow {

    private val quick = Workflow.newActivityStub(ClipSuggestionActivities::class.java, SUGGESTING)
    private val glance = Workflow.newActivityStub(ClipSuggestionActivities::class.java, GLANCE)

    override fun suggest(order: SuggestOrder): SuggestionsFound {
        try {
            val source = quick.source(order) ?: prepare(order)
            val task = quick.task(order, source)
            val agentId = ClipSuggestionsWorkflow.agentId(order.runId)
            val agent = Workflow.newChildWorkflowStub(
                AgentWorkflow::class.java,
                ChildWorkflowOptions.newBuilder().setWorkflowId(agentId).setTaskQueue(order.agentsQueue).build(),
            )
            val answer = Async.function(agent::run, task)
            // The row says RUNNING once the agent has its turn, which it waits for among the agents: looked at soon,
            // as a turn nobody else holds is given at once, then every check; after that, the answer is waited for with
            // no timer. Its checks' timers are never cancelled (awaitWithin), as Temporal's test server refuses to
            // cancel one that fired meanwhile
            var started = false
            var wait = minOf(order.checkMillis, FIRST_CHECK_MILLIS)
            while (!started && !awaitWithin(Duration.ofMillis(wait)) { answer.isCompleted }) {
                wait = order.checkMillis
                started = try {
                    glance.agentStarted(order.runId, agentId)
                } catch (_: ActivityFailure) {
                    false
                }
            }
            return quick.save(order, source, answer.get())
        } catch (failed: TemporalFailure) {
            // Cancelled (also as the agent or the preparation, which are cancelled with it), or failed; either way the
            // row says so
            val cancelled = CancellationScope.current().isCancelRequested
            Workflow.newDetachedCancellationScope {
                if (cancelled) quick.markRun(order.runId, ClipSuggestionStatus.CANCELLED, null)
                else quick.markRun(order.runId, ClipSuggestionStatus.FAILED, whyItFailed(failed))
            }.run()
            throw failed
        }
    }

    // What went wrong, as the activity, the agent or the preparation said it, without Temporal's wrapping
    private fun whyItFailed(failure: Throwable): String {
        var cause: Throwable? = failure
        while (cause is ActivityFailure || cause is ChildWorkflowFailure) cause = cause.cause
        return ((cause as? ApplicationFailure)?.originalMessage ?: cause?.message ?: failure.message ?: "It failed").take(2000)
    }

    // The episode's video and its transcript, got first: by a preparation of its own, or, where one's on already (e.g.
    // someone else's), once that's done
    private fun prepare(order: SuggestOrder): SuggestionSource {
        val sources = Workflow.newChildWorkflowStub(
            ClipSourceWorkflow::class.java,
            ChildWorkflowOptions.newBuilder()
                .setWorkflowId(ClipSourceWorkflow.workflowId(order.episodeId))
                .setTaskQueue(order.sourcesQueue)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .build(),
        )
        val request = ClipSourceRequest(
            episodeId = order.episodeId.toString(),
            mediaId = order.mediaId?.toString(),
            requesterId = order.requesterId,
            requester = order.requester,
        )
        val mediaId = try {
            UUID.fromString(sources.prepare(request).mediaId)
        } catch (failure: ChildWorkflowFailure) {
            if (failure.cause !is WorkflowExecutionAlreadyStarted) throw failure
            while (quick.preparing(order.episodeId)) Workflow.sleep(Duration.ofMillis(maxOf(order.checkMillis, 60_000)))
            order.mediaId
        }
        return quick.source(order.copy(mediaId = mediaId)) ?: throw ApplicationFailure.newNonRetryableFailure(
            "The episode still has no video with a transcript of its words, which its preparation was to get", "NotPrepared",
        )
    }
}

/** The run's work in MetaOS: its row, what's read, and the suggested clips, as whoever asked for it (Audit.kt) */
@Component
@ActivityImpl(taskQueues = [WORKFLOWS_QUEUE])
class ClipSuggestionActivitiesImpl(
    private val suggestions: ClipSuggestions,
    private val runs: ClipSuggestionRunsRepository,
    private val client: ObjectProvider<WorkflowClient>,
    transactionManager: PlatformTransactionManager,
) : ClipSuggestionActivities {

    private val transaction = TransactionTemplate(transactionManager)

    private fun <T> asRequester(order: SuggestOrder, block: () -> T): T? =
        actingFor(Actor(order.requesterId, order.requester)) { transaction.execute { block() } }

    private fun <T> changing(runId: UUID, block: (ClipSuggestionRun) -> T): T? {
        val run = runs.findByIdOrNull(runId) ?: return null
        return actingFor(Actor(run.requesterId, run.requester)) { transaction.execute { runs.lock(runId)?.let(block) } }
    }

    override fun markRun(runId: UUID, status: ClipSuggestionStatus, error: String?) {
        changing(runId) { run ->
            if (!run.status.on) return@changing
            run.status = status
            run.error = error
            if (!status.on) run.finishedAt = now()
            runs.saveAndFlush(run)
        }
    }

    override fun source(order: SuggestOrder): SuggestionSource? = asRequester(order) { suggestions.source(order) }

    override fun preparing(episodeId: UUID): Boolean {
        val workflow = client.getObject().newUntypedWorkflowStub(ClipSourceWorkflow.workflowId(episodeId))
        return try {
            workflow.describe().status == WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        } catch (_: WorkflowNotFoundException) {
            false
        }
    }

    override fun task(order: SuggestOrder, source: SuggestionSource): AgentTask = suggestions.task(order, source)

    override fun agentStarted(runId: UUID, agentWorkflowId: String): Boolean {
        val slots = client.getObject().newWorkflowStub(SlotsWorkflow::class.java, SlotsWorkflow.workflowId(AGENTS_SLOTS)).state()
        if (agentWorkflowId !in slots.holders) return false
        changing(runId) { run ->
            if (run.status != ClipSuggestionStatus.QUEUED) return@changing
            run.status = ClipSuggestionStatus.RUNNING
            run.startedAt = now()
            runs.saveAndFlush(run)
        }
        return true
    }

    override fun save(order: SuggestOrder, source: SuggestionSource, answer: AgentAnswer): SuggestionsFound =
        SuggestionsFound(asRequester(order) { suggestions.save(order, source, answer).mapNotNull { it.id } }.orEmpty())
}

// ---- The rules

/** A run as MCP shows it: its episode, video, how far it is (with its place in line, while it waits), what it found */
data class ClipSuggestionRunDto(
    val id: UUID,
    val episode: String?,
    val episodeId: UUID,
    val media: String?,
    val mediaId: UUID?,
    val transcriptId: UUID?,
    val status: ClipSuggestionStatus,
    val queued: Int?,
    val count: Int,
    val notes: String?,
    val model: String?,
    val found: Int?,
    val error: String?,
    val requestedBy: String?,
    val createdAt: OffsetDateTime,
    val startedAt: OffsetDateTime?,
    val finishedAt: OffsetDateTime?,
    val note: String? = null,
)

/**
 * Finding moments to clip, for MCP (ClipsMCP) and GraphQL (ClipsGraphQL) alike: asking an agent to read one of an
 * episode's videos' transcript for them, in its workflow ([ClipSuggestionsWorkflow]), and its row in
 * clip_suggestion_runs; listing and cancelling runs. What they find are clips (Clips.kt), suggested until a person
 * accepts them (Clips.accept) or dismisses them (Clips.remove). The team's only; it needs MetaOS's agents
 * (OPENROUTER_API_KEY) and Temporal (TEMPORAL_ADDRESS).
 */
@Component
class ClipSuggestions(
    private val client: ObjectProvider<WorkflowClient>,
    private val clips: Clips,
    private val runs: ClipSuggestionRunsRepository,
    private val episodes: EpisodesRepository,
    private val episodePeople: EpisodePeopleRepository,
    private val media: MediaFilesRepository,
    private val transcripts: TranscriptsRepository,
    private val transcriptions: Transcriptions,
    private val jsonMapper: JsonMapper,
    @Value("\${spring.ai.openai.api-key:none}") agentsKey: String,
    @Value("\${spring.security.oauth2.client.registration.metaos-agents.client-secret:}") agentsSecret: String,
    @Value("\${metaos.clips.suggest.previews:true}") private val previews: Boolean,
    @Value("\${metaos.clips.suggest.agents-queue:$WORKFLOWS_QUEUE}") private val agentsQueue: String,
    @Value("\${metaos.clips.suggest.sources-queue:$WORKFLOWS_QUEUE}") private val sourcesQueue: String,
    @Value("\${metaos.clips.suggest.check-every:15s}") private val checkEvery: Duration,
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    /** Whether MetaOS's agents are on: OpenRouter's key is set */
    val agentsOn = agentsKey.isNotBlank() && agentsKey != "none"

    /** Whether they can sign in to MetaOS's tools, as metaos-agents: without its secret Keycloak refuses them */
    private val agentsSignIn = agentsSecret.isNotBlank()

    fun find(id: UUID): ClipSuggestionRun = requireNotNull(runs.findByIdOrNull(id)) { "No run $id that finds moments" }

    /**
     * Asks an agent for [count] moments (by default [DEFAULT_MOMENTS]) to clip in the episode's video ([mediaId], else
     * its full video), with what to look for ([notes]); the episode's video and its transcript are got first where it
     * has neither. Answers at once, with the run, which its workflow takes from there.
     */
    fun suggest(ref: String, mediaId: UUID?, count: Int?, notes: String?): ClipSuggestionRun {
        check(agentsOn) { "MetaOS's agents are off (OPENROUTER_API_KEY), so they can't find moments to clip; make clips by hand meanwhile" }
        check(agentsSignIn) {
            "MetaOS's agents can't sign in to its tools (METAOS_AGENTS_CLIENT_SECRET), so they can't find moments to clip; " +
                "make clips by hand meanwhile"
        }
        val workflows = checkNotNull(client.ifAvailable) { "MetaOS runs no workflows (TEMPORAL_ADDRESS), so it can't find moments to clip" }
        val episode = clips.findEpisode(ref)
        val episodeId = checkNotNull(episode.id)
        val keep = count ?: DEFAULT_MOMENTS
        require(keep in 1..MAX_MOMENTS) { "A run finds 1 to $MAX_MOMENTS moments" }
        val asked = notes?.trim()?.ifEmpty { null }?.also {
            require(it.length <= MAX_NOTES_LENGTH) { "What to look for can be at most $MAX_NOTES_LENGTH characters long" }
        }
        val file = clips.videoOf(episode, mediaId)
        val key = file?.id ?: episodeId

        // One a video at a time, and an episode's while it has none; one whose workflow ended without saying as failed
        runs.findByEpisodeIdAndStatusIn(episodeId, ClipSuggestionStatus.ON).filterNot(::settled).find {
            it.mediaId == null || file == null || it.mediaId == key
        }?.let { on -> throw IllegalArgumentException("Moments are being found in ${on.mediaName ?: episode.code ?: episode.title} already (run ${on.id}); cancel it, or wait for it") }

        val jwt = currentJwt()
        val run = try {
            runs.saveAndFlush(
                ClipSuggestionRun(
                    episodeId, file?.id, file?.name, keep, asked, ClipSuggestionsWorkflow.workflowId(key),
                    jwt?.subject, jwt?.getClaimAsString("preferred_username"),
                )
            )
        } catch (e: DataIntegrityViolationException) {
            throw IllegalArgumentException("Moments are being found in ${file?.name ?: episode.code ?: episode.title} already", e)
        }
        val order = SuggestOrder(
            runId = checkNotNull(run.id),
            episodeId = episodeId,
            mediaId = file?.id,
            count = keep,
            notes = asked,
            previews = previews,
            agentsQueue = agentsQueue,
            sourcesQueue = sourcesQueue,
            checkMillis = checkEvery.toMillis(),
            requesterId = run.requesterId,
            requester = run.requester,
        )
        val workflow = workflows.newWorkflowStub(
            ClipSuggestionsWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(run.workflowId)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
                .build(),
        )
        try {
            WorkflowClient.start(workflow::suggest, order)
        } catch (e: WorkflowExecutionAlreadyStarted) {
            runs.endIfOn(order.runId, ClipSuggestionStatus.FAILED, "Moments were being found in it already", now())
            throw IllegalArgumentException("Moments are being found in ${file?.name ?: episode.code ?: episode.title} already")
        } catch (e: RuntimeException) {
            runs.endIfOn(order.runId, ClipSuggestionStatus.FAILED, "Its workflow didn't start: ${e.message}", now())
            throw e
        }
        return run
    }

    /** Stops a run that's on: its workflow, and with it the agent, or the preparation it started */
    fun cancel(id: UUID): ClipSuggestionRun {
        val run = find(id)
        require(run.status.on) { "Finding moments in ${run.mediaName ?: "the episode"} is ${run.status.name.lowercase()} already" }
        val workflow = client.ifAvailable?.newUntypedWorkflowStub(run.workflowId)
        val cancelling = workflow != null && !ended(run) && try {
            workflow.cancel()
            true
        } catch (e: WorkflowNotFoundException) {
            false
        }
        if (!cancelling) runs.endIfOn(id, ClipSuggestionStatus.CANCELLED, null, now())
        return find(id)
    }

    /** Runs, the latest first: those in [statuses], of [episode] where it's given, at most [limit]; settled as Clips' are */
    fun list(statuses: Collection<ClipSuggestionStatus>, episode: UUID?, limit: Int): List<ClipSuggestionRun> {
        fun find(): List<ClipSuggestionRun> {
            val page = PageRequest.of(0, limit.coerceIn(1, 500))
            return if (episode != null) runs.findLatestOf(episode, statuses, page) else runs.findLatest(statuses, page)
        }
        val found = find()
        return if (found.filter { it.status.on }.count(::settled) > 0) find() else found
    }

    /** A run by its ID, as it is now */
    fun get(id: UUID): ClipSuggestionRun {
        val run = find(id)
        return if (run.status.on && settled(run)) find(id) else run
    }

    /** Several episodes' runs, in one query, the latest first */
    fun of(episodes: Collection<Episode>): Map<Episode, List<ClipSuggestionRun>> {
        val byEpisode = runs.findByEpisodeIdInOrderByCreatedAtDesc(episodes.mapNotNull { it.id }).groupBy { it.episodeId }
        return episodes.associateWith { byEpisode[it.id].orEmpty() }
    }

    // Whether its workflow's run that was asked for ended: as Clips tells a render's
    private fun ended(run: ClipSuggestionRun): Boolean {
        val workflows = client.ifAvailable ?: return false
        val described = try {
            workflows.newUntypedWorkflowStub(run.workflowId).describe()
        } catch (e: WorkflowNotFoundException) {
            null
        }
        val ours = described != null && !described.startTime.isBefore(run.createdAt.toInstant().minusSeconds(5))
        return if (ours) described.status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        else run.createdAt.isBefore(now().minusMinutes(1))
    }

    // One that's on whose workflow ended without saying how it went, e.g. terminated, as failed; whether it was
    private fun settled(run: ClipSuggestionRun): Boolean = run.status.on && ended(run) &&
        runs.endIfOn(checkNotNull(run.id), ClipSuggestionStatus.FAILED, "Its workflow ended without saying how it went", now()) > 0

    /** Their places in line among the agents, 1 next, of those QUEUED whose agent waits for its turn (Slots.kt) */
    fun places(of: Collection<ClipSuggestionRun>): Map<UUID, Int> {
        val queued = of.filter { it.status == ClipSuggestionStatus.QUEUED }
        if (queued.isEmpty()) return emptyMap()
        val workflows = client.ifAvailable ?: return emptyMap()
        val slots = runCatching {
            workflows.newWorkflowStub(SlotsWorkflow::class.java, SlotsWorkflow.workflowId(AGENTS_SLOTS)).state()
        }.getOrNull() ?: return emptyMap()
        return queued.mapNotNull { run ->
            val id = checkNotNull(run.id)
            slots.waiting.indexOf(ClipSuggestionsWorkflow.agentId(id)).takeIf { it >= 0 }?.let { id to it + 1 }
        }.toMap()
    }

    /** Who asked for each: their person's name, or else their username */
    fun requesters(of: Collection<ClipSuggestionRun>): Map<UUID, String> {
        val names = transcriptions.requesters(of.map { it.requesterId to it.requester })
        return of.mapNotNull { run -> (run.requesterId?.let { names[it] } ?: run.requester)?.let { checkNotNull(run.id) to it } }.toMap()
    }

    fun dtos(of: List<ClipSuggestionRun>, note: String? = null): List<ClipSuggestionRunDto> {
        val codes = episodes.findAllById(of.map { it.episodeId }.toSet()).associate { it.id to (it.code ?: it.title) }
        val places = places(of)
        val names = requesters(of)
        return of.map { run ->
            val id = checkNotNull(run.id)
            ClipSuggestionRunDto(
                id, codes[run.episodeId], run.episodeId, run.mediaName, run.mediaId, run.transcriptId, run.status, places[id],
                run.count, run.notes, run.model, run.found, run.error, names[id], run.createdAt, run.startedAt, run.finishedAt, note,
            )
        }
    }

    // ---- For the workflow

    /**
     * The video and transcript [order] reads, once there are both: the video asked for, else the episode's full video,
     * and its transcript with its words that tells speakers apart first; which the row then says. None while the
     * episode has no full video, or it no such transcript, and the row then says it's PREPARING.
     */
    fun source(order: SuggestOrder): SuggestionSource? {
        val run = requireNotNull(runs.lock(order.runId)) { "The run ${order.runId} is gone" }
        val episode = requireNotNull(episodes.findByIdOrNull(order.episodeId)) { "The episode was deleted" }
        val file = clips.videoOf(episode, order.mediaId)
        val transcript = file?.id?.let(clips::sourceTranscript)
        if (file == null || transcript == null) {
            if (run.status.on) run.status = ClipSuggestionStatus.PREPARING
            if (file != null) {
                run.mediaId = file.id
                run.mediaName = file.name
            }
            runs.saveAndFlush(run)
            return null
        }
        run.mediaId = file.id
        run.mediaName = file.name
        run.transcriptId = transcript.id
        if (run.status == ClipSuggestionStatus.PREPARING) run.status = ClipSuggestionStatus.QUEUED
        runs.saveAndFlush(run)
        return SuggestionSource(checkNotNull(file.id), checkNotNull(transcript.id))
    }

    /** What the agent is asked to do in [order]'s run: read [source]'s transcript, with tools that only read */
    @Transactional(readOnly = true)
    fun task(order: SuggestOrder, source: SuggestionSource): AgentTask {
        val episode = requireNotNull(episodes.findByIdOrNull(order.episodeId)) { "The episode was deleted" }
        val file = requireNotNull(media.findByIdOrNull(source.mediaId)) { "The video was removed" }
        val transcript = requireNotNull(transcripts.findByIdOrNull(source.transcriptId)) { "The transcript was removed" }
        val people = episodePeople.findByEpisodeWithPerson(episode).filter { it.role != Role.CANDIDATE }
            .map { "${it.person.name} (${it.role.name.lowercase().replace('_', '-')})" }.distinct()
        val (clipped, dismissed) = clips.taken(source.mediaId).partition { it.deletedAt == null }
        return AgentTask(
            system = MOMENTS_SYSTEM,
            prompt = momentsPrompt(episode, people, file, transcript, clipped, dismissed, order.count + MORE_ASKED, order.notes, clips::spec),
            tools = MOMENTS_TOOLS,
            answer = MOMENTS_ANSWER,
        )
    }

    /**
     * The agent's [answer] to [order]'s run, as suggested clips of [source]: the best of its moments that hold up
     * ([pickMoments]), each with why; and the run DONE, with how many it kept and the model. Their previews are asked
     * for with the run's. None for a run that ended meanwhile, e.g. cancelled.
     */
    fun save(order: SuggestOrder, source: SuggestionSource, answer: AgentAnswer): List<Clip> {
        val run = requireNotNull(runs.lock(order.runId)) { "The run ${order.runId} is gone" }
        if (!run.status.on) return emptyList()
        val episode = requireNotNull(episodes.findByIdOrNull(order.episodeId)) { "The episode was deleted" }
        val file = requireNotNull(media.findByIdOrNull(source.mediaId)) { "The video was removed" }
        val transcript = requireNotNull(transcripts.findByIdOrNull(source.transcriptId)) { "The transcript was removed" }
        val words = transcriptions.content(transcript).segments.flatMap { it.words }.sortedBy { it.start }
        val moments = momentsIn(runCatching { jsonMapper.readValue<Any>(answer.text) }.getOrNull())
        val picked = pickMoments(
            moments, words, transcriptions.speakers(transcript), clips.taken(source.mediaId).map { clips.spec(it).pieces },
            order.count, file.info.duration,
        )
        logger.info("The agent found {} moments in {}, of which {} hold up", moments.size, file.name, picked.size)
        val saved = clips.suggest(
            episode, file, transcript,
            picked.map { it.spec to ClipSuggestionData(order.runId, it.rank, it.reason, it.score) },
            Actor(order.requesterId, order.requester), order.previews,
        )
        run.status = ClipSuggestionStatus.DONE
        run.found = saved.size
        run.model = answer.model
        run.finishedAt = now()
        run.startedAt = run.startedAt ?: run.finishedAt
        runs.saveAndFlush(run)
        return saved
    }

    private companion object {
        // What the agent may use: MetaOS's tools that only read the episode, its transcript and its clips
        val MOMENTS_TOOLS = listOf("get_episode", "get_episode_transcript", "list_clips")
    }
}
