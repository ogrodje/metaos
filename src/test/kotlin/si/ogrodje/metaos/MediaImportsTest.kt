package si.ogrodje.metaos

import com.sun.net.httpserver.HttpServer
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowOptions
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.MediaType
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
import java.io.IOException
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cloud Storage's resumable uploads, for a bucket in memory: a session keeps what it's sent, and the file is in the
 * bucket once it has it all. The [dropAt]th chunk sent is kept, but its answer lost, as when the connection breaks
 * before it comes; while [holding], a chunk waits to be sent.
 */
class FakeBucketUploads(private val storage: FakeStorage) : BucketUploads {
    private class Upload(val path: String, val contentType: String, val size: Long) {
        val bytes = ByteArrayOutputStream()
    }

    private val sessions = ConcurrentHashMap<String, Upload>()
    val chunks = AtomicInteger()
    val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile var dropAt = 0
    @Volatile var holding = false

    override fun start(path: String, contentType: String, size: Long): String =
        "https://storage.example.com/upload/${UUID.randomUUID()}".also { sessions[it] = Upload(path, contentType, size) }

    override fun received(session: String, size: Long): Long? = sessions[session]?.bytes?.size()?.toLong()

    override fun send(session: String, offset: Long, chunk: ByteArray, length: Int, size: Long): Long {
        while (holding) Thread.sleep(20)
        val upload = sessions[session] ?: throw UploadSessionGone("No session $session")
        check(offset == upload.bytes.size().toLong()) { "Sent from $offset, where the session has ${upload.bytes.size()}" }
        check(length % (256 * 1024) == 0 || offset + length == size) { "A chunk of $length bytes that isn't the last" }
        upload.bytes.write(chunk, 0, length)
        if (upload.bytes.size().toLong() == size) {
            storage.upload(upload.path, upload.contentType, upload.bytes.toByteArray().inputStream(), overwrite = false, cacheControl = null)
        }
        if (chunks.incrementAndGet() == dropAt) throw IOException("Cloud Storage couldn't be reached: connection reset")
        return upload.bytes.size().toLong()
    }

    override fun cancel(session: String) {
        cancelled += session
        sessions.remove(session)
    }
}

/** A speech-to-text provider that times every word, as Soniox does, for a bucket in memory: two words a file */
class WordySpeech(private val storage: FakeStorage) : SpeechToText {
    override val provider = "soniox"
    override val model = "stt-async-v5"
    val heard: MutableList<String> = CopyOnWriteArrayList()

    override fun start(path: String, output: String, language: String, batch: Boolean, hints: SpeechHints): String {
        heard += path
        val results = """{"results":[{"alternatives":[{"transcript":"Dober dan","words":[
            {"startOffset":"0s","endOffset":"0.5s","word":"Dober"},{"startOffset":"0.6s","endOffset":"1s","word":"dan"}]}],
            "resultEndOffset":"1s","languageCode":"sl-si"}]}"""
        storage.upload("$output/results.json", "application/json", results.byteInputStream(), overwrite = true)
        return "operations/${UUID.randomUUID()}"
    }

    override fun result(operation: String, path: String, output: String) = Recognized("$output/results.json", 1.0)
    override fun cancel(operation: String) = Unit
    override fun heard(results: String) = googleHeard(results)
}

