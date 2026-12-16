package si.ogrodje.metaos

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import io.temporal.activity.ActivityOptions
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.common.RetryOptions
import io.temporal.failure.ApplicationFailure
import io.temporal.spring.boot.ActivityImpl
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.workflow.Workflow
import org.hamcrest.Matchers.anyOf
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.MediaType
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.annotation.DirtiesContext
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
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The stand-ins' task queues: the agent's and the preparation's, MetaOS's own workflows being on WORKFLOWS_QUEUE
const val FAKE_AGENTS_QUEUE = "clip-suggest-test-agents"
const val FAKE_SOURCES_QUEUE = "clip-suggest-test-sources"

/** What the stand-in agent answers, or why it fails */
data class FakeAgentReply(val text: String? = null, val model: String? = null, val refuse: String? = null)

@ActivityInterface
interface FakeAgentActivities {
    @ActivityMethod(name = "FakeAgentAnswer")
    fun answer(task: AgentTask): FakeAgentReply

    @ActivityMethod(name = "FakeAgentHolding")
    fun holding(): Boolean

    @ActivityMethod(name = "FakeSourcePrepare")
    fun prepare(request: ClipSourceRequest): ClipSourceResult
}

private val FAKE_CALLS: ActivityOptions = ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofSeconds(30))
    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
    .build()

/**
 * An agent, as MetaOS's are (Agents.kt), at its turn among the agents, but answering what [FakeAgent] says rather than
 * asking a model; it holds on while [FakeAgent.holding]
 */
@WorkflowImpl(taskQueues = [FAKE_AGENTS_QUEUE])
class FakeAgentWorkflowImpl : AgentWorkflow {
    private val granted = mutableSetOf<String>()

    override fun granted(resource: String) {
        granted += resource
    }

    override fun run(task: AgentTask): AgentAnswer = withSlot(AGENTS_SLOTS, granted) {
        val agent = Workflow.newActivityStub(FakeAgentActivities::class.java, FAKE_CALLS)
        // Held on timers and calls a cancel doesn't cancel (awaitWithin), which ends the wait at once: Temporal's test
        // server refuses to cancel a timer that fired meanwhile, and the agent was stuck, holding its turn
        while (holding(agent)) awaitWithin(Duration.ofMillis(50)) { false }
        val reply = agent.answer(task)
        reply.refuse?.let { throw ApplicationFailure.newNonRetryableFailure(it, "AgentRefused") }
        AgentAnswer(checkNotNull(reply.text), reply.model)
    }

    private fun holding(agent: FakeAgentActivities): Boolean {
        var holding = false
        Workflow.newDetachedCancellationScope { holding = agent.holding() }.run()
        return holding
    }
}

/** An episode's preparation (ClipSource.kt), which makes what [FakeAgent.prepare] does */
@WorkflowImpl(taskQueues = [FAKE_SOURCES_QUEUE])
class FakeClipSourceWorkflowImpl : ClipSourceWorkflow {
    override fun prepare(request: ClipSourceRequest): ClipSourceResult =
        Workflow.newActivityStub(FakeAgentActivities::class.java, FAKE_CALLS).prepare(request)
}

@ActivityImpl(taskQueues = [FAKE_AGENTS_QUEUE, FAKE_SOURCES_QUEUE])
class FakeAgent : FakeAgentActivities {
    val tasks = CopyOnWriteArrayList<AgentTask>()
    val prepared = CopyOnWriteArrayList<ClipSourceRequest>()
    @Volatile var reply = FakeAgentReply()
    @Volatile var hold = false
    @Volatile var preparing: ((ClipSourceRequest) -> ClipSourceResult)? = null

    override fun answer(task: AgentTask): FakeAgentReply {
        tasks += task
        return reply
    }

    override fun holding(): Boolean = hold

    override fun prepare(request: ClipSourceRequest): ClipSourceResult {
        prepared += request
        return checkNotNull(preparing) { "Nothing to prepare" }(request)
    }
}

/**
 * Finding moments (ClipSuggestions.kt): its workflow in Temporal's test server, with a stand-in agent and preparation on
 * queues of their own, and the clipper's stand-in rendering the suggestions' previews (ClipsTest)
 */
