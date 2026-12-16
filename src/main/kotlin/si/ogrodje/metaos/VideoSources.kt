package si.ogrodje.metaos

import org.apache.http.client.config.RequestConfig
import org.apache.http.client.methods.HttpGet
import org.apache.http.config.RegistryBuilder
import org.apache.http.conn.DnsResolver
import org.apache.http.conn.socket.ConnectionSocketFactory
import org.apache.http.conn.socket.PlainConnectionSocketFactory
import org.apache.http.conn.ssl.SSLConnectionSocketFactory
import org.apache.http.impl.client.HttpClients
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Where MetaOS may fetch an episode's video from (VideoSources): its folders in Dropbox or Koofr, or its video on YouTube
 * as uploaded, from Google's export of the channel (YouTubeExports). [PATREON] is where some were fetched from before
 * (V52__media_imports.sql), which MetaOS no longer does, as Patreon turned the gateway away too often.
 */
enum class VideoSourceKind(val label: String) {
    DROPBOX("Dropbox"), KOOFR("Koofr"), YOUTUBE_EXPORT("YouTube's export"), PATREON("Patreon")
}

/**
 * A video MetaOS could fetch as an episode's full video (MediaImports): one in its own or its session's Dropbox or
 * Koofr folders, or its video on YouTube in Google's export of the channel, which the [ref] says, e.g. to
 * fetch_episode_video. [where] is its folder, by its place's name and path, or the YouTube video's address. [full] is a
 * guess, by its name and size, or by which video it is, at whether it's the whole episode, and [why] says what it went
 * by; the [best] is the one fetched when none is named. [needsExport]: its video on YouTube, which no export that can be
 * fetched from has yet, e.g. as there's none or it was uploaded since: fetching it asks Google for one first, and waits
 * for it (MediaImports), so its name is its title and its size isn't known till then.
 */
data class VideoSource(
    val kind: VideoSourceKind,
    val ref: String,
    val name: String,
    val where: String,
    val size: Long?,
    val contentType: String,
    val full: Boolean,
    val session: Boolean,
    val why: String,
    val best: Boolean = false,
    val needsExport: Boolean = false,
)

/** An episode's video sources, the best first in each place, and what couldn't be looked at, e.g. a folder that's gone */
data class VideoSourceList(val sources: List<VideoSource>, val problems: List<String>) {
    val best: VideoSource? get() = sources.firstOrNull { it.best }
}

/** A video source being read: its bytes from where it was opened on, and how many the whole file has */
class OpenedSource(val size: Long, val stream: InputStream) : AutoCloseable {
    override fun close() = stream.close()
}

// The videos MetaOS takes (MEDIA_TYPES), by their names' extensions
private val VIDEO_TYPES = mapOf("mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime")

private fun videoType(name: String) = VIDEO_TYPES[name.substringAfterLast('.', "").lowercase()]

// Words in a name that say it's not the whole episode: a bonus, the talk after it, a short or a clip of it, a teaser,
// or a camera's own recording
private val NOT_FULL = Regex(
    "^(bonus|cooling|cooldown|hlajenje|shorts?|reels?|clips?|klip[ia]?|teaser|trailer|promo|raw|surovo|b-?roll|" +
        "cam\\d*|camera\\d*|kamera\\d*|angle\\d*)$"
)

// The names cameras give what they record, e.g. Sony's C0001.MP4, GoPro's GX010123.MP4, Canon's MVI_1234.MOV
private val CAMERA_FILE = Regex("^(c\\d{4}|g[xhp]\\d{6}|gopr\\d{4}|dji_\\d+.*|mvi_\\d+|dsc_?\\d+|img_\\d+|a\\d{3}c\\d{3}.*|clip\\d+)$")

/** A video on YouTube is taken for a Short when it's this long or less and isn't a stream, as YouTube's page has it (youtubeChannel.ts) */
const val SHORT_SECONDS = 180

// An episode's video on YouTube is taken for the whole episode when it's as long as its full audio, give or take this
private const val SAME_LENGTH_SECONDS = 10

/**
 * An episode's videos in Google's export of the channel, as fetching from it finds them: those that can be fetched, then
 * those that can once Google has exported them again ([VideoSource.needsExport]); why none can be fetched now, where
 * none can, e.g. its video isn't in the export; and what's in the way of the rest
 */
