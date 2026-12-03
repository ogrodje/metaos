// Not in si.ogrodje.metaos, where UsageToolsTest and ToolHintsTest would take its tools for MetaOS's
package si.ogrodje.sentry

import io.sentry.SamplingContext
import io.sentry.TransactionContext
import org.junit.jupiter.api.Test
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.aop.framework.ProxyFactory
import org.springframework.security.access.AccessDeniedException
import si.ogrodje.metaos.ErrorReport
import si.ogrodje.metaos.OnlyRequestsTraced
import si.ogrodje.metaos.mcpToolErrorReports
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ErrorReportsTest {

    data class Reported(val error: Throwable, val tags: Map<String, String>)

    private val reported = mutableListOf<Reported>()
    private val report: ErrorReport = { error, tags -> reported += Reported(error, tags) }

    open class Tools {
        @McpTool(name = "broken_tool", description = "Fails as something it calls is down")
        open fun broken(): String = error("Dropbox is down")

        @McpTool(name = "picky_tool", description = "Fails as it's asked the wrong thing")
        open fun picky(): String {
            require(false) { "No such episode" }
            return "found"
        }

        @McpTool(name = "staff_tool", description = "Fails as it's not the caller's")
        open fun staff(): String = throw AccessDeniedException("Not on the team")

        @McpTool(description = "Works")
        open fun fine() = "ok"
    }

    @Test
    fun `reports what an MCP tool failed with, as it was thrown, but the caller's mistakes`() {
        val tools = ProxyFactory(Tools()).apply { isProxyTargetClass = true; addAdvisor(mcpToolErrorReports(report)) }.proxy as Tools

        val down = assertFailsWith<IllegalStateException> { tools.broken() }
        assertFailsWith<IllegalArgumentException> { tools.picky() }
        assertFailsWith<AccessDeniedException> { tools.staff() }
        assertEquals("ok", tools.fine())

        assertEquals(listOf(Reported(down, mapOf("mcp.tool" to "broken_tool"))), reported)
    }

    private fun sampled(attributes: Map<String, Any>?, agent: Boolean = true) =
        OnlyRequestsTraced(agent).sample(SamplingContext(TransactionContext("GET", "http.server"), null, 0.5, attributes))

    @Test
    fun `traces requests at the rate, but not what MetaOS does by itself`() {
        // A request MetaOS answers: Sentry's rate decides
        assertNull(sampled(mapOf("http.request.method" to "POST", "url.path" to "/graphql", "url.scheme" to "http")))
        // Unleash asking for its flags, an activity's query, Temporal's call, a repository's call from an import
        assertEquals(0.0, sampled(mapOf("http.request.method" to "GET", "url.full" to "http://unleash:4242/api/client/features")))
        assertEquals(0.0, sampled(mapOf("db.system" to "postgresql")))
        assertEquals(0.0, sampled(mapOf("rpc.system" to "grpc")))
        assertEquals(0.0, sampled(mapOf("code.function" to "findById")))
        assertEquals(0.0, sampled(null))
        // Without the agent, the SDK starts traces for requests only: its rate decides
        assertNull(sampled(null, agent = false))
    }
}