@SpringBootTest(
    properties = [
        "metaos.storage.bucket=ogrodje-metaos-test",
        "spring.temporal.test-server.enabled=true",
        // Agents on, though nothing asks a model nor signs in: the agent is a stand-in
        "spring.ai.openai.api-key=test",
        "spring.security.oauth2.client.registration.metaos-agents.client-secret=test",
        "metaos.clips.suggest.agents-queue=$FAKE_AGENTS_QUEUE",
        "metaos.clips.suggest.sources-queue=$FAKE_SOURCES_QUEUE",
        "metaos.clips.suggest.check-every=50ms",
        "metaos.clips.progress-every=100ms",
        "metaos.clips.cameras-every=100ms",
        "metaos.clips.retry-after=100ms",
        "metaos.slots.clipper=1",
        "metaos.slots.check-every=200ms",
    ]
)
@AutoConfigureMockMvc
@Import(
    TestcontainersConfig::class, ImagesTest.Config::class, MediaFilesTest.Config::class, ClipsTest.Config::class,
    ClipSuggestionsTest.Config::class,
)
// Its context is its own, as no other test turns agents on: closed once it's done, rather than kept beside the others
// in its JVM's 512 MB, where YouTubeTest's uploads in memory then ran out of it
@DirtiesContext
class ClipSuggestionsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val episodes: EpisodesRepository,
    private val people: PeopleRepository,
    private val episodePeople: EpisodePeopleRepository,
    private val media: MediaFilesRepository,
    private val transcripts: TranscriptsRepository,
    private val texts: TranscriptTextsRepository,
    private val clipsRepository: ClipsRepository,
    private val runs: ClipSuggestionRunsRepository,
    private val jsonMapper: JsonMapper,
    private val clipsMcp: ClipsMCP,
    private val mcp: ClipSuggestionsMCP,
    private val clips: Clips,
    private val suggestions: ClipSuggestions,
    private val transcriptions: Transcriptions,
    private val agent: FakeAgent,
    private val client: WorkflowClient,
    private val clients: ObjectProvider<WorkflowClient>,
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
        fun fakeAgent() = FakeAgent()
    }

    @AfterEach
    fun reset() {
        SecurityContextHolder.clearContext()
        agent.hold = false
        agent.reply = FakeAgentReply()
        agent.preparing = null
        agent.tasks.clear()
        agent.prepared.clear()
    }

    private fun signedInAs(username: String, client: String = "claude-code") {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").subject("$username-id")
            .claim("preferred_username", username).claim("azp", client).claim("realm_access", APPROVED).build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
    }

    private class Made(val episode: Episode, val video: MediaFile?)

    /** An episode with Maja hosting and Ana as its guest, and, [transcribed], its full video, an hour, and its transcript */
    private fun episode(code: String, transcribed: Boolean = true): Made {
        val episode = episodes.saveAndFlush(Episode(title = "Ure, ki lažejo", code = code))
        val maja = people.saveAndFlush(Person(name = "Maja $code", email = null))
        val ana = people.saveAndFlush(Person(name = "Ana $code", email = null))
        episodePeople.saveAndFlush(EpisodePerson(episode, maja, Role.HOST))
        episodePeople.saveAndFlush(EpisodePerson(episode, ana, Role.GUEST))
        if (!transcribed) return Made(episode, null)
        val video = video(episode)
        transcript(episode, video)
        return Made(episode, video)
    }

    private fun video(episode: Episode): MediaFile {
        val name = "${episode.code}.mp4"
        return media.saveAndFlush(
            MediaFile(
                episodeId = checkNotNull(episode.id), kind = MediaKind.FULL_VIDEO, title = null, name = name,
                path = "episode-media/${UUID.randomUUID()}/$name", contentType = "video/mp4",
                size = 1000, md5 = null, crc32c = null, uploaderId = "ana-id", uploader = "ana",
                info = MediaInfo(
                    duration = 3600.0, bitrate = null, container = null, videoCodec = "h264", videoProfile = null,
                    width = null, height = null, frameRate = null, bitDepth = null, color = null, audioCodec = "aac",
                    sampleRate = 48000, channels = 2, audioBitrate = null, audioTracks = 1, madeAt = null, encoder = null,
                ),
                probe = null,
            )
        )
    }

    /** Speakers 1 and 2 taking turns from 0:10, 18 words each, a word a second, a turn every 20 s, to 5:00 */
    private fun transcript(episode: Episode, video: MediaFile): Transcript {
        val segments = (0 until 15).map { turn ->
            val from = 10.0 + 20 * turn
            val words = (0 until 18).map { TranscriptWord(from + it, from + it + 0.8, "w${(from + it).toInt()}") }
            TranscriptSegment(if (turn % 2 == 0) "1" else "2", from, from + 17.8, words.joinToString(" ") { it.text }, words)
        }
        val speakers = listOf(TranscriptSpeaker("1", "Maja"), TranscriptSpeaker("2", "Ana"))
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

    /** What the agent answers: these moments, each start, end and rank, as a model writes them, in a sentence */
    private fun answering(vararg moments: Triple<Double, Double, Int>, model: String = "fake/sonnet") {
        val json = jsonMapper.writeValueAsString(
            mapOf(
                "moments" to moments.map { (start, end, rank) ->
                    mapOf(
                        "start" to start, "end" to end, "rank" to rank, "headline" to "Trenutek $rank", "style" to "BOLD",
                        "sticker" to "Res?", "stickerWord" to "w${start.toInt() + 5}", "focus" to "Speaker 2",
                        "score" to 100 - rank, "reason" to "Ker je $rank.",
                    )
                }
            )
        )
        agent.reply = FakeAgentReply(json, model)
    }

    // A run's workflow, to its end, then its row
    private fun finished(run: UUID): ClipSuggestionRun {
        val workflowId = checkNotNull(runs.findByIdOrNull(run)).workflowId
        try {
            client.newUntypedWorkflowStub(workflowId).getResult(30, TimeUnit.SECONDS, SuggestionsFound::class.java)
        } catch (_: WorkflowFailedException) {
            // Failed or cancelled, as its row says
        }
        return checkNotNull(runs.findByIdOrNull(run))
    }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Never $what" }
            Thread.sleep(20)
        }
    }

    private fun told(episode: Episode) = history.of(checkNotNull(episode.id)).filter { it.kind == ChangeKind.CLIP }.map { it.summary }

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

    private fun ResultActions.string(path: String): String =
        com.jayway.jsonpath.JsonPath.read(andReturn().response.contentAsString, path)

    @Test
    fun `an agent's best moments are suggested clips, cut at the transcript's words, with their previews`() {
        val made = episode("S09E70")
        val video = checkNotNull(made.video)
        answering(
            Triple(29.6, 60.3, 1),
            // The same moment, more or less
            Triple(31.0, 58.0, 2),
            Triple(110.0, 140.0, 3),
            // Too short, and past the video's end
            Triple(100.0, 102.0, 4),
            Triple(5000.0, 5030.0, 4),
            Triple(250.0, 275.0, 5),
            Triple(170.0, 195.0, 6),
        )
        agent.hold = true

        // A member, and someone who only reads, may not
        val suggest = """mutation { suggestClips(episode: "S09E70", count: 3, notes: "Kratki, smešni") { id status count notes mediaName requestedBy } }"""
        graphql(suggest, member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(suggest, reader).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        val asked = graphql(suggest, writer)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.suggestClips.status").value("QUEUED"))
            .andExpect(jsonPath("$.data.suggestClips.count").value(3))
            .andExpect(jsonPath("$.data.suggestClips.mediaName").value("S09E70.mp4"))
            .andExpect(jsonPath("$.data.suggestClips.requestedBy").value("bojan"))
        val id = UUID.fromString(asked.string("$.data.suggestClips.id"))

        // One a video at a time
        signedInAs("bojan")
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.suggestClips("S09E70", null, null, null) }.message!!, "already")
        // RUNNING once the agent has its turn
        until("the agent's turn") { runs.findByIdOrNull(id)?.status == ClipSuggestionStatus.RUNNING }
        assertNotNull(checkNotNull(runs.findByIdOrNull(id)).startedAt)
        agent.hold = false

        val run = finished(id)
        assertEquals(ClipSuggestionStatus.DONE, run.status)
        assertEquals(3, run.found)
        assertEquals("fake/sonnet", run.model)
        assertEquals(video.id, run.mediaId)
        assertNotNull(run.transcriptId)

        // The agent was asked for two more than are kept, with what it may use, what to answer and the team's notes
        val task = agent.tasks.single()
        assertEquals(listOf("get_episode", "get_episode_transcript", "list_clips"), task.tools)
        assertNotNull(task.answer)
        assertContains(task.prompt, "Find the 5 best moments")
        assertContains(task.prompt, "Kratki, smešni")
        assertContains(task.prompt, "media \"${video.id}\" and provider \"soniox\"")

        // The best three that hold up, ranked again, cut at the words, by the one who asked
        val suggested = clips.list(ClipStatus.entries, null, made.episode.id, 50, suggested = true).sortedBy { clips.suggestion(it)?.rank }
        assertEquals(listOf(1, 2, 3), suggested.map { checkNotNull(clips.suggestion(it)).rank })
        assertEquals(
            listOf(listOf(ClipPiece(30.0, 60.8)), listOf(ClipPiece(110.0, 139.8)), listOf(ClipPiece(250.0, 274.8))),
            suggested.map { clips.spec(it).pieces },
        )
        val best = suggested.first()
        val spec = clips.spec(best)
        assertEquals("Trenutek 1", spec.headline)
        assertEquals(ClipStyle.BOLD, spec.style)
        assertEquals(ClipSticker("Res?", "w34"), spec.sticker)
        assertEquals("2", spec.focus)
        assertEquals(ClipSuggestionData(id, 1, "Ker je 1.", 99), clips.suggestion(best))
        assertEquals("bojan-id", best.creatorId)
        assertEquals(video.id, best.mediaId)
        // Not among the clips people made
        assertTrue(clips.list(ClipStatus.entries, null, made.episode.id, 50, suggested = false).isEmpty())

        // Their previews render, as any clip's do, and they're still suggestions
        until("the previews render") {
            clipsRepository.findByMediaId(checkNotNull(video.id)).all { it.status == ClipStatus.READY && it.quality == ClipQuality.PREVIEW }
        }
        assertTrue(clipsRepository.findByMediaId(checkNotNull(video.id)).all { it.isSuggestion })

        // Over GraphQL, for the team
        graphql(
            """{ clips(episode: "${made.episode.id}", suggested: true) { title suggestion { rank reason score runId accepted } } }""", reader,
        )
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.clips.length()").value(3))
            .andExpect(jsonPath("$.data.clips[?(@.suggestion.rank == 1)].suggestion.reason").value("Ker je 1."))
            .andExpect(jsonPath("$.data.clips[?(@.suggestion.rank == 1)].suggestion.accepted").value(false))
        graphql("""{ episode(ref: "S09E70") { clipSuggestionRuns { id status found model mediaName requestedBy episode { code } } } }""", reader)
            .andExpect(jsonPath("$.data.episode.clipSuggestionRuns[0].status").value("DONE"))
            .andExpect(jsonPath("$.data.episode.clipSuggestionRuns[0].found").value(3))
            .andExpect(jsonPath("$.data.episode.clipSuggestionRuns[0].episode.code").value("S09E70"))
        // Released, the episode is anyone's, its runs the team's
        episodes.saveAndFlush(made.episode.apply { status = EpisodeStatus.PUBLISHED; airedDate = LocalDate.now().minusDays(1) })
        graphql("""{ episode(ref: "S09E70") { clipSuggestionRuns { id } } }""", member)
            .andExpect(jsonPath("$.data.episode.clipSuggestionRuns.length()").value(0))
        graphql("""{ episode(ref: "S09E70") { clipSuggestionRuns { id } } }""")
            .andExpect(jsonPath("$.data.episode.clipSuggestionRuns.length()").value(0))
        graphql("""{ clipSuggestionRuns(episode: "${made.episode.id}", statuses: [DONE]) { id } }""", reader)
            .andExpect(jsonPath("$.data.clipSuggestionRuns[0].id").value(id.toString()))
        graphql("""{ clipSuggestionRuns { id } }""", member).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql("""{ clipSuggestionRun(id: "$id") { id } }""")
            .andExpect(jsonPath("$.errors[0].extensions.classification", anyOf(equalTo("UNAUTHORIZED"), equalTo("FORBIDDEN"))))
        graphql("""{ clipSuggestionRun(id: "$id") { status found } }""", reader).andExpect(jsonPath("$.data.clipSuggestionRun.found").value(3))

        // The history tells the run, not each suggestion
        assertEquals(listOf("Found 3 moments in S09E70.mp4"), told(made.episode))
        // And MCP the same
        assertEquals(ClipSuggestionStatus.DONE, mcp.getClipSuggestions(id).status)
        assertEquals(1, clipsMcp.listClips("S09E70", null, null, 20, true).count { it.suggestion?.rank == 1 })
    }

    @Test
    fun `a person accepts a suggestion or dismisses it, and the next run leaves both be`() {
        val made = episode("S09E71")
        val video = checkNotNull(made.video)
        answering(Triple(30.0, 60.0, 1), Triple(110.0, 140.0, 2))
        signedInAs("bojan")
        val first = finished(mcp.suggestClips("S09E71", null, 2, null).id)
        assertEquals(2, first.found)
        val (kept, dropped) = clips.list(ClipStatus.entries, null, made.episode.id, 50, suggested = true)
            .sortedBy { clips.suggestion(it)?.rank }.map { checkNotNull(it.id) }

        // A suggestion isn't changed or rendered whole before a person takes it
        assertContains(
            assertFailsWith<IllegalArgumentException> {
                clipsMcp.updateClip(kept, "Drugače", null, null, null, null, null, null, null, null, null, null, null)
            }.message!!,
            "accept it first",
        )
        assertFailsWith<IllegalArgumentException> { clipsMcp.renderClip(kept, true, null) }
        // Nor do MetaOS's agents take one: a person does
        signedInAs("service-account-metaos-agents", client = AGENTS_CLIENT)
        assertFailsWith<AccessDeniedException> { clipsMcp.acceptClip(kept) }

        graphql("""mutation { acceptClip(id: "$kept") { id status suggestion { rank accepted acceptedAt } } }""", member)
            .andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql("""mutation { acceptClip(id: "$kept") { id status suggestion { rank accepted acceptedAt } } }""", writer)
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.acceptClip.suggestion.rank").value(1))
            .andExpect(jsonPath("$.data.acceptClip.suggestion.accepted").value(true))
        val accepted = checkNotNull(clipsRepository.findByIdOrNull(kept))
        assertTrue(!accepted.isSuggestion && accepted.status != ClipStatus.SUGGESTED)
        // Accepting it again is the same
        signedInAs("bojan")
        assertEquals(accepted.acceptedAt, clipsMcp.acceptClip(kept).suggestion?.acceptedAt)
        // A clip like any other, changed once its preview's rendered
        until("its preview renders") { clipsRepository.findByIdOrNull(kept)?.status == ClipStatus.READY }
        assertEquals("Ure lažejo", clipsMcp.updateClip(kept, "Ure lažejo", null, null, null, null, null, null, null, null, null, null, null).title)

        // Dismissed, it goes
        clipsMcp.removeClip(dropped)
        assertEquals(listOf(kept), clipsMcp.listClips("S09E71", null, null, 20, false).map { it.id })
        assertEquals(emptyList(), clipsMcp.listClips("S09E71", null, null, 20, true))

        // The next run is told of both, and its moments that are theirs are left out
        answering(Triple(30.0, 60.0, 1), Triple(110.0, 140.0, 2), Triple(250.0, 275.0, 3))
        val second = finished(mcp.suggestClips("S09E71", video.id, 3, null).id)
        assertEquals(1, second.found)
        assertEquals(
            listOf(listOf(ClipPiece(250.0, 274.8))),
            clips.list(ClipStatus.entries, null, made.episode.id, 50, suggested = true).map { clips.spec(it).pieces },
        )
        val prompt = agent.tasks.last().prompt
        assertContains(prompt, "The video's clips so far")
        assertContains(prompt, "Moments the team turned down before")
        assertContains(prompt, clipTime(110.0))

        val told = told(made.episode)
        assertContains(told, "Found 2 moments in S09E71.mp4")
        assertContains(told, "Accepted the suggested clip \"${accepted.title}\"")
        assertTrue(told.any { it.startsWith("Dismissed the suggested clip") }, told.toString())
        assertContains(told, "Found a moment in S09E71.mp4")
    }

    @Test
    fun `an episode without a video or its transcript gets them first`() {
        val made = episode("S09E72", transcribed = false)
        answering(Triple(30.0, 60.0, 1))
        val seen = CopyOnWriteArrayList<ClipSuggestionStatus>()
        agent.preparing = { request ->
            seen += runs.findByEpisodeIdAndStatusIn(checkNotNull(made.episode.id), ClipSuggestionStatus.ON).single().status
            val video = video(made.episode)
            val transcript = transcript(made.episode, video)
            ClipSourceResult(video.id.toString(), transcript.id.toString())
        }
        signedInAs("bojan")
        val asked = mcp.suggestClips("S09E72", null, 1, null)
        assertNull(asked.media)

        val run = finished(asked.id)
        assertEquals(ClipSuggestionStatus.DONE, run.status, run.error)
        assertEquals(listOf(ClipSuggestionStatus.PREPARING), seen)
        val request = agent.prepared.single()
        assertEquals(made.episode.id.toString(), request.episodeId)
        assertEquals("bojan", request.requester)
        assertEquals("S09E72.mp4", run.mediaName)
        assertEquals(1, run.found)
    }

    @Test
    fun `cancelled, the agent stops and nothing is suggested`() {
        val made = episode("S09E73")
        answering(Triple(30.0, 60.0, 1))
        agent.hold = true
        signedInAs("bojan")
        val id = mcp.suggestClips("S09E73", null, null, null).id
        until("the agent's turn") { runs.findByIdOrNull(id)?.status == ClipSuggestionStatus.RUNNING }

        assertEquals("Cancelling: it stops in a moment", mcp.cancelClipSuggestions(id).note)
        assertEquals(ClipSuggestionStatus.CANCELLED, finished(id).status)
        val agentRun = client.newUntypedWorkflowStub(ClipSuggestionsWorkflow.agentId(id))
        until("the agent's cancelled") { agentRun.describe().status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING }
        assertEquals(WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED, agentRun.describe().status)
        assertTrue(clipsRepository.findByMediaId(checkNotNull(made.video?.id)).isEmpty())
        assertContains(assertFailsWith<IllegalArgumentException> { mcp.cancelClipSuggestions(id) }.message!!, "cancelled already")
        graphql("""mutation { cancelClipSuggestions(id: "$id") { status } }""", member)
            .andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
    }

    @Test
    fun `an agent that fails says why, and so does one that finds nothing that holds up`() {
        episode("S09E74")
        agent.reply = FakeAgentReply(refuse = "The model is down")
        signedInAs("bojan")
        val failed = finished(mcp.suggestClips("S09E74", null, null, null).id)
        assertEquals(ClipSuggestionStatus.FAILED, failed.status)
        assertEquals("The model is down", failed.error)

        // Nothing it answered holds up: done, with none
        agent.reply = FakeAgentReply("""{"moments": [{"start": 5000, "end": 5030}]}""", "fake/sonnet")
        val none = finished(mcp.suggestClips("S09E74", null, null, null).id)
        assertEquals(ClipSuggestionStatus.DONE, none.status)
        assertEquals(0, none.found)
    }

    @Test
    fun `it asks within its limits, and not without agents`() {
        episode("S09E75")
        signedInAs("bojan")
        assertFailsWith<IllegalArgumentException> { mcp.suggestClips("S09E75", null, 11, null) }
        assertFailsWith<IllegalArgumentException> { mcp.suggestClips("S09E75", null, 0, null) }
        assertFailsWith<IllegalArgumentException> { mcp.suggestClips("S09E75", null, 3, "x".repeat(2001)) }
        assertFailsWith<IllegalArgumentException> { mcp.suggestClips("S09E75", UUID.randomUUID(), 3, null) }

        fun withAgents(key: String, secret: String) = ClipSuggestions(
            clients, clips, runs, episodes, episodePeople, media, transcripts, transcriptions, jsonMapper,
            key, secret, true, WORKFLOWS_QUEUE, WORKFLOWS_QUEUE, Duration.ofSeconds(15),
        )
        val off = withAgents("none", "test")
        assertContains(assertFailsWith<IllegalStateException> { off.suggest("S09E75", null, null, null) }.message!!, "agents are off")
        // Production's agents had OpenRouter's key but not metaos-agents' secret, and failed once the video was ready
        val unsigned = withAgents("test", "")
        assertContains(
            assertFailsWith<IllegalStateException> { unsigned.suggest("S09E75", null, null, null) }.message!!,
            "METAOS_AGENTS_CLIENT_SECRET",
        )
        assertTrue(runs.findByEpisodeIdAndStatusIn(checkNotNull(episodes.findByCode("S09E75")?.id), ClipSuggestionStatus.entries).isEmpty())
    }
}
