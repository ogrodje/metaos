package si.ogrodje.metaos

/*
 * Which of the channel's videos each video file in Google's export is (YouTubeExports.kt). Google doesn't document how
 * its archive names them: Takeout's, which it's likely to be like, names a video's file after its title, as a file name
 * may have it (some characters left out or replaced, a long one cut short, the same name again as "Title(1).mp4"), and
 * lists each video's ID and title in a CSV of metadata. So a file is matched by what it says of itself, its name and
 * size, against what's known of the videos: the export's metadata, the videos MetaOS knows on the channel, and what
 * YouTube has of each one's original upload (videos.list's fileDetails, the owner's: its file's name and size, which an
 * export in the original format has too). Never by a guess: a file that more than one video could be, or that two ways
 * say is two videos, isn't matched, and isn't offered as any episode's.
 */

/** A video file in an export: its place in the list given (to tell two apart), its path in its part, and its size */
data class ExportFile(val index: Int, val name: String, val size: Long)

/** A video as the export's metadata lists it, or as MetaOS knows it on the channel: its ID and title */
data class ExportedVideo(val videoId: String, val title: String?)

/** What YouTube says was uploaded as a video: its original file's name and size */
data class OriginalUpload(val videoId: String, val fileName: String?, val fileSize: Long?)

/** How a file is known to be a video, the surest first */
enum class ExportMatchedBy {
    // Its name has the video's ID
    ID,
    // Its size is the video's original upload's, to the byte
    FILE_SIZE,
    // Its name is the video's title, or the start of a long one
    TITLE,
    // Its name is the video's original upload's
    FILE_NAME,
}

/** A file, and the video it is and how that's known; or why it isn't known to be any */
data class ExportMatch(val file: ExportFile, val videoId: String?, val by: ExportMatchedBy?, val why: String?)

// A video's ID, as a word of its own in a name
private val VIDEO_ID_IN_NAME = Regex("(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{11}(?![A-Za-z0-9_-])")

// What's added to a name a folder has already: Title(1).mp4, Title (2).mp4
private val COPY_SUFFIX = Regex("""\s*\(\d+\)$""")

// A name cut short is taken for a title's start only when it's this long, as a short one starts too many
private const val MIN_TITLE_START = 24

/** A name or a title as they're compared: its words, folded, so "S05E08: Vres/Gams?" is "s05e08 vres gams", as a file's name may have it */
fun exportTitle(text: String): String = searchWords(text).joinToString(" ")

/** A path's file name, without its folders and extension */
fun exportBaseName(path: String): String = path.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')

/**
 * Which video each of [files] is: by a video's ID in its name; by its size, which is its original upload's to the byte
 * ([uploads]); by its name, which is a video's title ([videos], the export's metadata and the channel's, each video's
 * titles counting), or the start of a long one; or by its name, which is its original upload's. Each way counts only
 * when it points to one video, and to a file no other file could be as well (two files as big, or named the same); a
 * file the ways disagree on isn't matched. A video may be more than one file, e.g. as uploaded and as an MP4.
 */
fun matchExport(files: List<ExportFile>, videos: List<ExportedVideo>, uploads: List<OriginalUpload>): List<ExportMatch> {
    val ids = (videos.map { it.videoId } + uploads.map { it.videoId }).toSet()
    val titled: Map<String, Set<String>> = videos.mapNotNull { video -> video.title?.let(::exportTitle)?.ifEmpty { null }?.let { it to video.videoId } }
        .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    val sized: Map<Long, Set<String>> = uploads.mapNotNull { upload -> upload.fileSize?.let { it to upload.videoId } }
        .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    val uploadNamed: Map<String, Set<String>> = uploads.mapNotNull { upload -> upload.fileName?.let { exportTitle(exportBaseName(it)) }?.ifEmpty { null }?.let { it to upload.videoId } }
        .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    // A name or a size two files share tells neither apart
    fun plainName(file: ExportFile) = exportTitle(COPY_SUFFIX.replace(exportBaseName(file.name), ""))
    val namesake = files.groupingBy(::plainName).eachCount()
    val sizesake = files.groupingBy { it.size }.eachCount()

    return files.map { file ->
        val base = exportBaseName(file.name)
        val plain = plainName(file)
        val said = linkedMapOf<ExportMatchedBy, String>()
        val doubts = mutableListOf<String>()

        val named = VIDEO_ID_IN_NAME.findAll(base).map { it.value }.filter { it in ids }.toSet()
        when {
            named.size == 1 -> said[ExportMatchedBy.ID] = named.single()
            named.size > 1 -> doubts += "its name has the IDs of ${named.size} videos"
        }

        sized[file.size]?.let { bySize ->
            when {
                sizesake.getValue(file.size) > 1 -> doubts += "another file in the export is as big"
                bySize.size > 1 -> doubts += "${bySize.size} videos were uploaded as files as big"
                else -> said[ExportMatchedBy.FILE_SIZE] = bySize.single()
            }
        }

        if (plain.isNotEmpty()) {
            // As it is, else without a copy's (1), else as the start of a title cut short
            val byTitle = titled[exportTitle(base)] ?: titled[plain]
                ?: plain.takeIf { it.length >= MIN_TITLE_START }?.let { start -> titled.filterKeys { it.startsWith(start) }.values.flatten().toSet().ifEmpty { null } }
            when {
                byTitle == null -> Unit
                namesake.getValue(plain) > 1 -> doubts += "another file in the export has the same name"
                byTitle.size > 1 -> doubts += "${byTitle.size} videos have that title"
                else -> said[ExportMatchedBy.TITLE] = byTitle.single()
            }
            val byUpload = uploadNamed[exportTitle(base)] ?: uploadNamed[plain]
            if (byUpload != null && byUpload.size == 1 && namesake.getValue(plain) == 1) said[ExportMatchedBy.FILE_NAME] = byUpload.single()
        }

        val videoIds = said.values.toSet()
        when {
            videoIds.size == 1 -> ExportMatch(file, videoIds.single(), said.keys.minBy { it.ordinal }, null)
            videoIds.size > 1 -> ExportMatch(
                file, null, null,
                "it could be ${videoIds.size} videos: " + said.entries.joinToString(", ") { (by, id) -> "$id by ${by.label}" },
            )
            else -> ExportMatch(file, null, null, doubts.firstOrNull() ?: "neither its name nor its size is any video's the export or the channel lists")
        }
    }
}

/** What a way of matching went by, in words */
val ExportMatchedBy.label: String
    get() = when (this) {
        ExportMatchedBy.ID -> "the ID in its name"
        ExportMatchedBy.FILE_SIZE -> "its size, as uploaded"
        ExportMatchedBy.TITLE -> "its name, the video's title"
        ExportMatchedBy.FILE_NAME -> "its name, as uploaded"
    }
