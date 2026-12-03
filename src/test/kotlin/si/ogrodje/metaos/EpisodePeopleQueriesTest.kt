package si.ogrodje.metaos

import jakarta.persistence.EntityManagerFactory
import org.hibernate.SessionFactory
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals

@SpringBootTest(properties = ["spring.jpa.properties.hibernate.generate_statistics=true"])
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
class EpisodePeopleQueriesTest @Autowired constructor(
    private val mvc: MockMvc,
    private val entityManagerFactory: EntityManagerFactory,
    private val episodes: EpisodesRepository,
    private val people: PeopleRepository,
    private val episodePeople: EpisodePeopleRepository,
) {

    private fun withGuest(code: String) {
        val episode = episodes.save(Episode(title = "Released $code", code = code).apply { status = EpisodeStatus.PUBLISHED })
        episodePeople.save(EpisodePerson(episode = episode, person = people.save(Person(name = "Guest $code", email = null)), role = Role.GUEST))
    }

    private fun statementsFor(query: String): Long {
        val statistics = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        statistics.clear()
        val request = post("/graphql").contentType(MediaType.APPLICATION_JSON)
            .content(JsonMapper.builder().build().writeValueAsString(mapOf("query" to query)))
        val result = mvc.perform(request).andReturn()
        if (result.request.isAsyncStarted) mvc.perform(asyncDispatch(result)).andExpect(status().isOk)
        return statistics.prepareStatementCount
    }

    @Test
    fun `loads the people of all the episodes in an answer without a query for each episode`() {
        val query = "{ episodes { code people { name } } }"
        withGuest("epq-1")
        withGuest("epq-2")
        val few = statementsFor(query)
        withGuest("epq-3")
        withGuest("epq-4")
        withGuest("epq-5")
        assertEquals(few, statementsFor(query))
    }
}
