package si.ogrodje.metaos

import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * A stretch of a transcript as it's read to be corrected: its [id], its place in the transcript, which corrections
 * never change, and its [revision], which each raises, to correct it on what was read and not on what's there since.
 * Once corrected it says [edited] and what the provider [originalText] heard, and who said it ([originalSpeaker]).
 */
data class TranscriptLine(
    val id: Int,
    val speaker: String?,
    val start: Double,
    val end: Double,
    val text: String,
    val revision: Int,
    val edited: Boolean,
    val originalText: String?,
    val originalSpeaker: String?,
)

/** A correction to one stretch, made on its [revision] as it was read: its new [text], and/or the [speaker] (a label) it's moved to */
data class SegmentChange(val segment: Int, val revision: Int, val text: String? = null, val speaker: String? = null)

/** A call's corrections, by its [changeId] (what undoes them), and the stretches that changed, as they are now */
data class TranscriptChangeDto(
    val changeId: UUID?,
    val transcriptId: UUID,
    val media: String,
    val changed: Int,
    val lines: List<TranscriptLine>,
)

/** A stretch a find and replace matches: it as it is, and as it would be, with how many times it matched in it */
data class ReplacementMatch(
    val segment: Int,
    val start: Double,
    val time: String,
    val revision: Int,
    val occurrences: Int,
    val before: String,
    val after: String,
)

/** What a find and replace matched, and, unless it was a dry run, changed (changeId undoes it) */
data class TranscriptReplacementDto(
    val transcriptId: UUID,
    val media: String,
    val dryRun: Boolean,
    // The stretches it matches, and how many times in all
    val matches: Int,
    val occurrences: Int,
    // The stretches it changed: none in a dry run
    val changed: Int,
    val changeId: UUID?,
    // The first of them, up to what's listed
    val segments: List<ReplacementMatch>,
    val note: String? = null,
)

/** One correction, as the list of a transcript's has it */
data class TranscriptEditDto(
    val id: UUID,
    // The call that made it, which undo_transcript_change undoes
    val changeId: UUID,
    val segment: Int,
    val start: Double,
    val time: String,
    val revision: Int,
    val oldText: String,
    val newText: String,
    val oldSpeaker: String?,
    val newSpeaker: String?,
    val editedBy: String?,
    val at: OffsetDateTime,
    val undoneAt: OffsetDateTime?,
)

private val WHITESPACE = Regex("\\s+")

/** A stretch's text as it's kept: one line, its words apart by single spaces */
fun tidy(text: String) = text.trim().replace(WHITESPACE, " ")

/**
 * The timed words of a stretch whose text is now [text], with its timings as they were: a word that's still there keeps
 * its own, and the words that replace others, or come between them, share the time of those they replace, or the gap
 * they come in, as their letters weigh. So "justright" said from 1 to 1.4 s, now "just right", is "just" from 1 to
 * 1.2 s and "right" from 1.2 to 1.4. None without words, as the provider didn't time any. [start] and [end] are the
 * stretch's.
 */
fun retimed(words: List<TranscriptWord>, text: String, start: Double, end: Double): List<TranscriptWord> {
    if (words.isEmpty()) return emptyList()
    val tokens = text.split(WHITESPACE).filter { it.isNotEmpty() }
    val longest = Array(words.size + 1) { IntArray(tokens.size + 1) }
    for (i in words.indices.reversed()) for (j in tokens.indices.reversed()) {
        longest[i][j] = if (words[i].text == tokens[j]) longest[i + 1][j + 1] + 1 else maxOf(longest[i + 1][j], longest[i][j + 1])
    }
    val result = mutableListOf<TranscriptWord>()

    // The words from oldFrom to oldTo, now the tokens from newFrom to newTo
    fun share(oldFrom: Int, oldTo: Int, newFrom: Int, newTo: Int) {
        if (newFrom == newTo) return
        val from = if (oldFrom < oldTo) words[oldFrom].start else words.getOrNull(oldFrom - 1)?.end ?: start
        val to = maxOf(from, if (oldFrom < oldTo) words[oldTo - 1].end else words.getOrNull(oldFrom)?.start ?: end)
        val weights = tokens.subList(newFrom, newTo).map { maxOf(1, it.length) }
        val total = weights.sum()
        var before = 0
        tokens.subList(newFrom, newTo).forEachIndexed { k, token ->
            result += TranscriptWord(from + (to - from) * before / total, from + (to - from) * (before + weights[k]) / total, token)
            before += weights[k]
        }
    }

    var i = 0
    var j = 0
    var gapOld = 0
    var gapNew = 0
    while (i < words.size && j < tokens.size) {
        when {
            words[i].text == tokens[j] -> {
                share(gapOld, i, gapNew, j)
                result += words[i]
                i++
                j++
                gapOld = i
                gapNew = j
            }
            longest[i + 1][j] >= longest[i][j + 1] -> i++
            else -> j++
        }
    }
    share(gapOld, words.size, gapNew, tokens.size)
    return result
}