@SpringBootTest(
    properties = [
        "metaos.storage.bucket=ogrodje-metaos-test",
        // Temporal in memory, MetaOS its worker
        "spring.temporal.test-server.enabled=true",
        // Chunks of 256 KiB, the least Cloud Storage takes, so a video of a megabyte goes in a few
        "metaos.imports.chunk=256KB",
        "metaos.imports.retry-after=100ms",
        "metaos.clips.source-poll-every=100ms",
        "metaos.transcription.poll-every=100ms",
        "metaos.slots.check-every=200ms",
        // Patreon's video from the stand-in server, over http on this machine
        "metaos.previews.allow-local=true",
    ]
)
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, ImagesTest.Config::class, MediaFilesTest.Config::class, MediaImportsTest.Config::class)
class MediaImportsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val episodes: EpisodesRepository,
    private val sessions: SessionsRepository,
    private val media: MediaFilesRepository,
    private val jobs: MediaImportsRepository,
    private val transcripts: TranscriptsRepository,
    private val episodeDropbox: EpisodeDropboxFoldersRepository,
    private val episodeKoofr: EpisodeKoofrFoldersRepository,
    private val sessionKoofr: SessionKoofrFoldersRepository,
    private val dropbox: FakeDropbox,
    private val koofr: FakeKoofr,
    private val uploads: FakeBucketUploads,
    private val speech: WordySpeech,
    private val storage: Storage,
    private val mcp: MediaImportsMCP,
    private val clipsMCP: ClipsMCP,
    private val client: WorkflowClient,
    private val history: History,
    private val jsonMapper: JsonMapper,
) {

    companion object {
        // What the stand-in gateway's post has, and what Mux was asked for: its Referer and Range
        val patreonVideo = video("Patreon")
        val asked: MutableList<Pair<String?, String?>> = CopyOnWriteArrayList()

        // patreon-gateway, with a post whose video is on Mux, which wants Patreon as its referrer and takes ranges
        private val gateway: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                val (status, body, headers) = when {
                    exchange.requestHeaders.getFirst("Authorization") != "Bearer secret" && !path.startsWith("/mux/") ->
                        Triple(401, """{"error":"Unauthorized"}""".toByteArray(), emptyMap())
                    path == "/posts/171593625/media" -> Triple(
                        200,
                        """[{"kind":"AUDIO","fileName":"S05E20.mp3","sizeBytes":1000,"durationSeconds":60,"url":"https://c10.patreonusercontent.com/a.mp3","expiresAt":null,"referer":null},
                           {"kind":"VIDEO","fileName":"highest.mp4","sizeBytes":${patreonVideo.size},"durationSeconds":3600,
                            "url":"http://127.0.0.1:$port/mux/abc/highest.mp4?token=t","expiresAt":"2026-12-05T02:00:00Z","referer":"https://www.patreon.com/"}]""".toByteArray(),
                        mapOf("Content-Type" to "application/json"),
                    )
                    path == "/mux/abc/highest.mp4" -> {
                        val range = exchange.requestHeaders.getFirst("Range")
                        asked += exchange.requestHeaders.getFirst("Referer") to range
                        val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                        when {
                            exchange.requestHeaders.getFirst("Referer") != "https://www.patreon.com/" -> Triple(403, ByteArray(0), emptyMap())
                            range != null -> Triple(
                                206, patreonVideo.copyOfRange(from, patreonVideo.size),
                                mapOf("Content-Range" to "bytes $from-${patreonVideo.size - 1}/${patreonVideo.size}"),
                            )
                            else -> Triple(200, patreonVideo, emptyMap())
                        }
                    }
                    else -> Triple(404, """{"error":"No $path"}""".toByteArray(), emptyMap())
                }
                headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
                exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
                exchange.responseBody.use { if (body.isNotEmpty()) it.write(body) }
            }
            start()
        }

        private val port get() = gateway.address.port

        /** A video of a megabyte or so, in four chunks, as FakeProbe reads it: ffprobe's answer, then spaces */
        fun video(title: String): ByteArray =
            videoJson(tags = mapOf("title" to title)).padEnd(3 * 256 * 1024 + 1000, ' ').toByteArray()

        @JvmStatic
        @DynamicPropertySource
        fun storageKey(registry: DynamicPropertyRegistry) {
            registry.add("metaos.storage.key", ::fakeServiceAccountKey)
            registry.add("metaos.patreon.gateway-url") { "http://127.0.0.1:$port" }
            registry.add("metaos.patreon.gateway-token") { "secret" }
        }
    }

    @TestConfiguration
    class Config {
        @Bean
        @Primary
        fun fakeBucketUploads(storage: Storage) = FakeBucketUploads(storage as FakeStorage)

        @Bean
        fun wordySpeech(storage: Storage) = WordySpeech(storage as FakeStorage)
    }

    private val bucket get() = storage as FakeStorage

    private fun signedInAs(username: String) {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").subject("$username-id")
            .claim("preferred_username", username).claim("azp", "claude-code").claim("realm_access", APPROVED).build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
    }

    @AfterEach
    fun reset() {
        SecurityContextHolder.clearContext()
        uploads.dropAt = 0
        uploads.holding = false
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

    // An episode with its folder in Dropbox, the season's, and a video in it
    private fun episode(code: String, title: String = "Vres gams", video: ByteArray? = video(code), name: String = "$code.mp4"): Episode {
        val episode = episodes.saveAndFlush(Episode(title = title, code = code))
        dropbox.put("2001", "/Season 5/$code", null)
        video?.let { dropbox.put("2001", "/Season 5/$code/$name", it) }
        episodeDropbox.saveAndFlush(EpisodeDropboxFolder(episode, "2001", checkNotNull(dropbox.file("2001", "/Season 5/$code")?.id), "/Season 5/$code", null))
        return episode
    }

    @Test
    fun `finds an episode's videos in its folders, its session's and on Patreon, and guesses which is the whole episode`() {
        val session = sessions.saveAndFlush(Session(java.time.LocalDate.of(2026, 11, 2), "Kino Šiška", null))
        val episode = episode("S05E09", "Svet umetne inteligence", video = null)
        episodes.saveAndFlush(episode.apply { this.session = session; patreonUrl = "https://www.patreon.com/posts/s05e09-171593625" })
        dropbox.put("2001", "/Season 5/S05E09/S05E09-bonus.mp4", ByteArray(5000))
        dropbox.put("2001", "/Season 5/S05E09/C0001.MP4", ByteArray(9000))
        dropbox.put("2001", "/Season 5/S05E09/notes.txt", "Hi".toByteArray())
        dropbox.put("2001", "/Season 5/S05E09/Final", null)
        dropbox.put("2001", "/Season 5/S05E09/Final/Svet umetne inteligence (master).mov", ByteArray(4000))
        koofr.put("koofr-1", "/Snemanja/S05E09", null)
        koofr.put("koofr-1", "/Snemanja/S05E09/export.mp4", ByteArray(3000), "video/mp4")
        episodeKoofr.saveAndFlush(EpisodeKoofrFolder(episode, "koofr-1", "/Snemanja/S05E09"))
        koofr.put("koofr-1", "/Snemanja/2026-11-02", null)
        koofr.put("koofr-1", "/Snemanja/2026-11-02/all-day.mp4", ByteArray(20000), "video/mp4")
        sessionKoofr.saveAndFlush(SessionKoofrFolder(session, "koofr-1", "/Snemanja/2026-11-02"))

        val found = mcp.listEpisodeVideoSources("S05E09")
        assertEquals(
            listOf(
                // Wholly by its title, then the rest, the largest first; the session's by name only, and Patreon's last
                "Svet umetne inteligence (master).mov" to true, "C0001.MP4" to false, "S05E09-bonus.mp4" to false, "export.mp4" to false,
                "all-day.mp4" to false, "S05E09.mp4" to true,
            ),
            found.sources.map { it.name to it.full },
        )
        val best = checkNotNull(found.best)
        assertEquals("Svet umetne inteligence (master).mov", best.name)
        assertEquals("its name has the episode's title", best.why)
        assertEquals("video/quicktime", best.contentType)
        assertEquals("Artwork/Season 5/S05E09/Final", best.where)
        assertEquals("it's named as a camera names its recordings", found.sources[1].why)
        assertEquals("its name says it's not the whole episode (\"bonus\")", found.sources[2].why)
        assertEquals("a larger video is in the episode's folders", found.sources[3].why)
        assertTrue(found.sources[4].session)
        val patreon = found.sources.last()
        assertEquals(VideoSourceKind.PATREON, patreon.kind)
        assertEquals("patreon:171593625", patreon.ref)
        assertEquals(patreonVideo.size.toLong(), patreon.size)
        assertEquals(emptyList(), found.problems)
    }

    @Test
    fun `a name with the code, or the largest video in its own folders, is the whole episode, not a short`() {
        assertEquals(true, guessFull("ogrodje-s5e9-final.mp4", "S05E09", "Vres gams", session = false, largest = false).first)
        assertEquals(false, guessFull("ogrodje-s5e90.mp4", "S05E09", "Vres gams", session = false, largest = false).first)
        assertEquals(false, guessFull("S05E09 short 1.mp4", "S05E09", "Vres gams", session = false, largest = true).first)
        assertEquals(false, guessFull("GX010123.MP4", "S05E09", "Vres gams", session = false, largest = true).first)
        assertEquals(true, guessFull("Vres Gams - ogrodje.mov", "S05E09", "Vres gams", session = true, largest = false).first)
        assertEquals(true, guessFull("render.mp4", "S05E09", "Vres gams", session = false, largest = true).first)
        assertEquals(false, guessFull("render.mp4", "S05E09", "Vres gams", session = true, largest = true).first)
        assertEquals("171593625", patreonPostOf("https://www.patreon.com/posts/s05e09-vres-gams-171593625?utm_source=x"))
        assertEquals("171593625", patreonPostOf("https://www.patreon.com/ogrodje/posts/171593625"))
        assertNull(patreonPostOf("https://www.patreon.com/ogrodje"))
    }

    @Test
    fun `fetches a video from Dropbox in chunks, and it's the episode's full video, fetched from Dropbox`() {
        signedInAs("ana")
        val content = video("S05E10")
        episode("S05E10", video = content)
        val chunks = uploads.chunks.get()

        val started = mcp.fetchEpisodeVideo("S05E10", null, null)
        assertEquals(VideoSourceKind.DROPBOX, started.source)
        assertEquals("S05E10.mp4", started.name)
        assertEquals("ana", started.requestedBy)
        val done = ended(started.id)
        assertEquals(MediaImportStatus.DONE, done.status, done.error)
        assertEquals(4, uploads.chunks.get() - chunks)

        val file = checkNotNull(media.findByIdOrNull(checkNotNull(done.mediaId)))
        assertEquals(MediaKind.FULL_VIDEO, file.kind)
        assertEquals(VideoSourceKind.DROPBOX, file.fetchedFrom)
        assertEquals("ana-id", file.uploaderId)
        assertTrue(file.info.hasVideo)
        assertContentEquals(content, bucket.files.getValue(file.path).bytes)
        assertEquals(content.size.toLong(), done.bytes)
        // The upload went once it was the episode's
        assertTrue(bucket.files.keys.none { it.startsWith("uploads/") && bucket.files[it]?.bytes?.contentEquals(content) == true })
        assertEquals(
            "Fetched the full video from Dropbox: S05E10.mp4",
            history.of(file.episodeId).single { it.summary.startsWith("Fetched") }.summary,
        )
    }

    @Test
    fun `a chunk whose answer is lost goes on from where the bucket has it`() {
        signedInAs("ana")
        val content = video("S05E11")
        episode("S05E11", video = content)
        uploads.dropAt = uploads.chunks.get() + 2

        val done = ended(mcp.fetchEpisodeVideo("S05E11", null, null).id)
        assertEquals(MediaImportStatus.DONE, done.status, done.error)
        // Read again from the third chunk, not from the start
        assertEquals(listOf(0L, 2L * 256 * 1024), dropbox.downloads.filter { it.first.endsWith("S05E11.mp4") }.map { it.second })
        assertContentEquals(content, bucket.files.getValue(checkNotNull(media.findByIdOrNull(checkNotNull(done.mediaId))).path).bytes)
    }

    @Test
    fun `fetches a Patreon post's video with the Referer Mux wants, named by the episode's code`() {
        signedInAs("bojan")
        episodes.saveAndFlush(Episode(title = "Na Patreonu", code = "S05E20").apply { patreonUrl = "https://www.patreon.com/posts/s05e20-171593625" })
        val source = mcp.listEpisodeVideoSources("S05E20").sources.single()
        assertTrue(source.best)

        val done = ended(mcp.fetchEpisodeVideo("S05E20", source.ref, null).id)
        assertEquals(MediaImportStatus.DONE, done.status, done.error)
        assertTrue(asked.isNotEmpty() && asked.all { it.first == "https://www.patreon.com/" })
        val file = checkNotNull(media.findByIdOrNull(checkNotNull(done.mediaId)))
        assertEquals("S05E20.mp4", file.name)
        assertContentEquals(patreonVideo, bucket.files.getValue(file.path).bytes)
        assertEquals("Fetched the full video from Patreon: S05E20.mp4", history.of(file.episodeId).single { it.summary.startsWith("Fetched") }.summary)
    }

    @Test
    fun `replaces a full video only when asked, fetches one at a time, and only what the episode's sources have`() {
        signedInAs("ana")
        val episode = episode("S05E12")
        val first = ended(mcp.fetchEpisodeVideo("S05E12", null, null).id)
        assertEquals(MediaImportStatus.DONE, first.status, first.error)

        assertContains(assertFailsWith<IllegalArgumentException> { mcp.fetchEpisodeVideo("S05E12", null, null) }.message!!, "has a full video already, S05E12.mp4")
        assertContains(
            assertFailsWith<IllegalArgumentException> { mcp.fetchEpisodeVideo("S05E12", "dropbox:2001:id:404", true) }.message!!,
            "list_episode_video_sources",
        )

        dropbox.put("2001", "/Season 5/S05E12/S05E12 v2.mp4", video("S05E12 v2"))
        uploads.holding = true
        val v2 = mcp.listEpisodeVideoSources("S05E12").sources.single { it.name == "S05E12 v2.mp4" }
        val again = mcp.fetchEpisodeVideo("S05E12", v2.ref, true)
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.fetchEpisodeVideo("S05E12", null, true) }.message!!, "being fetched already")
        uploads.holding = false
        assertEquals(MediaImportStatus.DONE, ended(again.id).status)
        val full = media.findByEpisodeIdAndKind(checkNotNull(episode.id), MediaKind.FULL_VIDEO).single()
        assertEquals(ended(again.id).mediaId, full.id)
    }

    @Test
    fun `cancelling a fetch stops it, and the episode gets no video`() {
        signedInAs("ana")
        val episode = episode("S05E13")
        uploads.holding = true
        val started = mcp.fetchEpisodeVideo("S05E13", null, null)
        until("fetching") { jobs.findByIdOrNull(started.id)?.status == MediaImportStatus.FETCHING }

        mcp.cancelMediaImport(started.id)
        assertEquals(MediaImportStatus.CANCELLED, ended(started.id).status)
        uploads.holding = false
        Thread.sleep(300)
        assertEquals(emptyList(), media.findByEpisodeIdAndKind(checkNotNull(episode.id), MediaKind.FULL_VIDEO))
        assertEquals(listOf(MediaImportStatus.CANCELLED), mcp.listMediaImports(null, "S05E13", null).map { it.status })
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.cancelMediaImport(started.id) }.message!!, "cancelled already")
    }

    @Test
    fun `gets an episode ready for clips, fetching its video and transcribing it by Soniox`() {
        signedInAs("ana")
        episode("S05E14")
        assertContains(
            assertFailsWith<IllegalArgumentException> { clipsMCP.createClip("S05E14", "0-1", null, null, null, null, null, null, null, null, null, null, null, null, false) }.message!!,
            "prepare_episode_for_clips",
        )

        val preparing = mcp.prepareEpisodeForClips("S05E14", null, null, null)
        assertFalse(preparing.ready)
        assertEquals("S05E14 has no full video", preparing.missing)
        assertEquals(VideoSourceKind.DROPBOX, preparing.fetch?.source)

        val ready = client.newUntypedWorkflowStub(ClipSourceWorkflow.workflowId(preparing.episodeId))
            .getResult(30, TimeUnit.SECONDS, ClipSourceResult::class.java)
        val transcript = checkNotNull(transcripts.findByIdOrNull(UUID.fromString(ready.transcriptId)))
        assertEquals("soniox", transcript.provider)
        assertEquals(UUID.fromString(ready.mediaId), transcript.mediaId)
        assertTrue(transcript.words > 0)

        val now = mcp.prepareEpisodeForClips("S05E14", null, null, null)
        assertTrue(now.ready)
        assertNull(now.missing)
        assertEquals(transcript.id, now.transcriptId)
        assertEquals(1, speech.heard.count { it.endsWith("S05E14.mp4") })
    }

    @Test
    fun `the workflow a clip suggestion starts fetches and transcribes too, and says when there's no video`() {
        episode("S05E15")
        val workflow = client.newWorkflowStub(
            ClipSourceWorkflow::class.java,
            WorkflowOptions.newBuilder().setTaskQueue(WORKFLOWS_QUEUE).setWorkflowId("clip-source-test-${UUID.randomUUID()}").build(),
        )
        val ready = workflow.prepare(ClipSourceRequest("S05E15"))
        assertEquals(VideoSourceKind.DROPBOX, media.findByIdOrNull(UUID.fromString(ready.mediaId))?.fetchedFrom)

        episodes.saveAndFlush(Episode(title = "Brez videa", code = "S05E16"))
        val none = client.newWorkflowStub(
            ClipSourceWorkflow::class.java,
            WorkflowOptions.newBuilder().setTaskQueue(WORKFLOWS_QUEUE).setWorkflowId("clip-source-test-${UUID.randomUUID()}").build(),
        )
        val failed = assertFailsWith<WorkflowFailedException> { none.prepare(ClipSourceRequest("S05E16")) }
        assertContains(generateSequence<Throwable>(failed) { it.cause }.joinToString { it.message.orEmpty() }, "none was found in its Dropbox, Koofr, YouTube's export or Patreon")

        signedInAs("ana")
        assertContains(
            assertFailsWith<IllegalArgumentException> { mcp.prepareEpisodeForClips("S05E16", null, null, null) }.message!!,
            "S05E16 has no full video, and none was found in its Dropbox, Koofr, YouTube's export or Patreon",
        )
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

    private fun ResultActions.read(path: String): Any? = com.jayway.jsonpath.JsonPath.read(andReturn().response.contentAsString, path)

    private fun graphql(query: String, auth: RequestPostProcessor? = null): ResultActions {
        val request = post("/graphql").contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(mapOf("query" to query)))
        auth?.let(request::with)
        val actions = mvc.perform(request)
        val result = actions.andReturn()
        return (if (result.request.isAsyncStarted) mvc.perform(asyncDispatch(result)) else actions).andExpect(status().isOk)
    }

    @Test
    fun `lists sources, fetches and prepares over GraphQL, for the team`() {
        episode("S05E17")
        val sources = """{ episodeVideoSources(episode: "S05E17") { sources { kind ref name size full best why } problems } }"""
        graphql(sources).andExpect(jsonPath("$.errors[0].extensions.classification").exists()).andExpect(jsonPath("$.data.episodeVideoSources").doesNotExist())
        graphql(sources, member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(sources, reader)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.episodeVideoSources.sources[0].name").value("S05E17.mp4"))
            .andExpect(jsonPath("$.data.episodeVideoSources.sources[0].best").value(true))

        val fetch = """mutation { fetchEpisodeVideo(episode: "S05E17") { id status source name episode { code } requestedBy } }"""
        graphql(fetch, reader).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(fetch, member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        val id = graphql(fetch, writer)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.fetchEpisodeVideo.source").value("DROPBOX"))
            .andExpect(jsonPath("$.data.fetchEpisodeVideo.episode.code").value("S05E17"))
            .andExpect(jsonPath("$.data.fetchEpisodeVideo.requestedBy").value("bojan"))
            .read("$.data.fetchEpisodeVideo.id") as String
        assertEquals(MediaImportStatus.DONE, ended(UUID.fromString(id)).status)

        graphql("""{ mediaImports(episode: "S05E17") { id status percent media { name fetchedFrom kind } } }""", member)
            .andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql("""{ mediaImports(episode: "S05E17") { id status percent media { name fetchedFrom kind } } }""", reader)
            .andExpect(jsonPath("$.data.mediaImports[0].status").value("DONE"))
            .andExpect(jsonPath("$.data.mediaImports[0].media.fetchedFrom").value("DROPBOX"))
            .andExpect(jsonPath("$.data.mediaImports[0].media.kind").value("FULL_VIDEO"))

        val prepare = """mutation { prepareEpisodeForClips(episode: "S05E17") { ready preparing missing video { name } transcription { provider status } } }"""
        graphql(prepare, reader).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(prepare, writer)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.prepareEpisodeForClips.ready").value(false))
            .andExpect(jsonPath("$.data.prepareEpisodeForClips.missing").value("S05E17.mp4 has no transcript with its words"))
            .andExpect(jsonPath("$.data.prepareEpisodeForClips.transcription.provider").value("soniox"))
        until("ready") { graphql("""{ clipSource(episode: "S05E17") { ready } }""", reader).read("$.data.clipSource.ready") == true }
        graphql("""{ clipSource(episode: "S05E17") { ready } }""", member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
    }
}
