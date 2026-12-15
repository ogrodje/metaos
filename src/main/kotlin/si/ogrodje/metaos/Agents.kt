package si.ogrodje.metaos

import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ApplicationFailure
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.springai.chat.TemporalChatClient
import io.temporal.springai.mcp.ActivityMcpClient
import io.temporal.springai.mcp.McpToolCallback
import io.temporal.springai.model.ActivityChatModel
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.ChatOptions
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * Something for an agent to do: what it is ([system]) and what to do now ([prompt]), with which of MetaOS's MCP tools
 * ([tools], by name, e.g. get_episode; no others), and, other than the default (metaos.agents.model), which model, as
 * OpenRouter names it, e.g. anthropic/claude-sonnet-5.5. With [answer], what its answer looks like, e.g. a JSON
 * schema: it then answers with that JSON alone, for the workflow that asked to read.
 */
data class AgentTask(
    val system: String,
    val prompt: String,
    val tools: List<String>,
    val model: String? = null,
    val answer: String? = null,
)

/**
 * What the agent answered, once it was done: its text, or, asked for JSON ([AgentTask.answer]), that JSON; and the
 * model that answered, where OpenRouter says
 */
data class AgentAnswer(val text: String, val model: String? = null)

// Only what's JSON as a whole: not a JSON value with more after it
private val ANSWERS: JsonMapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
private val FENCED = Regex("```(?:json)?\\s*(.*?)```", RegexOption.DOT_MATCHES_ALL)

/**
 * The JSON object or array in what an agent answered: all of it, or what's in its Markdown code block, or what's
 * between its first { or [ and its last } or ], as models put words around it; none where none of that is JSON
 */
fun agentJson(text: String): String? {
    val answer = text.trim()
    val start = answer.indexOfFirst { it == '{' || it == '[' }
    val end = answer.indexOfLast { it == '}' || it == ']' }
    return listOfNotNull(
        answer,
        FENCED.find(answer)?.groupValues?.get(1)?.trim(),
        if (start >= 0 && end > start) answer.substring(start, end + 1) else null,
    ).firstOrNull { json ->
        (json.startsWith("{") || json.startsWith("[")) && runCatching { ANSWERS.readTree(json) }.isSuccess
    }
}

/**
 * An agent, as a workflow: a model, through OpenRouter, using MetaOS's own MCP tools until it's done what it was asked
 * (Spring AI's ChatClient, with Temporal's plugin). Each model call and each tool call is an activity, so an agent that
 * a restart interrupts goes on from its last step, with what it had, rather than doing it all again; the tools are
 * called as metaos-agents (Workflows.kt), so they check, and the history says, what agents do as for anyone. Other
 * workflows start one as a child, e.g. finding moments to clip (ClipSuggestions.kt), and the Editor, to come; one
 * that's to read the answer asks for JSON (AgentTask.answer), asked for again once when it isn't. So many work at once
 * (Slots.kt, metaos.slots.agents, 2), as each may read a whole transcript through a model, which costs; the rest wait
 * their turn.
 */
@WorkflowInterface
interface AgentWorkflow : SlotHolder {
    @WorkflowMethod
    fun run(task: AgentTask): AgentAnswer
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class AgentWorkflowImpl : AgentWorkflow {

    private val granted = mutableSetOf<String>()

    override fun granted(resource: String) {
        granted += resource
    }

    override fun run(task: AgentTask): AgentAnswer = withSlot(AGENTS_SLOTS, granted) { work(task) }

    private fun work(task: AgentTask): AgentAnswer {
        // MCP's tools are named after the server, e.g. metaos_get_episode; none listed for a task that uses none
        val tools = if (task.tools.isEmpty()) emptyList()
        else McpToolCallback.fromMcpClient(ActivityMcpClient.create(MCP_CALLS))
            .filter { tool ->
                task.tools.any {
                    tool.toolDefinition.name() == it || tool.toolDefinition.name().endsWith("_$it")
                }
            }
        val missing = task.tools.filter { name -> tools.none { it.toolDefinition.name().endsWith(name) } }
        require(missing.isEmpty()) { "MetaOS has no MCP tools $missing" }

        val system = if (task.answer == null) task.system
        else "${task.system}\n\nOnce you're done, answer with JSON alone, nothing before or after it, as this says:\n${task.answer}"
        val builder = TemporalChatClient.builder(ActivityChatModel.forDefault(MODEL_CALLS)).defaultSystem(system)
        if (tools.isNotEmpty()) builder.defaultTools(*tools.toTypedArray())
        val client = builder.build()
        fun ask(messages: List<Message>): ChatResponse? {
            val prompt = client.prompt().messages(messages)
            task.model?.let { prompt.options(ChatOptions.builder().model(it)) }
            return prompt.call().chatResponse()
        }
        fun ChatResponse?.text() = this?.result?.output?.text.orEmpty()
        fun ChatResponse?.model() = this?.metadata?.model?.ifBlank { null }

        val asked = UserMessage(task.prompt)
        val answered = ask(listOf(asked))
        if (task.answer == null) return AgentAnswer(answered.text(), answered.model())
        agentJson(answered.text())?.let { return AgentAnswer(it, answered.model()) }

        // Once more, with what it answered, as models now and then put the JSON in words, or stop short of it
        val again = ask(listOf(asked, AssistantMessage(answered.text()), UserMessage(JSON_AGAIN)))
        val json = agentJson(again.text()) ?: throw ApplicationFailure.newNonRetryableFailure(
            "The agent didn't answer with JSON, as it was asked: ${again.text().take(300).ifBlank { "nothing" }}", NOT_JSON,
        )
        return AgentAnswer(json, again.model() ?: answered.model())
    }

    private companion object {
        const val NOT_JSON = "AgentAnswerNotJson"
        const val JSON_AGAIN = "That wasn't the JSON asked for. Answer again with the JSON alone, as the instructions say: " +
            "nothing before or after it."

        // A long transcript makes for a long call; a model that's down is tried again a few times, an invalid request isn't
        val MODEL_CALLS: ActivityOptions =
            ActivityOptions.newBuilder(ActivityChatModel.defaultActivityOptions())
                .setStartToCloseTimeout(Duration.ofMinutes(5))
                .setRetryOptions(
                    RetryOptions.newBuilder(ActivityChatModel.defaultActivityOptions().retryOptions)
                        .setMaximumAttempts(4)
                        .setInitialInterval(Duration.ofSeconds(10))
                        .build()
                )
                .build()

        val MCP_CALLS: ActivityOptions =
            ActivityOptions.newBuilder(ActivityMcpClient.defaultActivityOptions())
                .setStartToCloseTimeout(Duration.ofMinutes(1))
                .build()
    }
}
