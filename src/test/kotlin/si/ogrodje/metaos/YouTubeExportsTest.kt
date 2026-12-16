package si.ogrodje.metaos

import io.temporal.client.WorkflowClient
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Google's Data Portability API, as a stand-in: the export it makes is [urls], once it's said each of [states] */
class FakePortability : Portability {
    val initiated: MutableList<List<String>> = CopyOnWriteArrayList()
    val states = ConcurrentLinkedQueue<String>()
    @Volatile var urls: List<String> = emptyList()

    override fun initiate(resources: List<String>) = ArchiveJob("job-${initiated.size + 1}", "ACCESS_TYPE_TIME_BASED").also { initiated += resources }

    override fun state(jobId: String): ArchiveState {
        val state = states.poll() ?: "COMPLETE"
        return ArchiveState(state, if (state == "COMPLETE") urls else emptyList(), Instant.now(), Instant.now())
    }

    override fun access() = PortabilityAccess(emptyList(), EXPORTED_RESOURCES)
}

@SpringBootTest(
    properties = [
        "metaos.storage.bucket=ogrodje-metaos-test",
        // Temporal in memory, MetaOS its worker
        "spring.temporal.test-server.enabled=true",
        "metaos.imports.chunk=256KB",
        "metaos.imports.retry-after=100ms",
        "metaos.slots.check-every=200ms",
        "metaos.youtube-export.poll-every=100ms",
        "metaos.youtube-export.poll-at-most=200ms",
        "metaos.youtube-export.retry-after=100ms",
        "metaos.imports.export-poll-every=100ms",
        "metaos.imports.export-poll-at-most=200ms",
        "metaos.clips.source-poll-every=100ms",
        "metaos.transcription.poll-every=100ms",
        // The export's parts from the stand-in server, over http on this machine
        "metaos.previews.allow-local=true",
    ]
)
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(TestcontainersConfig::class, ImagesTest.Config::class, MediaFilesTest.Config::class, MediaImportsTest.Config::class, YouTubeExportsTest.Config::class)
class YouTubeExportsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val episodes: EpisodesRepository,
    private val catalogue: YouTubeVideosRepository,
    private val media: MediaFilesRepository,
    private val jobs: MediaImportsRepository,
    private val exportRows: YouTubeExportsRepository,
    private val portability: FakePortability,
    private val uploads: FakeBucketUploads,
    private val storage: Storage,
    private val mcp: YouTubeExportsMCP,
    private val imports: MediaImportsMCP,
    private val client: WorkflowClient,
    private val history: History,
    private val jdbc: JdbcTemplate,
    private val jsonMapper: JsonMapper,
) {

    companion object {
        val server = RangedServer()

        @JvmStatic
        @DynamicPropertySource
        fun storageKey(registry: DynamicPropertyRegistry) {
            registry.add("metaos.storage.key", ::fakeServiceAccountKey)
        }

        /** A video of a megabyte or so, as FakeProbe reads it: ffprobe's answer, then spaces */
        fun video(title: String): ByteArray = videoJson(tags = mapOf("title" to title)).padEnd(3 * 256 * 1024 + 1000, ' ').toByteArray()
    }

    @TestConfiguration
    class Config {
        @Bean
        fun fakePortability() = FakePortability()
    }

    @AfterAll
    fun stop() = server.close()

    @AfterEach
    fun reset() {
        SecurityContextHolder.clearContext()
        uploads.dropAt = 0
        server.refuses = false
    }

    private val bucket get() = storage as FakeStorage

    private fun signedInAs(username: String) {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").subject("$username-id")
            .claim("preferred_username", username).claim("azp", "claude-code").claim("realm_access", APPROVED).build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
    }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Never $what" }
            Thread.sleep(20)
        }
    }

    private fun ended(id: UUID): MediaImport {
        until("ended") { jobs.findByIdOrNull(id)?.status?.on == false }
        return checkNotNull(jobs.findByIdOrNull(id))
    }

    private fun exported(id: UUID): YouTubeExport {
        until("exported") { exportRows.findByIdOrNull(id)?.status?.on == false }
        return checkNotNull(exportRows.findByIdOrNull(id))
    }

    // As if the last export was asked for two days ago, so another may be
    private fun aDayLater() {
        jdbc.update("update youtube_exports set initiated_at = initiated_at - interval '2 days' where initiated_at is not null")
    }

    // As if the exports there are had expired, so none can be fetched from
    private fun expired() {
        jdbc.update("update youtube_exports set expired_at = now() where expired_at is null")
    }

    private fun released(code: String, title: String, youtube: String? = null) = episodes.saveAndFlush(
        Episode(title = title, code = code).apply {
            status = EpisodeStatus.PUBLISHED
            youtubeUrl = youtube
        }
    )

    private fun onChannel(videoId: String, title: String, episode: Episode, seconds: Int = 3600) = catalogue.saveAndFlush(
        YouTubeVideo(videoId, "UCogrodje", title).apply {
            episodeId = episode.id
            duration = seconds
            privacy = YouTubePrivacy.PUBLIC
        }
    )

    private val signed = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    // Google's signed links to the parts, for a week
    private fun link(path: String) =
        server.url(path, "X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Date=${signed.format(Instant.now())}&X-Goog-Expires=604800&X-Goog-Signature=sig-secret-$path")

    private val e01 = video("S05E01")
    private val e02 = video("S05E02")
    private val e06 = video("S05E06")

    @Test
    fun `exports the channel's videos, reads where each is, and fetches episodes' missing videos from it`() {
        aDayLater()
        val vres = released("S05E01", "Vres gams", "https://www.youtube.com/watch?v=aaaaaaaaaa1")
        val svet = released("S05E02", "Svet umetne inteligence", "https://youtu.be/bbbbbbbbbb2")
        released("S05E04", "Brez videa")
        val napovednik = released("S05E05", "Napovednik")
        val kmalu = episodes.saveAndFlush(Episode(title = "Kmalu", code = "S05E06").apply {
            status = EpisodeStatus.READY
            youtubeUrl = "https://www.youtube.com/watch?v=eeeeeeeeee6"
        })
        onChannel("aaaaaaaaaa1", "S05E01: Vres gams", vres)
        onChannel("bbbbbbbbbb2", "S05E02: Svet umetne inteligence", svet)
        // Longer than a Short, which isn't offered
        onChannel("ccccccccc3c", "S05E05 napovednik", napovednik, seconds = 600)
        onChannel("eeeeeeeeee6", "S05E06: Kmalu", kmalu)

        // Part 1, ZIP64, as stored; part 2 as Java writes them, deflated
        val folder = "Takeout/YouTube in YouTube Music/videoposnetki"
        val part1 = zipOf(
            listOf(
                ZipPart("$folder/S05E01 Vres gams.mp4", e01),
                ZipPart(
                    "Takeout/YouTube in YouTube Music/metapodatki videoposnetkov/videoposnetki.csv",
                    ("Video ID,Video Title (Original),Privacy\n" +
                        "aaaaaaaaaa1,S05E01: Vres gams,Public\nbbbbbbbbbb2,S05E02: Svet umetne inteligence,Public\n" +
                        "ccccccccc3c,S05E05 napovednik,Unlisted\neeeeeeeeee6,S05E06: Kmalu,Unlisted\n").toByteArray(),
                ),
            ),
            zip64 = true,
        )
        val part2 = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                listOf("S05E02 Svet umetne inteligence.mp4" to e02, "S05E05 napovednik.mp4" to video("S05E05"), "S05E06 Kmalu.mp4" to e06).forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry("$folder/$name"))
                    zip.write(content)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        server.files["/export/part-1.zip"] = part1
        server.files["/export/part-2.zip"] = part2
        portability.urls = listOf(link("/export/part-1.zip"), link("/export/part-2.zip"))
        portability.states += listOf("IN_PROGRESS", "IN_PROGRESS")

        signedInAs("ana")
        val started = mcp.exportYouTubeVideos()
        assertEquals("ana", started.requestedBy)
        val export = exported(started.id)
        assertEquals(YouTubeExportStatus.READY, export.status, export.error)
        assertEquals(EXPORTED_RESOURCES, portability.initiated.last())
        assertEquals("ACCESS_TYPE_TIME_BASED", export.accessType)
        assertEquals(listOf(2, 2, 4, 4), listOf(export.parts, export.partsIndexed, export.videos, export.matched))
        assertNotNull(export.expiresAt)
        // Where the videos are, never the videos
        assertTrue(server.sent("/export/part-1.zip") < part1.size / 4, "read ${server.sent("/export/part-1.zip")} of ${part1.size}")

        // Google allows one a day
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.exportYouTubeVideos() }.message!!, "once a day")

        val told = mcp.getYouTubeExport(started.id, null)
        val latest = checkNotNull(told.latest)
        assertEquals(4, latest.episodes)
        assertTrue(latest.usable)
        assertNotNull(told.nextAt)
        assertEquals(
            listOf(
                Triple("S05E01 Vres gams.mp4", "aaaaaaaaaa1", "S05E01"),
                Triple("S05E02 Svet umetne inteligence.mp4", "bbbbbbbbbb2", "S05E02"),
                Triple("S05E05 napovednik.mp4", "ccccccccc3c", "S05E05"),
                Triple("S05E06 Kmalu.mp4", "eeeeeeeeee6", "S05E06"),
            ),
            checkNotNull(latest.files).map { Triple(it.name.substringAfterLast('/'), it.videoId, it.episode) },
        )
        assertEquals(ExportMatchedBy.TITLE, latest.files!!.first().matchedBy)
        // Its links are only where fetching reads them: not in what's told, nor in the audit log
        assertFalse("sig-secret" in jsonMapper.writeValueAsString(told))
        assertEquals(0, jdbc.queryForObject("select count(*) from audit_log a where a::text like '%sig-secret%'", Int::class.java))
        assertEquals(2, jdbc.queryForObject("select count(*) from youtube_export_parts where export_id = ? and url like '%sig-secret%'", Int::class.java, started.id))

        // An episode's video on the channel, as uploaded, is where its full video can be fetched from
        val sources = imports.listEpisodeVideoSources("S05E01")
        val source = sources.sources.single()
        assertEquals(VideoSourceKind.YOUTUBE_EXPORT, source.kind)
        assertEquals("youtube-export:aaaaaaaaaa1", source.ref)
        assertEquals("S05E01 Vres gams.mp4", source.name)
        assertEquals("https://www.youtube.com/watch?v=aaaaaaaaaa1", source.where)
        assertEquals(e01.size.toLong(), source.size)
        assertTrue(source.full && source.best)
        assertEquals("it's the video the episode's YouTube link is to, as it was uploaded", source.why)
        // A trailer of an episode on the channel is its video, but not the whole episode
        assertEquals(listOf(false), imports.listEpisodeVideoSources("S05E05").sources.map { it.full })

        // Fetched by ranges of its part, going on from where the bucket has it when a chunk's answer is lost
        server.ranges.clear()
        uploads.dropAt = uploads.chunks.get() + 2
        val first = imports.fetchEpisodeVideo("S05E01", null, null)
        assertEquals(VideoSourceKind.YOUTUBE_EXPORT, first.source)
        val firstDone = ended(first.id)
        assertEquals(MediaImportStatus.DONE, firstDone.status, firstDone.error)
        val file = checkNotNull(media.findByIdOrNull(checkNotNull(firstDone.mediaId)))
        assertEquals(VideoSourceKind.YOUTUBE_EXPORT, file.fetchedFrom)
        assertContentEquals(e01, bucket.files.getValue(file.path).bytes)
        val starts = server.ranges.filter { it.first == "/export/part-1.zip" }.mapNotNull { it.second?.removePrefix("bytes=")?.substringBefore('-')?.toLong() }
        assertTrue(starts.size >= 2 && starts.last() - starts.first() == 2L * 256 * 1024, "asked for $starts")
        assertEquals(
            "Fetched the full video from YouTube's export: S05E01 Vres gams.mp4",
            history.of(file.episodeId).single { it.summary.startsWith("Fetched") }.summary,
        )

        // Every released episode's missing video: first only said, then fetched
        val before = jobs.count()
        val dry = mcp.fetchMissingEpisodeVideos(true)
        assertFalse(dry.started)
        assertEquals(listOf("S05E02"), dry.fetching.map { it.episode })
        assertEquals(
            mapOf(
                "S05E01" to "it has its full video",
                "S05E04" to "it has no video on the channel, as MetaOS knows it",
                "S05E05" to "none of its videos in the export looks like the whole episode: S05E05 napovednik.mp4",
            ),
            dry.skipped.associate { it.episode to it.why },
        )
        assertEquals(before, jobs.count())

        val bulk = mcp.fetchMissingEpisodeVideos(null)
        assertTrue(bulk.started)
        val fetching = bulk.fetching.single()
        assertEquals("youtube-export:bbbbbbbbbb2", fetching.ref)
        val second = ended(checkNotNull(fetching.importId))
        assertEquals(MediaImportStatus.DONE, second.status, second.error)
        // Deflated, so inflated as it's sent
        assertContentEquals(e02, bucket.files.getValue(checkNotNull(media.findByIdOrNull(checkNotNull(second.mediaId))).path).bytes)
        assertEquals("ana", jobs.findByIdOrNull(checkNotNull(second.id))?.requester)
        // Asked again, nothing's left to fetch
        assertEquals(emptyList(), mcp.fetchMissingEpisodeVideos(null).fetching)

        // Its links expired: the fetch says so, and so does the export, as good as gone
        server.refuses = true
        val refused = ended(imports.fetchEpisodeVideo("S05E06", null, null).id)
        assertEquals(MediaImportStatus.FAILED, refused.status)
        assertContains(refused.error!!, "export the channel's videos again")
        assertNotNull(exportRows.findByIdOrNull(started.id)?.expiredAt)
        // Its video is fetched once Google has exported it again
        val gone = imports.listEpisodeVideoSources("S05E06")
        assertEquals(listOf(true), gone.sources.map { it.needsExport })
        assertEquals(emptyList(), gone.problems)
        assertContains(mcp.fetchMissingEpisodeVideos(true).skipped.single { it.episode == "S05E05" }.why, "can no longer be fetched from")
        assertFalse(checkNotNull(mcp.getYouTubeExport(started.id, false).latest).usable)
        server.refuses = false

        // Over GraphQL, the team's: reading it, never its links; exporting and fetching with metaos:write
        val query = """{ youtubeExport { connected exporting nextAt latest { status videos matched episodes usable expired
            files { name videoId matchedBy episode { code } } } missing { fetching { code } skipped { code why episode { title } } } } }"""
        graphql(query).andExpect(jsonPath("$.errors[0].extensions.classification").exists()).andExpect(jsonPath("$.data.youtubeExport").doesNotExist())
        graphql(query, member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        val read = graphql(query, reader)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.youtubeExport.connected").value(true))
            .andExpect(jsonPath("$.data.youtubeExport.missing.skipped[0].episode.title").exists())
        assertFalse("sig-secret" in read.andReturn().response.contentAsString)

        val exporting = "mutation { exportYouTubeVideos { latest { status } } }"
        graphql(exporting, reader).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(exporting, member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(exporting, writer).andExpect(jsonPath("$.errors[0].extensions.classification").value("BAD_REQUEST"))
            .andExpect(jsonPath("$.errors[0].message").value(org.hamcrest.Matchers.containsString("once a day")))
        val fetchAll = "mutation { fetchMissingEpisodeVideos(dryRun: true) { started fetching { code } skipped { code why } } }"
        graphql(fetchAll, reader).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(fetchAll, writer)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.fetchMissingEpisodeVideos.started").value(false))
    }

    @Test
    fun `getting an episode ready for clips asks Google to export its video on the channel, then fetches it from there`() {
        aDayLater()
        expired()
        portability.states.clear()
        // Not released, so fetching every released episode's missing video leaves it be
        val episode = episodes.saveAndFlush(Episode(title = "Iz izvoza", code = "S06E01").apply {
            status = EpisodeStatus.READY
            youtubeUrl = "https://www.youtube.com/watch?v=fffffffff1f"
        })
        onChannel("fffffffff1f", "S06E01: Iz izvoza", episode)
        val content = video("S06E01")
        server.files["/s06e01/part-1.zip"] = zipOf(listOf(ZipPart("Takeout/YouTube in YouTube Music/videoposnetki/S06E01 Iz izvoza.mp4", content)), zip64 = false)
        portability.urls = listOf(link("/s06e01/part-1.zip"))
        portability.states += listOf("IN_PROGRESS")

        // Its video on the channel, which no export that can be fetched from has: by its title, till Google's exported it
        val source = imports.listEpisodeVideoSources("S06E01").sources.single()
        assertTrue(source.needsExport && source.full && source.best)
        assertEquals("youtube-export:fffffffff1f", source.ref)
        assertEquals("S06E01: Iz izvoza.mp4", source.name)
        assertNull(source.size)

        signedInAs("ana")
        val asked = portability.initiated.size
        val preparing = imports.prepareEpisodeForClips("S06E01", null, null, null)
        assertEquals(MediaImportStatus.EXPORTING, preparing.fetch?.status)
        val ready = client.newUntypedWorkflowStub(ClipSourceWorkflow.workflowId(checkNotNull(episode.id)))
            .getResult(60, TimeUnit.SECONDS, ClipSourceResult::class.java)
        assertEquals(asked + 1, portability.initiated.size)
        // Asked for as whoever asked for the fetch
        assertEquals("ana", exportRows.findFirstByOrderByCreatedAtDesc()?.requester)
        val file = checkNotNull(media.findByIdOrNull(UUID.fromString(ready.mediaId)))
        assertEquals("S06E01 Iz izvoza.mp4", file.name)
        assertEquals(VideoSourceKind.YOUTUBE_EXPORT, file.fetchedFrom)
        assertContentEquals(content, bucket.files.getValue(file.path).bytes)
        assertNotNull(ready.transcriptId)
    }

    @Test
    fun `a fetch waits till Google allows another export, and fails when the one it waited for hasn't its video`() {
        aDayLater()
        expired()
        portability.states.clear()
        // Google exported the channel's videos just now, before this one was there
        server.files["/older/part-1.zip"] = zipOf(listOf(ZipPart("Takeout/YouTube in YouTube Music/videoposnetki/Drugo.mp4", video("Drugo"))), zip64 = false)
        portability.urls = listOf(link("/older/part-1.zip"))
        signedInAs("bojan")
        val before = exported(mcp.exportYouTubeVideos().id)
        assertEquals(YouTubeExportStatus.READY, before.status, before.error)

        val episode = episodes.saveAndFlush(Episode(title = "Kasneje", code = "S06E02").apply {
            status = EpisodeStatus.READY
            youtubeUrl = "https://youtu.be/ggggggggg2g"
        })
        onChannel("ggggggggg2g", "S06E02: Kasneje", episode)
        assertTrue(imports.listEpisodeVideoSources("S06E02").sources.single().needsExport)
        val asked = portability.initiated.size
        val started = imports.fetchEpisodeVideo("S06E02", null, null)
        assertEquals(MediaImportStatus.EXPORTING, started.status)
        // Google allows the next a day after the last
        assertEquals(checkNotNull(before.initiatedAt).plusDays(1).toInstant(), started.exportAt?.toInstant())
        Thread.sleep(500)
        assertEquals(MediaImportStatus.EXPORTING, imports.getMediaImport(started.id).status)
        assertEquals(asked, portability.initiated.size)

        aDayLater()
        val failed = ended(started.id)
        assertEquals(asked + 1, portability.initiated.size)
        assertEquals(MediaImportStatus.FAILED, failed.status)
        assertContains(failed.error!!, "Its video on YouTube isn't in Google's export of")
        assertNull(media.findByEpisodeIdAndKind(checkNotNull(episode.id), MediaKind.FULL_VIDEO).firstOrNull())
    }

    @Test
    fun `an export without videos, as of the bot's own account rather than the channel's, fails, and the fetch waiting on it says why`() {
        aDayLater()
        expired()
        portability.states.clear()
        // What Google exported for the bot's own account, which has no videos: its index alone
        server.files["/empty/part-1.zip"] = zipOf(listOf(ZipPart("Portability/archive_browser.json", """{"totalSize":"0"}""".toByteArray())), zip64 = false)
        portability.urls = listOf(link("/empty/part-1.zip"))
        val episode = episodes.saveAndFlush(Episode(title = "Prazno", code = "S06E03").apply {
            status = EpisodeStatus.READY
            youtubeUrl = "https://youtu.be/hhhhhhhhh3h"
        })
        onChannel("hhhhhhhhh3h", "S06E03: Prazno", episode)
        signedInAs("bojan")

        val started = imports.fetchEpisodeVideo("S06E03", null, null)
        assertEquals(MediaImportStatus.EXPORTING, started.status)
        val failed = ended(started.id)
        assertEquals(MediaImportStatus.FAILED, failed.status)
        assertContains(failed.error!!, EMPTY_EXPORT)
        val export = checkNotNull(mcp.getYouTubeExport(null, false).latest)
        assertEquals(YouTubeExportStatus.FAILED, export.status)
        assertEquals(EMPTY_EXPORT, export.error)
    }

    @Test
    fun `an export Google fails, fails, and says why`() {
        aDayLater()
        portability.states += listOf("IN_PROGRESS", "FAILED")
        signedInAs("bojan")
        val started = mcp.exportYouTubeVideos()
        val export = exported(started.id)
        assertEquals(YouTubeExportStatus.FAILED, export.status)
        assertEquals("Google says the export failed", export.error)
        assertFalse(checkNotNull(mcp.getYouTubeExport(started.id, true).latest).usable)
        // Google started it, so the next is a day later
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.exportYouTubeVideos() }.message!!, "once a day")
    }

    // Approved users, through MetaOS's pages: one who may only read, one who may also write; and a member
    private val reader = user("ana", API_READ_SCOPE)
    private val writer = user("bojan", "$API_READ_SCOPE $API_WRITE_SCOPE")
    private val member = jwt().jwt {
        it.subject("cene-id").claim("preferred_username", "cene").claim("azp", "metaos-ui").claim("realm_access", MEMBER)
            .claim("scope", "$API_ACCOUNT_SCOPE $API_READ_SCOPE $API_WRITE_SCOPE")
    }

    private fun user(username: String, scope: String) = jwt().jwt {
        it.subject("$username-id").claim("preferred_username", username).claim("azp", "metaos-ui")
            .claim("realm_access", APPROVED).claim("scope", scope)
    }

    private fun graphql(query: String, auth: RequestPostProcessor? = null): ResultActions {
        val request = post("/graphql").contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(mapOf("query" to query)))
        auth?.let(request::with)
        val actions = mvc.perform(request)
        val result = actions.andReturn()
        return (if (result.request.isAsyncStarted) mvc.perform(asyncDispatch(result)) else actions).andExpect(status().isOk)
    }
}
