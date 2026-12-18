package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.util.ReflectionTestUtils
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The suite must never post the events digest to Discord, whatever webhooks the developer's environment has. */
@SpringBootTest
@AutoConfigureMockMvc // the context the other tests have, so one fewer to start (TestcontainersConfig)
@Import(TestcontainersConfig::class)
class DigestIsolationTest @Autowired constructor(private val digests: EventsDigests, private val preview: DiscordEventsPreview) {
    @Test
    fun `the events digest has no webhooks in tests`() {
        assertEquals("", ReflectionTestUtils.getField(digests, "liveUrl"))
        assertEquals("", ReflectionTestUtils.getField(digests, "testUrl"))
        assertFalse(preview.enabled, "the sample would go to Discord as Iva")
    }
}