data class ExportedSources(
    val sources: List<VideoSource>,
    val none: String?,
    val problems: List<String>,
    // The episode's videos on the channel, which a person downloads in YouTube Studio where nothing else has the video
    val channel: List<YouTubeVideo> = emptyList(),
)

/**
 * Whether a file called [name], in an episode's own folders or its session's ([session]), is likely its full episode,
 * and why: not one whose name says it's a bonus, a short or clip, a teaser, or a camera's own file; one whose name has
 * the episode's [code] or [title]; else, in its own folders, the [largest] of those that aren't excluded
 */
fun guessFull(name: String, code: String?, title: String, session: Boolean, largest: Boolean): Pair<Boolean, String> {
    val base = name.substringBeforeLast('.')
    val words = searchWords(base)
    words.firstOrNull { NOT_FULL.matches(it) }?.let { return false to "its name says it's not the whole episode (\"$it\")" }
    if (CAMERA_FILE.matches(fold(base))) return false to "it's named as a camera names its recordings"
    val numbers = code?.let { Regex("S(\\d+)E(\\d+)", RegexOption.IGNORE_CASE).matchEntire(it.trim()) }?.destructured
    if (numbers != null) {
        val (season, episode) = numbers
        val coded = Regex("(?<![a-z0-9])s0*${season.toInt()}[ ._-]?e0*${episode.toInt()}(?![0-9])")
        if (coded.containsMatchIn(fold(base))) return true to "its name has the episode's code"
    }
    val titled = searchWords(title).joinToString(" ")
    if (titled.length >= 4 && titled in words.joinToString(" ")) return true to "its name has the episode's title"
    return when {
        session -> false to "it's in the session's folders, without the episode's code or title in its name"
        largest -> true to "it's the largest video in the episode's folders"
        else -> false to "a larger video is in the episode's folders"
    }
}

/**
 * Where an episode's video can be fetched from, as MetaOS has no full video of it (MediaImports): the videos (MP4, MOV)
 * in its linked Dropbox and Koofr folders, then in its recording session's, each one level down, as its photos are
 * found (KoofrPhotos, DropboxPictures); then its video on YouTube as it was uploaded, in Google's latest export of the
 * channel (YouTubeExports), or, where no export that can be fetched from has it, once Google has exported it. No
 * longer Patreon's, which patreon-gateway asked for as Patreon's web app does, and Patreon turned away too often. Read
 * only: it lists and reads, never moves or changes anything, and reads only through Dropbox's and Koofr's own APIs and
 * the export's links.
 */
