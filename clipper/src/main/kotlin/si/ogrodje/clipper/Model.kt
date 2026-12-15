package si.ogrodje.clipper

/*
 * The activities' requests and answers, as MetaOS has them in its own copies, of the same shape (Clips.kt in MetaOS):
 * changing one is changing both. IDs are strings; times are seconds, of the source unless they say the clip's.
 */

/** Where the worker sends a file: a signed resumable upload, as the browser does (fe/src/resumable.ts): POST to [url]
 *  with [headers] and no body, which answers 201 with a `Location`, the session; then PUT the whole file there.
 *  Made by MetaOS's Storage.uploadUrl (x-goog-if-generation-match: 0, so each upload is to a new path). */
data class Upload(val url: String, val headers: Map<String, String> = emptyMap())

/** Who spoke when, in the source's seconds: the transcript's stretches */
data class SpeakerTurn(val speaker: String, val start: Double, val end: Double)

data class CameraAnalysisRequest(
    val mediaId: String,
    /** A signed GET of the source video, valid a day */
    val sourceUrl: String,
    /** Seconds */
    val duration: Double,
    /** Empty when there's no transcript with speakers */
    val turns: List<SpeakerTurn>,
    /** The contact sheet, image/jpeg */
    val sheet: Upload,
)

data class CameraAnalysisResult(val width: Int, val height: Int, val angles: List<CameraAngle>)

data class CameraAngle(
    /** "A1", "A2", ... by share, largest first */
    val id: String,
    /** Share of the video's time, 0..1 */
    val share: Double,
    /** The worker's own fingerprint of the angle (Shots.kt); MetaOS keeps it and hands it back */
    val signature: List<Double>,
    val seats: List<Seat>,
)

data class Seat(
    /** 1.. within its angle, left to right */
    val id: Int,
    /** The face's usual box, fractions of the frame */
    val x: Double, val y: Double, val w: Double, val h: Double,
    /** The transcript's speaker label matched to it */
    val speaker: String? = null,
    val confidence: Double? = null,
    /** MetaOS fills it in (the speaker's named person, or a person set by hand) */
    val personId: String? = null,
    /** Set by a person: analysing again keeps it */
    val manual: Boolean = false,
)

data class RenderRequest(
    val clipId: String,
    /** "PREVIEW" or "FINAL" */
    val quality: String,
    /** A signed GET, valid a day */
    val sourceUrl: String,
    val spec: ClipSpec,
    /** The transcript's words within the spec's pieces, source seconds, `fixes` not applied */
    val words: List<ClipWord>,
    /** The camera analysis (personId filled in), empty when there's none */
    val angles: List<CameraAngle>,
    /** For the end card */
    val episode: EpisodeInfo,
    /** One per format to render */
    val outputs: List<FormatOutput>,
)

data class ClipSpec(
    /** [[start, end], ...] source seconds, ascending, not overlapping */
    val pieces: List<List<Double>>,
    /** Remove pauses longer than this; null keeps them */
    val tight: Double? = 0.45,
    /** "CHILL" | "BOLD" */
    val style: String = "CHILL",
    /** "VERTICAL" (1080x1920) | "SQUARE" (1080x1080) */
    val formats: List<String> = listOf("VERTICAL"),
    val headline: String? = null,
    /** BOLD's */
    val sticker: Sticker? = null,
    /** A speaker label or person ID to keep on screen throughout; null: whoever speaks */
    val focus: String? = null,
    /** Who's on screen from..to (source seconds), overriding the speaker */
    val who: List<WhoSpan> = emptyList(),
    /** Spelling: a word (case-insensitive) -> how to write it */
    val fixes: Map<String, String> = emptyMap(),
    val endCard: Boolean = true,
)

/** Shown when [word] is said, else at the start */
data class Sticker(val text: String, val word: String? = null)

data class WhoSpan(val from: Double, val to: Double, val person: String? = null, val speaker: String? = null)

data class ClipWord(val start: Double, val end: Double, val text: String, val speaker: String? = null)

/** For the end card; [people]: speaker label -> name */
data class EpisodeInfo(val code: String?, val title: String, val show: String?, val people: Map<String, String> = emptyMap())

/** [grid] and [cover] for previews */
data class FormatOutput(val format: String, val video: Upload, val grid: Upload? = null, val cover: Upload? = null)

data class RenderResult(val duration: Double, val formats: List<FormatResult>)

data class FormatResult(val format: String, val width: Int, val height: Int, val size: Long, val checks: List<ClipCheck>)

/** [severity] "ISSUE" | "NOTE"; [at]: seconds in the clip */
data class ClipCheck(val kind: String, val severity: String, val at: Double?, val message: String)

/** The render's heartbeat details, at least every 10 s: MetaOS reads them (DescribeWorkflowExecution's pending
 *  activity) to show how far it is */
data class RenderProgress(val percent: Int, val stage: String)

/** What the worker won't do with what it was given (a spec, a source, a format), which trying again won't change: the
 *  activity fails with type "ClipperRefused", which Temporal doesn't retry (Activities.kt) */
class ClipperRefused(message: String) : RuntimeException(message)
