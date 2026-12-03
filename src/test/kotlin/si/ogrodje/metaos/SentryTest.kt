package si.ogrodje.metaos

import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.aop.Advisor
import org.springframework.aop.framework.Advised
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Import
import org.springframework.validation.BindException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Sentry as production has it (application.properties' sentry.*), with a DSN no one answers: what would be sent is kept
 * here and dropped (beforeSend), so nothing leaves the machine
 */
@SpringBootTest(
    properties = [
        "sentry.dsn=https://public@sentry.invalid/1",
        "sentry.environment=test",
        "sentry.send-client-reports=false",
        "sentry.in-app-includes=si.ogrodje",
        "sentry.tags.service=metaos",
        "sentry.ignored-exceptions-for-type=org.springframework.validation.BindException",
    ],
)
@Import(TestcontainersConfig::class, SentryTest.Sent::class)
class SentryTest @Autowired constructor(
    private val sent: Sent,
    @Qualifier("mcpToolErrorReportsAdvisor") private val advisor: Advisor,
    private val shows: ShowsMCP,
    private val audit: AuditMCP,
) {

    // Sentry's starter takes the one bean of its kind as its beforeSend
    @TestConfiguration(proxyBeanMethods = false)
    class Sent : SentryOptions.BeforeSendCallback {
        val events = CopyOnWriteArrayList<SentryEvent>()

        override fun execute(event: SentryEvent, hint: Hint): SentryEvent? {
            events += event
            return null
        }
    }

    private val logger = LoggerFactory.getLogger(SentryTest::class.java)

    private fun sentWith(message: String) = sent.events.filter { it.throwable?.message == message || it.message?.formatted == message }

    @Test
    fun `sends what's logged as an error, as MetaOS's, in its environment`() {
        logger.error("dropbox: invalid_grant")
        logger.warn("Koofr is slow")

        val event = sentWith("dropbox: invalid_grant").single()
        assertEquals("metaos", event.getTag("service"))
        assertEquals("test", event.environment)
        assertTrue(sentWith("Koofr is slow").isEmpty())
    }

    @Test
    fun `sends an error's exception, but not an argument GraphQL couldn't convert`() {
        logger.error("Unresolved IllegalStateException", IllegalStateException("Cloud Storage is down"))
        logger.error("Unresolved BindException", BindException(Any(), "UUID"))

        assertEquals(1, sentWith("Cloud Storage is down").size)
        assertTrue(sent.events.none { it.throwable is BindException })
    }

    @Test
    fun `doesn't send a request's too many Accept-Language locales, a bot's`() {
        val tooMany = "More than the maximum allowed number of locales, [10], were detected. Use the maxLocaleCount attribute"
        logger.error("Servlet.service() threw exception", IllegalArgumentException(tooMany))
        logger.error("Unresolved IllegalStateException", IllegalStateException("Cloud Storage is down too"))

        assertTrue(sentWith(tooMany).isEmpty())
        assertEquals(1, sentWith("Cloud Storage is down too").size)
    }

    @Test
    fun `sends what an MCP tool failed with, tagged with the tool`() {
        sentryReport(IllegalStateException("Dropbox is down"), mapOf("mcp.tool" to "list_dropbox_folder"))

        assertEquals("list_dropbox_folder", sentWith("Dropbox is down").single().getTag("mcp.tool"))
    }

    @Test
    fun `reports the MCP tools' errors, whether their beans were proxied for transactions or not`() {
        assertTrue((shows as Advised).advisors.contains(advisor))
        assertTrue((audit as Advised).advisors.contains(advisor))
    }
}