@Component
class VideoSources(
    private val dropbox: ObjectProvider<Dropbox>,
    private val koofr: ObjectProvider<Koofr>,
    private val portability: ObjectProvider<Portability>,
    private val episodeDropbox: EpisodeDropboxFoldersRepository,
    private val sessionDropbox: SessionDropboxFoldersRepository,
    private val episodeKoofr: EpisodeKoofrFoldersRepository,
    private val sessionKoofr: SessionKoofrFoldersRepository,
    private val exportFiles: YouTubeExportFiles,
    private val catalogue: YouTubeVideosRepository,
    private val media: MediaFilesRepository,
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    // A video found in a folder, before it's guessed at
    private data class Found(val kind: VideoSourceKind, val ref: String, val name: String, val where: String, val size: Long?, val contentType: String)

    // The videos right in a folder, then in the folders right in it, by name
    private fun <F> inFolder(list: (String) -> List<F>, folder: String, isFolder: (F) -> Boolean, path: (F) -> String, found: (F) -> Found?): List<Found> {
        val inIt = list(folder)
        val below = inIt.filter(isFolder).sortedBy(path).flatMap { sub -> list(path(sub)).filterNot(isFolder).mapNotNull(found) }
        return inIt.filterNot(isFolder).mapNotNull(found) + below
    }

    private fun dropboxVideos(place: String, folderId: String, problems: MutableList<String>): List<Found> {
        val dropbox = dropbox.ifAvailable ?: return emptyList()
        return try {
            val folder = dropbox.fileById(place, folderId)
            if (folder == null) {
                problems += "Dropbox: a linked folder is gone, or no longer in its place"
                return emptyList()
            }
            val placeName = dropbox.places().firstOrNull { it.id == place }?.name ?: place
            inFolder({ dropbox.list(place, it) }, folder.path, { it.folder }, { it.path }) { file ->
                val type = videoType(file.name) ?: return@inFolder null
                val id = file.id ?: return@inFolder null
                Found(VideoSourceKind.DROPBOX, "dropbox:$place:$id", file.name, "$placeName${file.path.substringBeforeLast('/')}", file.size, type)
            }
        } catch (e: RuntimeException) {
            logger.warn("Dropbox's folder {} in {} couldn't be listed", folderId, place, e)
            problems += "Dropbox: a folder couldn't be listed (${e.message})"
            emptyList()
        }
    }

    private fun koofrVideos(place: String, path: String, problems: MutableList<String>): List<Found> {
        val koofr = koofr.ifAvailable ?: return emptyList()
        return try {
            if (koofr.file(place, path)?.folder != true) {
                problems += "Koofr: the linked folder $path is gone"
                return emptyList()
            }
            val placeName = koofr.places().firstOrNull { it.id == place }?.name ?: place
            inFolder({ koofr.list(place, it) }, path, { it.folder }, { it.path }) { file ->
                val type = videoType(file.name) ?: return@inFolder null
                Found(VideoSourceKind.KOOFR, "koofr:$place:${file.path}", file.name, "$placeName${file.path.substringBeforeLast('/')}", file.size, type)
            }
        } catch (e: RuntimeException) {
            logger.warn("Koofr's folder {} in {} couldn't be listed", path, place, e)
            problems += "Koofr: $path couldn't be listed (${e.message})"
            emptyList()
        }
    }

    /**
     * The videos of each of [episodes] on the channel (MetaOS's youtube_videos: theirs, not Shorts, not gone) that are in
     * Google's latest export that can still be fetched from, each guessed the whole episode when it's the video its
     * YouTube link is to, or it's as long as its full audio; or why there are none. Then, where MetaOS may export the
     * channel's videos (its Data Portability token), those no such export has, public or unlisted, as Google exports
     * those, which fetching one asks it to export first ([VideoSource.needsExport]): as there's none, its links expired,
     * or the video was uploaded since. For several at once, in a few queries, as fetching every released episode's
     * missing video asks of them all (YouTubeExports.fetchMissing), which takes only those in the export.
     */
    fun exported(episodes: Collection<Episode>): Map<Episode, ExportedSources> {
        val ids = episodes.mapNotNull { it.id }
        if (ids.isEmpty()) return emptyMap()
        val videos = catalogue.findByEpisodeIds(ids)
            .filter { it.goneAt == null && !(!it.live && it.duration != null && it.duration!! <= SHORT_SECONDS) }
            .groupBy { checkNotNull(it.episodeId) }
        val usable = exportFiles.usable()
        val latest = if (usable == null) exportFiles.latestRead() else usable
        val files = usable?.let { exportFiles.files(it, videos.values.flatten().map(YouTubeVideo::videoId)) }.orEmpty()
        val audio = media.findByEpisodeIdInOrderByUploadedAtAsc(ids).filter { it.kind == MediaKind.FULL_AUDIO }.associateBy { it.episodeId }
        val day = (usable ?: latest)?.let { (it.exportedAt ?: it.createdAt).atZoneSameInstant(LJUBLJANA).toLocalDate() }
        val exporting = portability.ifAvailable != null
        return episodes.associateWith { episode ->
            val own = videos[episode.id].orEmpty()
            val problems = mutableListOf<String>()
            if (own.isEmpty()) return@associateWith ExportedSources(emptyList(), "it has no video on the channel, as MetaOS knows it", problems)
            val linked = episode.youtubeUrl?.let(::youtubeVideoId)
            val audioSeconds = audio[episode.id]?.info?.duration
            fun guess(video: YouTubeVideo): Pair<Boolean, String> = when {
                video.videoId == linked -> true to "it's the video the episode's YouTube link is to, as it was uploaded"
                audioSeconds != null && video.duration != null && abs(video.duration!! - audioSeconds) <= SAME_LENGTH_SECONDS ->
                    true to "it's one of the episode's videos on YouTube, as long as its full audio, as it was uploaded"
                else -> false to "it's one of the episode's videos on YouTube, but not the one its YouTube link is to"
            }
            val found = own.mapNotNull { video ->
                val file = files[video.videoId] ?: return@mapNotNull null
                val name = cleanName(file.name.substringAfterLast('/'))
                val type = videoType(name) ?: return@mapNotNull null.also {
                    problems += "YouTube: Google's export has \"${video.title}\" as $name, which MetaOS doesn't take as a video (MP4 or MOV)"
                }
                if (file.method != ZIP_STORED && file.method != ZIP_DEFLATED) return@mapNotNull null.also {
                    problems += "YouTube: Google's export has $name compressed in a way MetaOS can't read"
                }
                val (full, why) = guess(video)
                VideoSource(
                    VideoSourceKind.YOUTUBE_EXPORT, "$EXPORT_REF${video.videoId}", name, youtubeUrl(video.videoId), file.size, type,
                    full, session = false, why = why,
                )
            }.sortedWith(compareByDescending<VideoSource> { it.full }.thenByDescending { it.size ?: -1 })
            // Those Google would export that the export hasn't, by their titles till then; not one it has as a file MetaOS can't read
            val pending = if (!exporting) emptyList() else own
                .filter { it.privacy != YouTubePrivacy.PRIVATE && it.videoId !in files }
                .map { video ->
                    val (full, why) = guess(video)
                    VideoSource(
                        VideoSourceKind.YOUTUBE_EXPORT, "$EXPORT_REF${video.videoId}", cleanName(video.title.replace('/', '-').replace('\\', '-') + ".mp4"),
                        youtubeUrl(video.videoId), null, "video/mp4", full, session = false, why = why, needsExport = true,
                    )
                }.sortedByDescending { it.full }
            val none = when {
                found.isNotEmpty() -> null
                // Without the token, nothing Google hasn't exported yet can be fetched, wherever it's asked from
                !exporting -> FROM_STUDIO
                usable == null && latest != null ->
                    "Google's export of $day can no longer be fetched from, as its links have expired: export the channel's videos again"
                usable == null -> "there's no export of the channel's videos yet: export them first"
                problems.isNotEmpty() -> problems.first().removePrefix("YouTube: ")
                else -> "its video on the channel isn't in Google's export of $day"
            }
            // An expired export is in the way only where nothing's offered instead; without the token, [of] says where in
            // YouTube Studio each video is downloaded, where nothing else has the whole episode
            if (found.isEmpty() && pending.isEmpty() && exporting && usable == null && latest != null) problems += "YouTube: $none"
            ExportedSources(found + pending, none, problems, own)
        }
    }

    /**
     * Where [episode]'s video can be fetched from, in order: its folders', its session's, then YouTube's, those in its
     * export first, then those Google is to export; the best marked
     */
    fun of(episode: Episode): VideoSourceList {
        val problems = mutableListOf<String>()
        fun guessed(found: List<Found>, session: Boolean): List<VideoSource> {
            val unique = found.distinctBy { it.ref }
            val largest = unique.filter { !guessFull(it.name, null, "", false, false).second.startsWith("its name says") }
                .filterNot { CAMERA_FILE.matches(fold(it.name.substringBeforeLast('.'))) }
                .maxByOrNull { it.size ?: -1 }
            return unique.map {
                val (full, why) = guessFull(it.name, episode.code, episode.title, session, it == largest)
                VideoSource(it.kind, it.ref, it.name, it.where, it.size, it.contentType, full, session, why)
            }.sortedWith(compareByDescending<VideoSource> { it.full }.thenByDescending { it.size ?: -1 })
        }
        val own = guessed(
            episodeDropbox.findByEpisode(episode).flatMap { dropboxVideos(it.place, it.folderId, problems) } +
                episodeKoofr.findByEpisode(episode).flatMap { koofrVideos(it.place, it.path, problems) },
            session = false,
        )
        val session = episode.session?.let { session ->
            guessed(
                sessionDropbox.findBySession(session).flatMap { dropboxVideos(it.place, it.folderId, problems) } +
                    sessionKoofr.findBySession(session).flatMap { koofrVideos(it.place, it.path, problems) },
                session = true,
            ).filterNot { candidate -> own.any { it.ref == candidate.ref } }
        }.orEmpty()
        val youtube = exported(listOf(episode)).getValue(episode).also { problems += it.problems }
        val all = own + session + youtube.sources
        val best = all.firstOrNull { it.full }
        // Nothing MetaOS can fetch is the whole episode: a person downloads it from YouTube Studio
        if (best == null) problems += youtube.channel.map { "YouTube: ${inStudio(it)}" }
        return VideoSourceList(all.map { if (it === best) it.copy(best = true) else it }, problems)
    }

    /**
     * One of [episode]'s sources by its ref, as [of] lists them, else what it's best to fetch. One in YouTube's export is
     * looked for there alone, without listing its folders, as fetching every missing video asks for each (YouTubeExports).
     */
    fun pick(episode: Episode, ref: String?): VideoSource {
        val label = episode.code ?: "\"${episode.title}\""
        if (ref != null && ref.trim().startsWith(EXPORT_REF)) {
            val exported = exported(listOf(episode)).getValue(episode)
            return requireNotNull(exported.sources.find { it.ref == ref.trim() }) {
                "$label has no video ${ref.trim()} in Google's export of the channel" + (exported.none?.let { ": $it" } ?: "") +
                    "; list_episode_video_sources lists those it has"
            }
        }
        val found = of(episode)
        if (ref.isNullOrBlank()) return requireNotNull(found.best) {
            "$label has no full video, and none was found in its Dropbox or Koofr folders, nor on YouTube" +
                (if (found.sources.isNotEmpty()) " that looks like the whole episode; name one of its ${found.sources.size} videos" else "") +
                found.problems.joinToString("") { "; $it" }
        }
        return requireNotNull(found.sources.find { it.ref == ref.trim() }) {
            "$label has no video $ref in its Dropbox or Koofr folders, nor on YouTube; list_episode_video_sources lists those it has"
        }
    }

    /**
     * Opens a source, by its [ref], from byte [from] on: a Dropbox or Koofr file through their own APIs, wherever it is
     * now in its place, or a video in Google's export where it is in its part (YouTubeExportFiles)
     */
    fun open(ref: String, from: Long): OpenedSource {
        val parts = ref.split(':', limit = 3)
        return when (parts.first()) {
            "dropbox" -> {
                require(parts.size == 3) { "$ref isn't a Dropbox file" }
                val dropbox = checkNotNull(dropbox.ifAvailable) { "MetaOS has no Dropbox (DROPBOX_REFRESH_TOKEN)" }
                val file = requireNotNull(dropbox.fileById(parts[1], parts[2])) { "The file is gone from Dropbox, or no longer in its place" }
                val size = requireNotNull(file.size) { "Dropbox doesn't say how big ${file.name} is" }
                OpenedSource(size, dropbox.download(parts[1], file.path, from))
            }
            "koofr" -> {
                require(parts.size == 3) { "$ref isn't a Koofr file" }
                val koofr = checkNotNull(koofr.ifAvailable) { "MetaOS has no Koofr (KOOFR_APP_PASSWORD)" }
                val file = requireNotNull(koofr.file(parts[1], parts[2])?.takeUnless { it.folder }) { "${parts[2]} is gone from Koofr" }
                val size = requireNotNull(file.size) { "Koofr doesn't say how big ${file.name} is" }
                OpenedSource(size, koofr.download(parts[1], file.path, from))
            }
            "patreon" -> throw IllegalArgumentException("MetaOS no longer fetches videos from Patreon: fetch the episode's from YouTube")
            "youtube-export" -> {
                require(parts.size == 2 && parts[1].isNotBlank()) { "$ref isn't a video in YouTube's export" }
                exportFiles.open(parts[1], from)
            }
            else -> throw IllegalArgumentException("$ref isn't a video source: dropbox:..., koofr:... or youtube-export:...")
        }
    }

    companion object {
        /**
         * Why a video on the channel isn't offered where MetaOS has no token for Google's export, as Ogrodje's hasn't: the
         * export reaches only the account that consents, and Google refuses a Brand Account's, as Ogrodje's channel is
         */
        const val FROM_STUDIO = "MetaOS can't fetch its video from YouTube itself, as Google's export doesn't reach Ogrodje's channel: " +
            "download it in YouTube Studio and upload it to MetaOS"

        /**
         * Where in YouTube Studio a person downloads [video] (at most 720p), for an episode nothing else has the video of,
         * to upload it to MetaOS, which keeps it in Cloud Storage (not in Koofr, which is being retired)
         */
        fun inStudio(video: YouTubeVideo) =
            "download \"${video.title}\" in YouTube Studio, ${youtubeStudioUrl(video.videoId)} (⋮, Download, at most 720p), " +
                "then upload it here"

        /** A video in Google's export of the channel, by its ID on YouTube */
        const val EXPORT_REF = "youtube-export:"

        /** A file's name as MetaOS keeps it (MediaFiles): on one line, without folders, at most 255 characters with its extension */
        fun cleanName(name: String): String {
            val plain = name.substringAfterLast('/').substringAfterLast('\\').filterNot { it.isISOControl() }.trim()
            if (plain.length <= 255) return plain
            val extension = plain.substringAfterLast('.', "").take(10)
            return plain.take(254 - extension.length).trimEnd() + "." + extension
        }
    }
}

