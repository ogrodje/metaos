// Not in si.ogrodje.metaos, where UsageToolsTest and ToolHintsTest would take its tools for MetaOS's
package si.ogrodje.sentry

import org.junit.jupiter.api.Test
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.aop.framework.ProxyFactory
import org.springframework.security.access.AccessDeniedException
import si.ogrodje.metaos.ErrorReport
import si.ogrodje.metaos.mcpToolErrorReports
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
}
