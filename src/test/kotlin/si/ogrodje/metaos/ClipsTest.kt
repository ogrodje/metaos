package si.ogrodje.metaos

import io.temporal.activity.Activity
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.failure.ApplicationFailure
import io.temporal.spring.boot.ActivityImpl
import org.hamcrest.Matchers.anyOf
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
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
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The clipper as its worker of clips' activities, for a bucket in memory: it finds two camera angles, and renders what
 * it's asked to as ffprobe's answers (MediaFilesTest's FakeProbe reads them), with a check each; while [holding], it
 * heartbeats how far it is and waits; it refuses with [refuse], and fails [failures] times first
 */
@ActivityImpl(taskQueues = [CLIPPER_QUEUE])
class FakeClipper(private val storage: FakeStorage) : ClipperActivities {
    val renders = CopyOnWriteArrayList<RenderRequest>()
    val analyses = CopyOnWriteArrayList<CameraAnalysisRequest>()
    @Volatile var holding = false
    @Volatile var refuse: String? = null
    @Volatile var failures = 0

    // Where an upload MetaOS signed goes
    private fun send(upload: Upload, contentType: String, content: String) {
        storage.upload(URI(upload.url).path.removePrefix("/${storage.bucket}/"), contentType, content.byteInputStream(), overwrite = false)
    }

    override fun analyseCameras(request: CameraAnalysisRequest): CameraAnalysisResult {
        analyses += request
        send(request.sheet, "image/jpeg", "sheet")
        return CameraAnalysisResult(
            1920, 1080, listOf(
                CameraAngle(
                    "A1", 0.7, listOf(0.1, 0.2), listOf(
                        Seat(1, 0.1, 0.2, 0.1, 0.2, speaker = "1", confidence = 0.9),
                        Seat(2, 0.6, 0.2, 0.1, 0.2, speaker = "2", confidence = 0.8),
                    )
                ),
                CameraAngle("A2", 0.3, listOf(0.5, 0.5), listOf(Seat(1, 0.4, 0.2, 0.2, 0.3, speaker = "2", confidence = 0.7))),
            )
        )
    }

    override fun render(request: RenderRequest): RenderResult {
        renders += request
        refuse?.let { throw ApplicationFailure.newNonRetryableFailure(it, CLIPPER_REFUSED) }
        if (failures > 0) {
            failures--
            throw IllegalStateException("The bucket didn't answer")
        }
        Activity.getExecutionContext().heartbeat(RenderProgress(43, "encode"))
        while (holding) Thread.sleep(20)
        val preview = request.quality == "PREVIEW"
        val formats = request.outputs.map { output ->
            val (width, height) = when (output.format) {
                "VERTICAL" -> 1080 to 1920
                else -> 1080 to 1080
            }.let { (w, h) -> if (preview) w / 2 to h / 2 else w to h }
            val video = videoJson(width, height, 30.0)
            send(output.video, "video/mp4", video)
            output.grid?.let { send(it, "image/jpeg", "grid") }
            output.cover?.let { send(it, "image/jpeg", "cover") }
            FormatResult(
                output.format, width, height, video.length.toLong(),
                listOf(ClipCheck("face", "ISSUE", 3.5, "The headline covers a face in ${output.format}")),
            )
        }
        return RenderResult(30.0, formats)
    }
}

@SpringBootTest(
    properties = [
        "metaos.storage.bucket=ogrodje-metaos-test",
        // Temporal in memory, MetaOS its worker, and the clipper's
        "spring.temporal.test-server.enabled=true",
        "metaos.clips.progress-every=100ms",
        "metaos.clips.cameras-every=100ms",
        "metaos.clips.retry-after=100ms",
        "metaos.slots.clipper=1",
        "metaos.slots.check-every=200ms",
    ]
)
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, ImagesTest.Config::class, MediaFilesTest.Config::class, ClipsTest.Config::class)
class ClipsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val episodes: EpisodesRepository,
    private val people: PeopleRepository,
    private val episodePeople: EpisodePeopleRepository,
    private val media: MediaFilesRepository,
    private val transcripts: TranscriptsRepository,
    private val texts: TranscriptTextsRepository,
    private val clipsRepository: ClipsRepository,
    private val activities: ClipActivitiesImpl,
    private val transactions: PlatformTransactionManager,
    private val jdbc: JdbcTemplate,
    private val analyses: ClipAnalysesRepository,
    private val storage: Storage,
    private val jsonMapper: JsonMapper,
    private val mcp: ClipsMCP,
    private val clips: Clips,
    private val clipper: FakeClipper,
    private val client: WorkflowClient,
    private val history: History,
) {

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun storageKey(registry: DynamicPropertyRegistry) {
            registry.add("metaos.storage.key", ::fakeServiceAccountKey)
        }
    }

    @TestConfiguration
    class Config {
        @Bean
        fun fakeClipper(storage: Storage) = FakeClipper(storage as FakeStorage)
    }

    private fun signedInAs(username: String, client: String = "claude-code") {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").subject("$username-id")
            .claim("preferred_username", username).claim("azp", client).claim("realm_access", APPROVED).build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
    }

    @AfterEach
    fun signOut() {
        SecurityContextHolder.clearContext()
        clipper.holding = false
        clipper.refuse = null
        clipper.failures = 0
    }

    private class Made(val episode: Episode, val video: MediaFile, val maja: Person, val ana: Person)

    /**
     * An episode with Maja hosting and Ana as its guest, its full video, an hour, and its transcript by Soniox: Speaker 1,
     * Maja, from 0:10, Speaker 2 from 0:16 to 0:30, then nobody till a minute in, Speaker 1 again
     */
    private fun episode(code: String, transcribed: Boolean = true): Made {
        val episode = episodes.saveAndFlush(Episode(title = "Ure, ki lažejo", code = code))
        val maja = people.saveAndFlush(Person(name = "Maja $code", email = null))
        val ana = people.saveAndFlush(Person(name = "Ana $code", email = null))
        episodePeople.saveAndFlush(EpisodePerson(episode, maja, Role.HOST))
        episodePeople.saveAndFlush(EpisodePerson(episode, ana, Role.GUEST))
        val video = file(episode, MediaKind.FULL_VIDEO, "$code.mp4")
        if (transcribed) transcript(episode, video, mapOf("1" to maja))
        return Made(episode, video, maja, ana)
    }

    private fun file(episode: Episode, kind: MediaKind, name: String, clip: Clip? = null, format: ClipFormat? = null): MediaFile = media.saveAndFlush(
        MediaFile(
            episodeId = checkNotNull(episode.id), kind = kind, title = null, name = name,
            path = "episode-media/${UUID.randomUUID()}/$name", contentType = if (kind.video) "video/mp4" else "audio/mpeg",
            size = 1000, md5 = null, crc32c = null, uploaderId = "ana-id", uploader = "ana",
            info = MediaInfo(
                duration = 3600.0, bitrate = null, container = null, videoCodec = if (kind.video) "h264" else null, videoProfile = null,
                width = null, height = null, frameRate = null, bitDepth = null, color = null, audioCodec = "aac", sampleRate = 48000,
                channels = 2, audioBitrate = null, audioTracks = 1, madeAt = null, encoder = null,
            ),
            probe = null, clipId = clip?.id, clipFormat = format,
        )
    )

    private fun words(from: Double, vararg said: String) = said.mapIndexed { i, text -> TranscriptWord(from + i, from + i + 0.8, text) }

    private fun transcript(episode: Episode, video: MediaFile, named: Map<String, Person>): Transcript {
        val segments = listOf(
            TranscriptSegment("1", 10.0, 14.8, "Zakaj so ure lažnive, gams.", words(10.0, "Zakaj", "so", "ure", "lažnive,", "gams.")),
            TranscriptSegment("2", 16.0, 29.8, "Ker ...", words(16.0, *Array(14) { "beseda$it" })),
            TranscriptSegment("1", 60.0, 62.8, "Pa še to.", words(60.0, "Pa", "še", "to.")),
        )
        val speakers = listOf("1", "2").map { label -> TranscriptSpeaker(label, named[label]?.name, named[label]?.id) }
        val transcript = transcripts.saveAndFlush(
            Transcript(
                episodeId = checkNotNull(episode.id), mediaId = checkNotNull(video.id), mediaName = video.name, language = "sl-SI",
                spokenLanguage = "sl-SI", provider = "soniox", model = "stt-async-v5", path = "transcripts/${video.id}/${UUID.randomUUID()}/transcript.json",
                rawPath = null, duration = 3600.0, segments = segments.size, words = segments.sumOf { it.words.size },
                speakers = jsonMapper.writeValueAsString(speakers), workflowId = "transcribe-${video.id}-soniox", requesterId = null, requester = null,
            )
        )
        texts.saveAndFlush(TranscriptText(checkNotNull(transcript.id), jsonMapper.writeValueAsString(TranscriptContent("soniox", "stt-async-v5", "sl-SI", segments))))
        return transcript
    }

    // Its render, to its end: how it ended, as its row says
    private fun rendered(id: UUID): Clip {
        try {
            client.newUntypedWorkflowStub(ClipRenderWorkflow.workflowId(id)).getResult(30, TimeUnit.SECONDS, Void::class.java)
        } catch (_: WorkflowFailedException) {
            // Failed or cancelled, as its row says
        }
        return checkNotNull(clipsRepository.findByIdOrNull(id))
    }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Never $what" }
            Thread.sleep(20)
        }
    }

    private fun create(code: String, pieces: String, render: Boolean = true, headline: String? = "Zakaj ure lažejo", fixes: List<String>? = null) =
        mcp.createClip(code, pieces, ClipStyle.BOLD, listOf(ClipFormat.VERTICAL, ClipFormat.SQUARE), headline, null, null, "Ure!", "ure", null, null, fixes, null, null, render)

    @Test
    fun `makes a clip, renders its previews after the cameras, then its finals as the episode's files`() {
        val made = episode("S09E60")
        signedInAs("ana")
        val asked = create("S09E60", "0:10-0:15, 0:16-0:20", fixes = listOf("gams=GaMS"))
        assertEquals("S09E60: Zakaj ure lažejo", asked.title)
        assertEquals(ClipStatus.QUEUED, asked.status)
        assertEquals(ClipQuality.PREVIEW, asked.quality)
        assertEquals(9.0, asked.seconds)

        val clip = rendered(asked.id)
        assertEquals(ClipStatus.READY, clip.status, clip.error)
        assertEquals(30.0, clip.duration)
        assertNull(clip.percent)

        // The cameras first, once, with who spoke when
        val analysis = checkNotNull(analyses.findByMediaId(checkNotNull(made.video.id)))
        assertEquals(CameraAnalysisStatus.DONE, analysis.status)
        assertEquals(1, clipper.analyses.count { it.mediaId == made.video.id.toString() })
        assertEquals(listOf(SpeakerTurn("1", 10.0, 14.8), SpeakerTurn("2", 16.0, 29.8), SpeakerTurn("1", 60.0, 62.8)),
            clipper.analyses.last { it.mediaId == made.video.id.toString() }.turns)
        assertNotNull(storage.file(checkNotNull(analysis.sheetPath)))

        // What the clipper was asked: the words from 2 s before its pieces to 2 s after them, unfixed, by their
        // speakers, its seats with their people
        val request = clipper.renders.last { it.clipId == asked.id.toString() }
        assertEquals("PREVIEW", request.quality)
        assertEquals(
            listOf("Zakaj", "so", "ure", "lažnive,", "gams.", "beseda0", "beseda1", "beseda2", "beseda3", "beseda4", "beseda5"),
            request.words.map { it.text },
        )
        assertEquals(listOf("1", "1", "1", "1", "1", "2", "2", "2", "2", "2", "2"), request.words.map { it.speaker })
        // What the clip says is only what's in its pieces
        assertEquals(9, clips.words(clipsRepository.findById(asked.id).get()).size)
        assertEquals(listOf(listOf(10.0, 15.0), listOf(16.0, 20.0)), request.spec.pieces)
        assertEquals("BOLD", request.spec.style)
        assertEquals(Sticker("Ure!", "ure"), request.spec.sticker)
        assertEquals(mapOf("gams" to "GaMS"), request.spec.fixes)
        assertEquals(EpisodeInfo("S09E60", "Ure, ki lažejo", null, mapOf("1" to "Maja S09E60")), request.episode)
        val seats = request.angles.single { it.id == "A1" }.seats
        assertEquals(made.maja.id.toString(), seats.single { it.speaker == "1" }.personId)
        assertNull(seats.single { it.speaker == "2" }.personId)
        assertEquals(listOf("VERTICAL", "SQUARE"), request.outputs.map { it.format })
        assertContains(request.outputs.first().video.url, "clips/${asked.id}/${clip.renderId}/VERTICAL/preview.mp4")
        assertContains(request.sourceUrl, made.video.path)

        // Its previews, each format's, with links, and the checks
        val got = mcp.getClip(asked.id)
        assertEquals(listOf(ClipFormat.VERTICAL, ClipFormat.SQUARE), got.previews.map { it.format })
        assertEquals(540, got.previews.first().width)
        assertNotNull(got.previews.first().url)
        assertNotNull(got.previews.first().gridUrl)
        assertEquals(2, got.checks.size)
        assertEquals(ClipCheckSeverity.ISSUE, got.checks.first().severity)
        // What's said in it, fixed
        assertEquals("[0:10] Speaker 1: Zakaj so ure lažnive, GaMS.\n[0:16] Speaker 2: beseda0 beseda1 beseda2 beseda3", got.text)

        // Its finals, as a person asks: the episode's files of kind CLIP, a format each
        val final = mcp.renderClip(asked.id, true, null)
        assertEquals(ClipQuality.FINAL, final.quality)
        assertEquals(ClipStatus.READY, rendered(asked.id).status)
        val finals = media.findByEpisodeIdInOrderByUploadedAtAsc(listOf(checkNotNull(made.episode.id))).filter { it.kind == MediaKind.CLIP }
        assertEquals(setOf("S09E60-clip-zakaj-ure-lazejo-vertical.mp4", "S09E60-clip-zakaj-ure-lazejo-square.mp4"), finals.map { it.name }.toSet())
        assertTrue(finals.all { it.clipId == asked.id && it.title == "S09E60: Zakaj ure lažejo" && it.info.hasVideo })
        assertEquals(setOf(ClipFormat.VERTICAL, ClipFormat.SQUARE), finals.mapNotNull { it.clipFormat }.toSet())
        assertEquals(2, mcp.getClip(asked.id).finals.size)
        // The previews stay; no upload is left behind
        assertEquals(2, mcp.getClip(asked.id).previews.size)
        assertTrue((storage as FakeStorage).files.keys.none { it.startsWith("uploads/") })

        // Rendered again, a format replaces its final; the cameras aren't analysed again
        mcp.renderClip(asked.id, true, listOf(ClipFormat.SQUARE))
        rendered(asked.id)
        val again = media.findByEpisodeIdInOrderByUploadedAtAsc(listOf(checkNotNull(made.episode.id))).filter { it.kind == MediaKind.CLIP }
        assertEquals(2, again.size)
        assertEquals(finals.single { it.clipFormat == ClipFormat.VERTICAL }.id, again.single { it.clipFormat == ClipFormat.VERTICAL }.id)
        assertNotEquals(finals.single { it.clipFormat == ClipFormat.SQUARE }.id, again.single { it.clipFormat == ClipFormat.SQUARE }.id)
        assertEquals(1, clipper.analyses.count { it.mediaId == made.video.id.toString() })

        // The history tells what people did, not how renders went
        val told = history.of(checkNotNull(made.episode.id)).filter { it.kind == ChangeKind.CLIP }.map { it.summary }
        assertEquals(
            listOf("Made a clip of S09E60: Zakaj ure lažejo", "Rendered the finals of \"S09E60: Zakaj ure lažejo\"", "Rendered the finals of \"S09E60: Zakaj ure lažejo\""),
            told,
        )
        assertTrue(history.of(checkNotNull(made.episode.id)).any { it.summary == "Added a clip: S09E60-clip-zakaj-ure-lazejo-vertical.mp4" })
    }

    @Test
    fun `checks a clip's pieces and what's on screen, and says what's wrong`() {
        val made = episode("S09E61")
        episode("S09E62", transcribed = false)
        signedInAs("ana")
        fun refused(pieces: String, focus: String? = null, who: List<String>? = null, code: String = "S09E61") =
            assertFailsWith<IllegalArgumentException> {
                mcp.createClip(code, pieces, null, null, null, null, null, null, null, focus, who, null, null, null, false)
            }.message!!

        assertContains(refused("0:10-0:20, 0:15-0:25"), "Pieces go in order and don't overlap")
        assertContains(refused("0:20-0:10"), "A piece ends after it starts")
        assertContains(refused("1:00:00-1:00:30"), "S09E61.mp4 is 1:00:00 long, so 1:00:00-1:00:30 goes past its end")
        assertContains(refused("0:00-3:01"), "A clip is up to 3 minutes")
        assertContains(refused("0:40-0:50"), "Nobody speaks in 0:40-0:50")
        assertContains(refused("0:10-0:20", focus = "Speaker 3"), "has no Speaker 3; it has Speaker 1, Speaker 2")
        assertContains(refused("0:10-0:20", who = listOf("0:10-0:12=${UUID.randomUUID()}")), "isn't on S09E61")
        assertContains(refused("0:10"), "\"0:10\" isn't a piece")
        assertContains(refused("0:10-0:20", code = "S09E62"), "S09E62.mp4 has no transcript with its words")
        assertContains(
            assertFailsWith<IllegalArgumentException> {
                mcp.createClip("S09E61", "0:10-0:20", null, null, null, null, null, null, null, null, null, listOf("gams"), null, null, false)
            }.message!!,
            "\"gams\" isn't a fix",
        )
        val audio = file(made.episode, MediaKind.FULL_AUDIO, "S09E61.mp3")
        assertContains(
            assertFailsWith<IllegalArgumentException> {
                mcp.createClip("S09E61", "0:10-0:20", null, null, null, null, audio.id, null, null, null, null, null, null, null, false)
            }.message!!,
            "is audio",
        )

        // A draft, by default its episode's code and title, who's on screen as asked
        val draft = mcp.createClip(
            "S09E61", "10-20.5", null, null, null, null, null, null, null, "Speaker 2", listOf("0:16-0:18=${made.maja.id}"), null, 0.0, false, false,
        )
        assertEquals(ClipStatus.DRAFT, draft.status)
        assertEquals("S09E61: Ure, ki lažejo", draft.title)
        assertEquals("0:10-0:20.5", draft.pieces)
        assertEquals("2", draft.spec.focus)
        assertNull(draft.spec.tight)
        assertEquals(false, draft.spec.endCard)
        assertEquals(listOf(ClipWho(16.0, 18.0, made.maja.id, null)), draft.spec.who)

        // Changed: what's given, the rest as it was; a title emptied goes back to its code and headline
        val changed = mcp.updateClip(draft.id, "", "0:16-0:25", null, listOf(ClipFormat.SQUARE), "Ker", null, null, "", null, null, 0.3, null)
        assertEquals("S09E61: Ker", changed.title)
        assertEquals(ClipStatus.DRAFT, changed.status)
        assertEquals(listOf(ClipPiece(16.0, 25.0)), changed.spec.pieces)
        assertEquals(listOf(ClipFormat.SQUARE), changed.spec.formats)
        assertNull(changed.spec.focus)
        assertEquals(0.3, changed.spec.tight)
        assertEquals(1, changed.spec.who.size)
        assertEquals(ClipStyle.CHILL, mcp.listClips("S09E61", "draft", null, null, null).single().spec.style)
        assertEquals(emptyList(), mcp.listClips("S09E61", null, ClipStyle.BOLD, null, null))

        val told = history.of(checkNotNull(made.episode.id)).filter { it.kind == ChangeKind.CLIP }
        assertEquals("Changed the clip \"S09E61: Ker\"", told.last().summary)
        assertEquals(listOf("Title", "Range", "Formats", "Headline", "Focus", "Pauses"), told.last().fields.map { it.field })
        assertEquals("0:10-0:20.5", told.last().fields.single { it.field == "Range" }.from)
    }

    @Test
    fun `waits its turn at the clipper, says its place in line and how far it is, and cancels`() {
        episode("S09E63")
        signedInAs("ana")
        val first = create("S09E63", "0:10-0:15")
        assertEquals(ClipStatus.READY, rendered(first.id).status)
        val previews = mcp.getClip(first.id).previews.map { it.url }

        clipper.holding = true
        mcp.renderClip(first.id, false, null)
        until("rendered") { mcp.getClip(first.id).percent == 40 }
        assertEquals(ClipStatus.RENDERING, mcp.getClip(first.id).status)
        // The same render asked for again is that one; finals wait for it
        assertEquals(ClipStatus.RENDERING, mcp.renderClip(first.id, false, null).status)
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.renderClip(first.id, true, null) }.message!!, "is rendering its previews")
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.updateClip(first.id, "Ne", null, null, null, null, null, null, null, null, null, null, null) }.message!!, "is rendering")

        val second = create("S09E63", "0:16-0:20")
        until("waiting") { mcp.getClip(second.id).queued == 1 }
        assertEquals(ClipStatus.QUEUED, mcp.getClip(second.id).status)
        assertEquals(listOf(second.id), mcp.listClips("S09E63", "queued", null, null, null).map { it.id })

        mcp.cancelClip(second.id)
        assertEquals(ClipStatus.CANCELLED, rendered(second.id).status)
        mcp.cancelClip(first.id)
        val cancelled = rendered(first.id)
        assertEquals(ClipStatus.CANCELLED, cancelled.status)
        assertNull(cancelled.percent)
        // It keeps the previews it had; the other was never rendered
        assertEquals(previews, mcp.getClip(first.id).previews.map { it.url })
        clipper.holding = false
        assertTrue(clipper.renders.none { it.clipId == second.id.toString() })
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.cancelClip(first.id) }.message!!, "isn't rendering")
    }

    @Test
    fun `tries the clipper again when it fails, not when it refuses`() {
        episode("S09E64")
        signedInAs("ana")
        clipper.failures = 1
        val tried = create("S09E64", "0:10-0:15")
        assertEquals(ClipStatus.READY, rendered(tried.id).status)
        val requests = clipper.renders.filter { it.clipId == tried.id.toString() }
        assertEquals(2, requests.size)
        // Each try sends what it makes to uploads of its own
        assertNotEquals(requests[0].outputs[0].video.url, requests[1].outputs[0].video.url)

        clipper.refuse = "No words in the pieces"
        mcp.renderClip(tried.id, false, null)
        val refused = rendered(tried.id)
        assertEquals(ClipStatus.FAILED, refused.status)
        assertEquals("No words in the pieces", refused.error)
        assertEquals(3, clipper.renders.count { it.clipId == tried.id.toString() })
    }

    @Test
    fun `keeps MetaOS's agents from rendering finals`() {
        episode("S09E65")
        signedInAs("ana")
        val draft = create("S09E65", "0:10-0:15", render = false)

        // Nor do they send clips to YouTube (YouTubeTest)
        signedInAs("service-account-metaos-agents", client = AGENTS_CLIENT)
        assertContains(assertFailsWith<AccessDeniedException> { mcp.renderClip(draft.id, true, null) }.message!!, "a person does")
        // Previews they may
        assertEquals(ClipStatus.QUEUED, mcp.renderClip(draft.id, false, null).status)
        assertEquals(ClipStatus.READY, rendered(draft.id).status)
    }

    @Test
    fun `a render update racing removal cannot bring the clip back`() {
        episode("S09E69")
        signedInAs("ana")
        val id = create("S09E69", "0:10-0:15", render = false).id
        // Stand in for a running render so we control exactly when its last update arrives.
        jdbc.update("update clips set status = 'RENDERING' where id = ?", id)
        Executors.newSingleThreadExecutor().use { pool ->
            val update = TransactionTemplate(transactions).execute {
                clips.remove(id)
                val pending = pool.submit { activities.markClip(id, ClipStatus.FAILED, "render failed") }
                until("the render waits for the removal to commit") {
                    jdbc.queryForObject(
                        "select exists (select from pg_stat_activity where pg_backend_pid() = any(pg_blocking_pids(pid)))",
                        Boolean::class.java,
                    ) == true
                }
                pending
            }!!
            update.get(10, TimeUnit.SECONDS)
        }
        val removed = checkNotNull(clipsRepository.findByIdOrNull(id))
        assertNotNull(removed.deletedAt)
        assertEquals(ClipStatus.CANCELLED, removed.status)
    }

    @Test
    fun `removes a clip, whose finals stay the episode's files`() {
        val made = episode("S09E66")
        signedInAs("ana")
        val draft = create("S09E66", "0:10-0:15", render = false)
        val clip = checkNotNull(clipsRepository.findByIdOrNull(draft.id))
        file(made.episode, MediaKind.CLIP, "S09E66-clip.mp4", clip, ClipFormat.VERTICAL)

        assertEquals(listOf("S09E66-clip.mp4"), mcp.removeClip(draft.id).finalsKept)
        assertEquals(emptyList(), mcp.listClips("S09E66", null, null, null, null))
        assertFailsWith<IllegalArgumentException> { mcp.getClip(draft.id) }
        assertEquals(1, media.findByEpisodeIdInOrderByUploadedAtAsc(listOf(checkNotNull(made.episode.id))).count { it.kind == MediaKind.CLIP })
        assertEquals("Removed the clip \"S09E66: Zakaj ure lažejo\"", history.of(checkNotNull(made.episode.id)).last { it.kind == ChangeKind.CLIP }.summary)
        // Its finals aren't uploads, nor anything else
        assertFailsWith<IllegalArgumentException> { clips.update(draft.id, "Nazaj", null) }
    }

    @Test
    fun `says who sits where, which analysing again keeps`() {
        val made = episode("S09E67")
        signedInAs("ana")
        val analysis = mcp.analyseCameras("S09E67", null, null)
        until("analysed") { mcp.getEpisodeCameras("S09E67", null).status == CameraAnalysisStatus.DONE }
        val done = mcp.getEpisodeCameras("S09E67", null)
        assertEquals(analysis.id, done.id)
        assertNotNull(done.sheetUrl)
        assertEquals("Maja S09E67", done.angles.first().seats.first().person)
        // Asked again, it's the one there is
        assertEquals(done.id, mcp.analyseCameras("S09E67", null, null).id)
        assertEquals(1, clipper.analyses.count { it.mediaId == made.video.id.toString() })

        val seated = mcp.setCameraSeat(done.id, "a1", 2, made.ana.id)
        assertEquals(made.ana.id, seated.angles.first().seats[1].personId)
        assertTrue(seated.angles.first().seats[1].manual)
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.setCameraSeat(done.id, "A3", 1, null) }.message!!, "it has A1, A2")
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.setCameraSeat(done.id, "A1", 2, UUID.randomUUID()) }.message!!, "isn't on S09E67")

        mcp.analyseCameras("S09E67", null, true)
        until("analysed again") { clipper.analyses.count { it.mediaId == made.video.id.toString() } == 2 && mcp.getEpisodeCameras("S09E67", null).status == CameraAnalysisStatus.DONE }
        val again = mcp.getEpisodeCameras("S09E67", null).angles.first().seats[1]
        assertEquals(made.ana.id, again.personId)
        assertTrue(again.manual)
        assertEquals(
            "Said Ana S09E67 sits in seat 2 of A1 of S09E67.mp4",
            history.of(checkNotNull(made.episode.id)).single { it.kind == ChangeKind.CLIP }.summary,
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

    private fun graphql(query: String, auth: RequestPostProcessor? = null): ResultActions {
        val request = post("/graphql").contentType(MediaType.APPLICATION_JSON)
            .content(jsonMapper.writeValueAsString(mapOf("query" to query)))
        auth?.let(request::with)
        val actions = mvc.perform(request)
        val result = actions.andReturn()
        return (if (result.request.isAsyncStarted) mvc.perform(asyncDispatch(result)) else actions).andExpect(status().isOk)
    }

    @Test
    fun `makes, renders and lists clips over GraphQL, for the team`() {
        val made = episode("S09E68")
        episodes.saveAndFlush(made.episode.apply { status = EpisodeStatus.PUBLISHED; airedDate = LocalDate.now().minusDays(1) })
        val create = """mutation { createClip(episode: "S09E68", spec: {
            pieces: [{start: 10, end: 15}], style: CHILL, formats: [VERTICAL], headline: "Ure",
            who: [{from: 10, to: 12, person: "${made.ana.id}"}], fixes: [{word: "gams", replacement: "GaMS"}]
        }) { id title status quality spec { tight style formats who { person { name } } fixes { word replacement } } } }"""

        graphql(create, reader).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(create, member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        val id = JsonPathOf(
            graphql(create, writer)
                .andExpect(jsonPath("$.errors").doesNotExist())
                .andExpect(jsonPath("$.data.createClip.title").value("S09E68: Ure"))
                .andExpect(jsonPath("$.data.createClip.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.createClip.spec.tight").value(0.45))
                .andExpect(jsonPath("$.data.createClip.spec.who[0].person.name").value("Ana S09E68"))
                .andExpect(jsonPath("$.data.createClip.spec.fixes[0].replacement").value("GaMS"))
        ).string("$.data.createClip.id")
        assertEquals(ClipStatus.READY, rendered(UUID.fromString(id)).status)

        graphql(
            """{ clip(id: "$id") { status duration episode { code } previews { format width url gridUrl coverUrl }
                checks { format severity at message } words { text speaker } finals { id } createdBy queued percent } }""",
            reader,
        )
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.clip.status").value("READY"))
            .andExpect(jsonPath("$.data.clip.episode.code").value("S09E68"))
            .andExpect(jsonPath("$.data.clip.previews[0].format").value("VERTICAL"))
            .andExpect(jsonPath("$.data.clip.previews[0].width").value(540))
            .andExpect(jsonPath("$.data.clip.checks[0].severity").value("ISSUE"))
            .andExpect(jsonPath("$.data.clip.words[4].text").value("GaMS."))
            .andExpect(jsonPath("$.data.clip.createdBy").value("bojan"))

        // Changed: a tight that's null keeps the pauses
        graphql(
            """mutation { updateClip(id: "$id", title: "Ure lažejo", spec: { pieces: [{start: 16, end: 20}], tight: null, style: BOLD,
                formats: [VERTICAL, SQUARE] }) { title status spec { tight style formats who { from } } } }""",
            writer,
        )
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.updateClip.title").value("Ure lažejo"))
            .andExpect(jsonPath("$.data.updateClip.status").value("DRAFT"))
            .andExpect(jsonPath("$.data.updateClip.spec.tight").doesNotExist())
            .andExpect(jsonPath("$.data.updateClip.spec.formats.length()").value(2))
        graphql("""mutation { updateClip(id: "$id", spec: { pieces: [{start: 40, end: 50}], style: BOLD, formats: [VERTICAL] }) { id } }""", writer)
            .andExpect(jsonPath("$.errors[0].message").value(org.hamcrest.Matchers.containsString("Nobody speaks")))

        graphql("""{ clips(statuses: [DRAFT], style: BOLD) { id } }""", reader).andExpect(jsonPath("$.data.clips[0].id").value(id))
        graphql("""{ clips(episode: "${made.episode.id}") { id } }""", reader).andExpect(jsonPath("$.data.clips.length()").value(1))
        graphql("""{ clips { id } }""", member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql("""{ clips { id } }""").andExpect(jsonPath("$.errors[0].extensions.classification", anyOf(equalTo("UNAUTHORIZED"), equalTo("FORBIDDEN"))))
        // An episode's clips are the team's
        graphql("""{ episode(ref: "S09E68") { clips { id } } }""", reader).andExpect(jsonPath("$.data.episode.clips.length()").value(1))
        graphql("""{ episode(ref: "S09E68") { clips { id } } }""", member).andExpect(jsonPath("$.data.episode.clips.length()").value(0))
        graphql("""{ episode(ref: "S09E68") { clips { id } } }""").andExpect(jsonPath("$.data.episode.clips.length()").value(0))

        graphql("""mutation { renderClip(id: "$id", formats: [SQUARE]) { status quality } }""", writer)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.renderClip.quality").value("PREVIEW"))
        assertEquals(ClipStatus.READY, rendered(UUID.fromString(id)).status)
        graphql("""{ cameraAnalysis(media: "${made.video.id}") { status angles { id seats { id speaker person { name } manual } } sheetUrl } }""", reader)
            .andExpect(jsonPath("$.data.cameraAnalysis.status").value("DONE"))
            .andExpect(jsonPath("$.data.cameraAnalysis.angles[0].seats[0].person.name").value("Maja S09E68"))
        graphql("""mutation { setCameraSeat(analysis: "${analyses.findByMediaId(checkNotNull(made.video.id))!!.id}", angle: "A2", seat: 1, person: "${made.ana.id}") { angles { seats { person { name } manual } } } }""", writer)
            .andExpect(jsonPath("$.data.setCameraSeat.angles[1].seats[0].person.name").value("Ana S09E68"))

        graphql("""mutation { removeClip(id: "$id") }""", writer).andExpect(jsonPath("$.data.removeClip").value(id))
        graphql("""{ clip(id: "$id") { id } }""", reader).andExpect(jsonPath("$.data.clip").doesNotExist())
        // Clips' files are rendered, not uploaded
        graphql("""mutation { mediaUpload(ref: "S09E68", kind: CLIP, contentType: "video/mp4", size: 1000) { id } }""", writer)
            .andExpect(jsonPath("$.errors[0].message").value(org.hamcrest.Matchers.containsString("render_clip")))
    }

    private class JsonPathOf(private val actions: ResultActions) {
        fun string(path: String): String = com.jayway.jsonpath.JsonPath.read(actions.andReturn().response.contentAsString, path)
    }
}