/** A link the server turned down (400, 401, 403), e.g. a signed one that's expired: asked again, it may be refused again */
class DownloadRefused(val status: Int, message: String) : IOException(message)

/**
 * A video file on the web, e.g. a part of Google's export of the channel, read as a stream from where it's
 * opened, to where it's asked to end, if it's asked: over https only, from public addresses only ([isPublicAddress],
 * checked again at every redirect, of which it follows a few), as PublicWeb fetches pages, with a read timeout rather
 * than one for the whole, as a file is gigabytes. What it says when it fails never has a link's query, which may be its
 * signature. [allowLocal] (tests only, `metaos.previews.allow-local`) lets it read from a stand-in server on this
 * machine, over http too.
 */
@Component
class PublicDownloads(
    @Value("\${metaos.previews.allow-local:false}") private val allowLocal: Boolean,
    // DNS, which tests answer themselves
    private val lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) {

    // As PublicWeb's (#210): Apache's HttpClient connects to what its DnsResolver answered, so a host is looked up and
    // checked once, an IP address in the URL too, and DNS that answers otherwise the second time reaches nothing
    // private; TLS still verifies the host's name and sends it (SNI). No retries, proxy or redirects, which open()
    // follows, checking each. A read waits a minute at most; a file takes as long as it takes
    private val http = HttpClients.custom()
        .setConnectionManager(
            PoolingHttpClientConnectionManager(
                RegistryBuilder.create<ConnectionSocketFactory>()
                    .register("http", PlainConnectionSocketFactory.getSocketFactory())
                    .register("https", SSLConnectionSocketFactory.getSocketFactory())
                    .build(),
                DnsResolver { addresses(it).toTypedArray() },
            ).apply { maxTotal = 20; defaultMaxPerRoute = 10 },
        )
        .setDefaultRequestConfig(
            RequestConfig.custom().setConnectTimeout(10_000).setSocketTimeout(60_000)
                .setConnectionRequestTimeout(10_000).setRedirectsEnabled(false).build(),
        )
        .disableRedirectHandling()
        .disableAutomaticRetries()
        .disableCookieManagement()
        .disableContentCompression()
        .build()

    /**
     * The file from byte [from] on, to byte [to] (included) where it's given, and how big it is. A server that sends it
     * whole when asked for part of it is read past what comes before [from]; but when [to] is given, only from its
     * start, as reading gigabytes past isn't reading a part.
     */
    fun open(url: String, headers: Map<String, String>, from: Long, to: Long? = null): OpenedSource {
        var current = runCatching { URI(url) }.getOrElse { throw IllegalArgumentException("The link to the file is not a URL") }
        repeat(MAX_REDIRECTS + 1) {
            check(current)
            val request = HttpGet(current).apply {
                setHeader("User-Agent", USER_AGENT)
                setHeader("Accept-Encoding", "identity")
                headers.forEach { (name, value) -> setHeader(name, value) }
                if (from > 0 || to != null) setHeader("Range", "bytes=$from-${to ?: ""}")
            }
            // A socket timeout is a read's: a server that trickles its headers is let go after a minute too
            val headersDue = watchdogs.schedule({ request.abort() }, 60, TimeUnit.SECONDS)
            val response = try {
                http.execute(request)
            } catch (e: IOException) {
                throw IOException("${current.host} can't be reached: ${e.message ?: e.javaClass.simpleName}", e)
            } finally {
                headersDue.cancel(false)
            }
            // Closing the content would read the rest of it, gigabytes maybe, to keep the connection: aborting drops it
            fun stream(): InputStream = object : FilterInputStream(response.entity?.content ?: InputStream.nullInputStream()) {
                override fun close() = request.abort()
            }
            fun header(name: String): String? = response.getFirstHeader(name)?.value
            var opened = false
            try {
                val status = response.statusLine.statusCode
                val location = header("Location")
                if (status in 300..399 && location != null) {
                    current = runCatching { current.resolve(location.trim()) }.getOrElse { throw IllegalArgumentException("${current.host} redirects to a link that isn't a URL") }
                    return@repeat
                }
                when (status) {
                    // All of it: what comes before where it's opened is read past
                    200 -> {
                        val size = header("Content-Length")?.toLongOrNull() ?: throw IOException("${current.host} doesn't say how big the file is")
                        if (to != null && from > 0) throw IOException("${current.host} sends the whole file, not the part of it asked for")
                        return OpenedSource(size, stream().also { if (from > 0) it.skipNBytes(from) }).also { opened = true }
                    }
                    // bytes <from>-<last>/<size>
                    206 -> {
                        val range = Regex("bytes (\\d+)-(\\d+)/(\\d+)").find(header("Content-Range").orEmpty())
                            ?: throw IOException("${current.host} sent part of the file without saying which")
                        if (range.groupValues[1].toLong() != from) throw IOException("${current.host} sent the file from ${range.groupValues[1]}, not $from")
                        return OpenedSource(range.groupValues[3].toLong(), stream()).also { opened = true }
                    }
                    // Gone, whatever link it's asked with
                    404, 410 -> throw IllegalArgumentException("${current.host} no longer has the file ($status)")
                    // The link isn't good, e.g. signed and expired
                    400, 401, 403 -> throw DownloadRefused(status, "${current.host} refused the link to the file ($status)")
                    else -> throw IOException("${current.host} answered $status")
                }
            } finally {
                if (!opened) request.abort()
            }
        }
        throw IllegalArgumentException("${shown(current)} redirects more than $MAX_REDIRECTS times")
    }

    // A link without its query, which may be its signature
    private fun shown(uri: URI) = "${uri.scheme}://${uri.host}${uri.rawPath.orEmpty()}"

    private fun check(uri: URI) {
        val local = allowLocal && uri.scheme == "http"
        require(uri.scheme == "https" || local) { "MetaOS fetches videos over https only, not from ${shown(uri)}" }
        val host = requireNotNull(uri.host) { "${shown(uri)} has no host" }
        // A file on the web is on its https port, with no login in its address, as PublicWeb fetches pages: any other
        // port asks what else a host runs
        require(allowLocal || (uri.userInfo == null && uri.port in listOf(-1, 443))) {
            "MetaOS fetches videos from $host's https port only, and from an address with no login in it"
        }
    }

    // The one lookup a connection makes, to the addresses it answers
    private fun addresses(host: String): List<InetAddress> {
        val addresses = try {
            lookup(host)
        } catch (e: IOException) {
            throw IOException("$host isn't on the internet: ${e.message}", e)
        }
        require(allowLocal || addresses.all(::isPublicAddress)) { "$host is a private address, which MetaOS doesn't fetch from" }
        return addresses
    }

    private companion object {
        const val MAX_REDIRECTS = 5
        const val USER_AGENT = "Mozilla/5.0 (compatible; MetaOS/1.0; +https://ogrodje.si)"
        val watchdogs: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "public-downloads-watchdog").apply { isDaemon = true }
        }
    }
}
