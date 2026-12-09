package si.ogrodje.metaos

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@SpringBootTest
@AutoConfigureMockMvc // the context the GraphQL tests have, so one fewer to start (TestcontainersConfig)
@Import(TestcontainersConfig::class)
class VotesTest @Autowired constructor(
    private val votesMCP: VotesMCP,
    private val episodesMCP: EpisodesMCP,
    private val history: History,
    private val episodes: EpisodesRepository,
    private val votes: Votes,
    private val jdbc: JdbcTemplate,
    private val transactions: PlatformTransactionManager,
) {

    @AfterEach
    fun signOut() = SecurityContextHolder.clearContext()

    private fun signInAs(username: String) {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").claim("realm_access", APPROVED)
            .subject("$username-id").claim("preferred_username", username).claim("azp", "claude-code").build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
    }

    private fun rows(code: String) =
        jdbc.queryForObject("select count(*) from idea_votes where episode_id = ?", Int::class.java, episodes.findByCode(code)?.id)

    @Test
    fun `votes once each as the signed-in user, who changes or takes back their own`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-101", title = "Passkeys v praksi")
        assertEquals(VotesOutDto(1, 1, 0, Vote.UP, listOf(VoterOutDto("ana", "ana", null, Vote.UP))), votesMCP.voteOnIdea("vt-101", Vote.UP))
        // The same vote again changes nothing
        assertEquals(1, votesMCP.voteOnIdea("vt-101", Vote.UP).score)

        signInAs("bojan")
        votesMCP.voteOnIdea("vt-101", Vote.UP)
        signInAs("cene")
        val cast = votesMCP.voteOnIdea("vt-101", Vote.DOWN)
        assertEquals(1, cast.score)
        assertEquals(2 to 1, cast.up to cast.down)
        assertEquals(Vote.DOWN, cast.mine)
        assertEquals(listOf(Vote.UP, Vote.UP, Vote.DOWN), cast.voters.map { it.vote })

        // Voting again changes it, and each changes only their own
        signInAs("ana")
        assertEquals(-1, votesMCP.voteOnIdea("vt-101", Vote.DOWN).score)
        assertEquals(3, rows("vt-101"))
        val back = votesMCP.voteOnIdea("vt-101", Vote.NONE)
        assertEquals(Vote.NONE, back.mine)
        assertEquals(listOf("bojan", "cene"), back.voters.map { it.username })
        assertEquals(2, rows("vt-101"))
        // Nothing to take back changes nothing
        assertEquals(back, votesMCP.voteOnIdea("vt-101", Vote.NONE))
    }

    @Test
    fun `only ideas take votes, and one that moves on keeps its own`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-102", title = "On hold")
        votesMCP.voteOnIdea("vt-102", Vote.UP)
        episodesMCP.setStatus("vt-102", EpisodeStatus.ON_HOLD)

        val refused = assertFailsWith<IllegalArgumentException> { votesMCP.voteOnIdea("vt-102", Vote.DOWN) }
        assertEquals("Only ideas are voted on; vt-102 is on hold", refused.message)
        assertFailsWith<IllegalArgumentException> { votesMCP.voteOnIdea("vt-102", Vote.NONE) }
        assertEquals(1, votesMCP.listIdeaVotes("vt-102").score)

        assertFailsWith<IllegalArgumentException> { votesMCP.voteOnIdea("vt-404", Vote.UP) }
        episodesMCP.delete("vt-102")
        assertFailsWith<IllegalArgumentException> { votesMCP.voteOnIdea("vt-102", Vote.UP) }
    }

    @Test
    fun `the same user voting at once from several places has one vote`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-105", title = "Two tabs")
        val auth = SecurityContextHolder.getContext().authentication
        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val cast = (1..8).map { i ->
                pool.submit<VotesOutDto> {
                    SecurityContextHolder.getContext().authentication = auth
                    start.await()
                    try { votesMCP.voteOnIdea("vt-105", if (i % 2 == 0) Vote.UP else Vote.DOWN) } finally { SecurityContextHolder.clearContext() }
                }
            }
            start.countDown()
            cast.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdown()
        }
        assertEquals(1, rows("vt-105"))
        assertEquals(1, votesMCP.listIdeaVotes("vt-105").voters.size)
    }

    @Test
    fun `checks the idea as it is now, not as it was loaded`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-106", title = "Moved on meanwhile")
        val loaded = checkNotNull(episodes.findByCode("vt-106"))
        episodesMCP.setStatus("vt-106", EpisodeStatus.ON_HOLD)

        assertEquals(EpisodeStatus.IDEA, loaded.status)
        assertFailsWith<IllegalArgumentException> { votes.vote(loaded, Vote.UP) }
        episodesMCP.delete("vt-106")
        val deleted = assertFailsWith<IllegalArgumentException> { votes.vote(loaded, Vote.UP) }
        assertEquals("Episode vt-106 has been deleted", deleted.message)
    }

    @Test
    fun `a vote racing the idea's move on waits for it, then is turned down`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-107", title = "Racing")
        val id = checkNotNull(episodes.findByCode("vt-107")?.id)
        val auth = SecurityContextHolder.getContext().authentication
        val pool = Executors.newSingleThreadExecutor()
        try {
            // The idea is planned in a transaction that's still open while the vote comes in
            val vote = TransactionTemplate(transactions).execute {
                jdbc.update("update episodes set status = 'ON_HOLD' where id = ?", id)
                val vote = pool.submit<VotesOutDto> {
                    SecurityContextHolder.getContext().authentication = auth
                    try { votesMCP.voteOnIdea("vt-107", Vote.UP) } finally { SecurityContextHolder.clearContext() }
                }
                // Till the vote waits for the episode's row
                val waiting = (1..100).any {
                    Thread.sleep(100)
                    jdbc.queryForObject(
                        "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock' " +
                            "and query like '%for share%'",
                        Int::class.java,
                    ) == 1
                }
                assertTrue(waiting, "The vote didn't wait for the episode's row")
                assertFalse(vote.isDone)
                vote
            }!!
            val failed = assertFailsWith<ExecutionException> { vote.get(30, TimeUnit.SECONDS) }
            assertIs<IllegalArgumentException>(failed.cause)
            assertEquals("Only ideas are voted on; vt-107 is on hold", failed.cause?.message)
        } finally {
            pool.shutdown()
        }
        assertEquals(0, rows("vt-107"))
    }

    @Test
    fun `turns down a vote from no one`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-103", title = "Anonymous")
        SecurityContextHolder.clearContext()
        assertFailsWith<IllegalStateException> { votesMCP.voteOnIdea("vt-103", Vote.UP) }
    }

    @Test
    fun `the idea's history tells the votes, with the tool they were cast with`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-104", title = "History")
        votesMCP.voteOnIdea("vt-104", Vote.UP)
        votesMCP.voteOnIdea("vt-104", Vote.DOWN)
        votesMCP.voteOnIdea("vt-104", Vote.NONE)

        val told = history.of(checkNotNull(episodes.findByCode("vt-104")?.id)).filter { it.kind == ChangeKind.VOTE }
        assertEquals(listOf("Voted up", "Changed a vote to down", "Took back a vote down"), told.map { it.summary })
        assertTrue(told.all { it.tool == "vote_on_idea" && it.actor == "ana" })
        // Among the latest changes too, as Home shows them, about the idea
        assertTrue(history.recent(50).any { it.kind == ChangeKind.VOTE && it.about?.code == "vt-104" })
    }

    @Test
    fun `upvote_idea and downvote_idea cast and change the vote, with their own tool names`() {
        signInAs("ana")
        episodesMCP.create(code = "vt-108", title = "Shortcuts")
        assertEquals(1, votesMCP.upvoteIdea("vt-108").score)
        assertEquals(1, votesMCP.upvoteIdea("vt-108").score)
        val down = votesMCP.downvoteIdea("vt-108")
        assertEquals(-1, down.score)
        assertEquals(Vote.DOWN, down.mine)
        assertEquals(1, rows("vt-108"))

        val told = history.of(checkNotNull(episodes.findByCode("vt-108")?.id)).filter { it.kind == ChangeKind.VOTE }
        assertEquals(listOf("upvote_idea", "downvote_idea"), told.map { it.tool })
    }
}
