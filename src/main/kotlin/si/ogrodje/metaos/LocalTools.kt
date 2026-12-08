package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.aop.support.AopUtils
import org.springframework.context.ApplicationContext
import org.springframework.stereotype.Component
import org.springframework.util.ClassUtils
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Type

data class LocalToolParam(val name: String, val description: String, val required: Boolean, val type: Type)

/** One of MetaOS's MCP tools, as its @McpTool says it, and the bean method that is it */
data class LocalTool(
    val name: String,
    val title: String,
    val description: String,
    val readOnly: Boolean,
    val destructive: Boolean,
    val params: List<LocalToolParam>,
    internal val bean: Any,
    internal val method: Method,
)

/**
 * MetaOS's own MCP tools, called in MetaOS rather than over /mcp: Iva's commands and "Ask Iva" (DiscordCommands) call
 * them as whoever asked in Discord (DiscordUser.acting), so the tools check them, and the audit log names them and the
 * tool, as for anyone through MCP. Called through the beans' proxies, so @Transactional and the tools' error reports
 * (Sentry.kt) work as they do there; arguments by name, as MCP's JSON has them, converted by Jackson to their types.
 */
@Component
class LocalTools(private val context: ApplicationContext, private val json: JsonMapper) {

    val tools: Map<String, LocalTool> by lazy { scan() }

    fun find(name: String): LocalTool = requireNotNull(tools[name]) { "MetaOS has no tool $name" }

    /** Calls the tool [name] with [arguments] by its parameters' names; what's missing is null, as MCP leaves it */
    fun call(name: String, arguments: Map<String, Any?>): Any? {
        val tool = find(name)
        val unknown = arguments.keys - tool.params.map { it.name }.toSet()
        require(unknown.isEmpty()) { "$name has no parameters ${unknown.sorted()}" }
        val values = tool.params.map { param ->
            val value = arguments[param.name]
            require(value != null || !param.required) { "$name needs ${param.name}" }
            value?.let { json.convertValue<Any?>(it, json.typeFactory.constructType(param.type)) }
        }
        return try {
            tool.method.invoke(tool.bean, *values.toTypedArray())
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun scan(): Map<String, LocalTool> = context.beanDefinitionNames.asSequence()
        .mapNotNull { name -> runCatching { context.getType(name) }.getOrNull()?.let { name to ClassUtils.getUserClass(it) } }
        .filter { (_, type) -> type.packageName.startsWith("si.ogrodje.metaos") && type.methods.any { it.isAnnotationPresent(McpTool::class.java) } }
        .flatMap { (name, type) ->
            val bean = context.getBean(name)
            type.methods.asSequence().mapNotNull { method ->
                val tool = method.getAnnotation(McpTool::class.java) ?: return@mapNotNull null
                // The method as the proxy has it, so its interceptors run
                val callable = AopUtils.selectInvocableMethod(method, bean.javaClass)
                LocalTool(
                    name = tool.name.ifBlank { method.name },
                    title = tool.annotations.title.ifBlank { tool.title },
                    description = tool.description,
                    readOnly = tool.annotations.readOnlyHint,
                    destructive = tool.annotations.destructiveHint,
                    params = method.parameters.zip(method.genericParameterTypes).map { (param, type) ->
                        val about = param.getAnnotation(McpToolParam::class.java)
                        LocalToolParam(param.name, about?.description.orEmpty(), about?.required ?: true, type)
                    },
                    bean = bean,
                    method = callable,
                )
            }
        }
        .associateBy { it.name }
        .toSortedMap()
}
