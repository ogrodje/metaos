package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The preview's threads as Postgres keeps them (V55): the starter once, then the week's programme, and forgetting it */
@SpringBootTest
@AutoConfigureMockMvc // the context the other tests have, so one fewer to start (TestcontainersConfig)
@Import(TestcontainersConfig::class)
internal class PreviewThreadStoreTest @Autowired constructor(private val store: JdbcPreviewThreadStore) {
    @Test
    fun `keeps a thread's starter, then its week's programme, until it's forgotten`() {
        val channel = "1435965585291739292"
        val organiser = UUID.randomUUID()
        assertNull(store.find(channel, organiser))
        assertEquals(PreviewThread("1583452355456925751"), store.rememberStarter(channel, organiser, "1583452355456925751"))
        assertEquals("1583452355456925751", store.rememberStarter(channel, organiser, "1583452355456925752").starter, "the first one stays")
        val week = LocalDate.parse("2026-11-30")
        store.rememberProgramme(channel, organiser, "1583452355456925751", week, listOf("1583452355456925753", "1583452355456925754"), null)
        assertEquals(PreviewThread("1583452355456925751", week, listOf("1583452355456925753", "1583452355456925754"), null), store.find(channel, organiser))
        store.rememberProgramme(channel, organiser, "1583452355456925751", week, listOf("1583452355456925753"), "abc")
        assertEquals(PreviewThread("1583452355456925751", week, listOf("1583452355456925753"), "abc"), store.find(channel, organiser))
        store.rememberProgramme(channel, organiser, "1583452355456925759", week.plusWeeks(1), emptyList(), "def")
        assertEquals(week, store.find(channel, organiser)?.week, "another starter's programme isn't this thread's")
        store.forget(channel, organiser, "1583452355456925751")
        assertNull(store.find(channel, organiser))
    }
}