// How many stretches one call may correct, and how long a stretch may be; and how many matches a find and replace lists
private const val MAX_CHANGES = 500
private const val MAX_TEXT = 5000
private const val MAX_LISTED = 200

/**
 * Correcting what a transcript says, for MCP (TranscriptsMCP) and GraphQL (TranscriptsGraphQL) alike: one stretch's
 * text, or its speaker, several at once, or a find and replace across the transcript. A stretch keeps its timing, and
 * its words theirs where they're still there ([retimed]); what the provider heard stays in it, as [TranscriptSegment.original],
 * and each correction in a row of transcript_edits, with the stretch as it was, so a call's corrections can be undone
 * (V58__transcript_edits.sql), and in the episode's history, by whom and through which tool.
 *
 * A call is all or nothing, one transaction on the transcript's text, locked. A correction is made on a stretch's
 * revision as it was read, and refused if it's another since, so one isn't overwritten without its author knowing.
 * Clips take their words from the transcript each time they render, so they pick up the corrections then.
 */
@Component
class TranscriptEdits(
    private val transcripts: TranscriptsRepository,
    private val texts: TranscriptTextsRepository,
    private val edits: TranscriptEditsRepository,
    private val transcriptions: Transcriptions,
    private val jsonMapper: JsonMapper,
) {

    private fun transcript(id: UUID) = requireNotNull(transcripts.findByIdOrNull(id)) { "No transcript $id" }

    private fun line(index: Int, segment: TranscriptSegment) = TranscriptLine(
        index, segment.speaker, segment.start, segment.end, segment.text, segment.revision, segment.original != null,
        segment.original?.text, segment.original?.speaker,
    )

    /** A transcript's stretches, as they're read to be corrected: the ones [from] to [to] seconds, or those that [contain] a text, at most [limit] */
    fun lines(id: UUID, from: Double? = null, to: Double? = null, contain: String? = null, limit: Int = Int.MAX_VALUE): List<TranscriptLine> {
        val segments = transcriptions.content(transcript(id)).segments
        return segments.mapIndexed(::line)
            .filter { (from == null || it.end >= from) && (to == null || it.start <= to) }
            .filter { contain.isNullOrEmpty() || it.text.contains(contain, ignoreCase = true) }
            .take(limit)
    }

    /** The stretches of a transcript the way GraphQL has them, all */
    fun lines(transcript: Transcript): List<TranscriptLine> = transcriptions.content(transcript).segments.mapIndexed(::line)

    /** How many corrections of a transcript are in it, not undone: what transcribing the file again with replace drops */
    fun manualEdits(transcript: Transcript): Int = edits.countByTranscriptIdAndUndoneAtIsNull(checkNotNull(transcript.id))

    /** A transcript's corrections, the oldest first, with who made them, as the names of those who did say */
    fun list(id: UUID): List<TranscriptEditDto> {
        val rows = edits.findByTranscriptIdOrderByCreatedAtAscSegmentAsc(id)
        val names = transcriptions.requesters(rows.map { it.editorId to it.editor })
        return rows.map {
            TranscriptEditDto(
                checkNotNull(it.id), it.changeId, it.segment, it.segmentStart, timestamp(it.segmentStart), it.revision, it.oldText,
                it.newText, it.oldSpeaker, it.newSpeaker, it.editorId?.let(names::get) ?: it.editor, it.createdAt, it.undoneAt,
            )
        }
    }

    /** What the corrections of one call were, for the one who asks to know what it'll undo */
    fun change(changeId: UUID): List<TranscriptEditDto> {
        val rows = edits.findByChangeIdOrderBySegment(changeId)
        require(rows.isNotEmpty()) { "No change $changeId" }
        return list(rows.first().transcriptId).filter { it.changeId == changeId }
    }

    private fun speakerLabels(transcript: Transcript) =
        jsonMapper.readValue<List<TranscriptSpeaker>>(transcript.speakers).map { it.label }

    // What a stretch becomes by a correction: null where it changes nothing
    private fun corrected(
        transcript: Transcript, labels: List<String>, index: Int, segment: TranscriptSegment, text: String?, speaker: String?,
    ): TranscriptSegment? {
        val newText = text?.let(::tidy)
        require(newText == null || newText.isNotEmpty()) { "A stretch's text can't be empty (stretch $index)" }
        require(newText == null || newText.length <= MAX_TEXT) { "A stretch's text is at most $MAX_TEXT characters (stretch $index)" }
        val label = speaker?.let(::speakerLabel)
        if (label != null) {
            require(label in labels) {
                if (labels.isEmpty()) "The transcript of ${transcript.mediaName} doesn't tell its speakers apart (${transcript.provider} doesn't)"
                else "The transcript of ${transcript.mediaName} has no speaker $speaker; its speakers are " +
                    labels.joinToString(", ") { speakerTitle(it) }
            }
        }
        val textChanged = newText != null && newText != segment.text
        val speakerChanged = label != null && label != segment.speaker
        if (!textChanged && !speakerChanged) return null
        val to = newText ?: segment.text
        val by = label ?: segment.speaker
        val original = segment.original ?: TranscriptOriginal(segment.text, segment.speaker)
        return segment.copy(
            speaker = by,
            text = to,
            words = if (textChanged) retimed(segment.words, to, segment.start, segment.end) else segment.words,
            revision = segment.revision + 1,
            original = original.takeUnless { it.text == to && it.speaker == by },
        )
    }

    private class Wanted(val index: Int, val revision: Int?, val text: String?, val speaker: String?)

    // Makes the corrections in one go, under the lock the caller took: all, or an exception and none
    private fun apply(transcript: Transcript, stored: TranscriptText, wanted: List<Wanted>): TranscriptChangeDto {
        val id = checkNotNull(transcript.id)
        val content = jsonMapper.readValue<TranscriptContent>(stored.content)
        val segments = content.segments.toMutableList()
        val labels = speakerLabels(transcript)
        require(wanted.map { it.index }.distinct().size == wanted.size) { "A stretch can be corrected once in a call" }
        val changeId = UUID.randomUUID()
        val jwt = currentJwt()
        val made = mutableListOf<TranscriptEdit>()
        for (want in wanted.sortedBy { it.index }) {
            val segment = requireNotNull(segments.getOrNull(want.index)) {
                "The transcript of ${transcript.mediaName} has stretches 0 to ${segments.size - 1}, not ${want.index}"
            }
            require(want.revision == null || want.revision == segment.revision) {
                "Stretch ${want.index} of ${transcript.mediaName} (${timestamp(segment.start)}) has changed since it was read: " +
                    "it's at revision ${segment.revision}, not ${want.revision}. Read it again, and correct that"
            }
            val after = corrected(transcript, labels, want.index, segment, want.text, want.speaker) ?: continue
            segments[want.index] = after
            made += TranscriptEdit(
                changeId, id, transcript.episodeId, transcript.mediaName, want.index, segment.start, after.revision,
                segment.text, after.text, segment.speaker, after.speaker, jsonMapper.writeValueAsString(segment),
                jwt?.subject, jwt?.getClaimAsString("preferred_username"),
            )
        }
        if (made.isEmpty()) return TranscriptChangeDto(null, id, transcript.mediaName, 0, emptyList())
        edits.saveAllAndFlush(made)
        stored.content = jsonMapper.writeValueAsString(content.copy(segments = segments))
        texts.saveAndFlush(stored)
        return TranscriptChangeDto(changeId, id, transcript.mediaName, made.size, made.map { line(it.segment, segments[it.segment]) })
    }

    private fun lock(transcript: Transcript) =
        checkNotNull(texts.lockById(checkNotNull(transcript.id))) { "The transcript of ${transcript.mediaName} has no text" }

    /**
     * Corrects stretches of a transcript, each on the [SegmentChange.revision] it was read at: a stretch that's at another
     * since, or one the transcript hasn't, or a speaker it hasn't, refuses all of them, and nothing's saved. What changes
     * nothing is left as it is.
     */
    @Transactional
    fun update(id: UUID, changes: List<SegmentChange>): TranscriptChangeDto {
        require(changes.isNotEmpty()) { "Nothing to change: give at least one stretch" }
        require(changes.size <= MAX_CHANGES) { "At most $MAX_CHANGES stretches in a call" }
        require(changes.all { it.text != null || it.speaker != null }) { "Say what to change in a stretch: its text, or its speaker" }
        val transcript = transcript(id)
        return apply(transcript, lock(transcript), changes.map { Wanted(it.segment, it.revision, it.text, it.speaker) })
    }

    private fun pattern(find: String, regex: Boolean, ignoreCase: Boolean): Pattern {
        require(find.isNotEmpty()) { "Say what to find" }
        val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
        return try {
            Pattern.compile(if (regex) find else Pattern.quote(find), flags)
        } catch (e: PatternSyntaxException) {
            throw IllegalArgumentException("Not a regular expression: ${e.description}", e)
        }
    }

    /**
     * Finds [find] in what a transcript says, as it is, or as a regular expression ([replacement] then has $1 for what it
     * groups), and replaces it, in every stretch it's in, all or nothing; with [dryRun], only lists the stretches it
     * matches, as they would be. It changes the current text of each, whatever its revision.
     */
    @Transactional
    fun replace(id: UUID, find: String, replacement: String, regex: Boolean, ignoreCase: Boolean, dryRun: Boolean): TranscriptReplacementDto {
        val pattern = pattern(find, regex, ignoreCase)
        val transcript = transcript(id)
        val stored = lock(transcript)
        val rule = if (regex) replacement else Matcher.quoteReplacement(replacement)
        val matched = jsonMapper.readValue<TranscriptContent>(stored.content).segments.withIndex().mapNotNull { (index, segment) ->
            val matcher = pattern.matcher(segment.text)
            var occurrences = 0
            while (matcher.find()) occurrences++
            val after = try {
                tidy(pattern.matcher(segment.text).replaceAll(rule))
            } catch (e: RuntimeException) {
                throw IllegalArgumentException("Can't replace with $replacement: ${e.message}", e)
            }
            if (occurrences == 0 || after == segment.text) null
            else ReplacementMatch(index, segment.start, timestamp(segment.start), segment.revision, occurrences, segment.text, after)
        }
        val occurrences = matched.sumOf { it.occurrences }
        val changed = if (dryRun || matched.isEmpty()) null
        else apply(transcript, stored, matched.map { Wanted(it.segment, it.revision, it.after, null) })
        val note = when {
            matched.isEmpty() -> "Nothing matches"
            matched.size > MAX_LISTED -> "Only the first $MAX_LISTED of the ${matched.size} stretches are listed"
            else -> null
        }
        return TranscriptReplacementDto(
            checkNotNull(transcript.id), transcript.mediaName, dryRun, matched.size, occurrences, changed?.changed ?: 0,
            changed?.changeId, matched.take(MAX_LISTED), note,
        )
    }

    /**
     * Undoes a call's corrections, all or none: each stretch is put back as it was, with its words, and says it's a
     * revision later. A stretch that's been corrected again since keeps that, which is undone first. The corrections
     * stay in the history and in the transcript's list, as undone.
     */
    @Transactional
    fun undo(changeId: UUID): TranscriptChangeDto {
        val rows = edits.findByChangeIdOrderBySegment(changeId)
        require(rows.isNotEmpty()) { "No change $changeId" }
        val live = rows.filter { it.undoneAt == null }
        require(live.isNotEmpty()) { "That change was undone already" }
        val transcript = requireNotNull(transcripts.findByIdOrNull(rows.first().transcriptId)) {
            "The transcript of ${rows.first().mediaName} was removed or transcribed again since: its corrections went with it"
        }
        val stored = lock(transcript)
        val content = jsonMapper.readValue<TranscriptContent>(stored.content)
        val segments = content.segments.toMutableList()
        val latest = edits.findByTranscriptIdAndUndoneAtIsNull(checkNotNull(transcript.id)).groupBy { it.segment }
            .mapValues { (_, those) -> those.maxBy { it.revision } }
        for (edit in live) {
            require(latest[edit.segment]?.id == edit.id) {
                "Stretch ${edit.segment} (${timestamp(edit.segmentStart)}) was corrected again since; undo that change first, " +
                    "see list_transcript_edits"
            }
            val now = segments[edit.segment]
            segments[edit.segment] = jsonMapper.readValue<TranscriptSegment>(edit.oldSegment).copy(revision = now.revision + 1)
        }
        stored.content = jsonMapper.writeValueAsString(content.copy(segments = segments))
        texts.saveAndFlush(stored)
        val at = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)
        live.forEach { it.undoneAt = at }
        edits.saveAllAndFlush(live)
        return TranscriptChangeDto(changeId, checkNotNull(transcript.id), transcript.mediaName, live.size, live.map { line(it.segment, segments[it.segment]) })
    }
}
