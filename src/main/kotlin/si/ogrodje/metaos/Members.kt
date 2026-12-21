package si.ogrodje.metaos

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.aopalliance.intercept.MethodInterceptor
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.aop.Advisor
import org.springframework.aop.support.DefaultPointcutAdvisor
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanDefinition
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Role
import org.springframework.core.annotation.AnnotationUtils
import org.springframework.http.MediaType
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.ContentCachingResponseWrapper
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/*
 * Members (OG-109): anyone who signs in with Discord or Google, once Keycloak has verified their email (MEMBER_ROLE,
 * Jwt.isMember), and not only staff (APPROVED_ROLE). They see what's in the works, vote on ideas, browse the events and
 * keep their own profile, over GraphQL and MCP alike; they change or delete nothing else, and see nothing that's the
 * team's own: its discussions, history, files, sessions' addresses, who's a candidate, who recommended what, the titles
 * that are A/B tested, people's emails, finance details, Patreon's members. MEMBERS.md says what and why.
 */

/**
 * The MCP tools members may use; the rest are staff's. Members are listed only these (MemberToolsFilter), and calling
 * another one is refused (memberTools). Each of them leaves out of its answer what's the team's when a member asks
 * ([teamView]). One added here is one MEMBERS.md, fe/src/tools.ts (`member`) and MembersTest say why of.
 */
val MEMBER_TOOLS = setOf(
    // Who they are, and their own episodes
    "whoami", "my_episodes",
    // What's released and in the works, ideas too, and the shows
    "list_episodes", "get_episode", "list_shows", "get_show",
    // Votes on ideas, as themselves
    "list_idea_votes", "vote_on_idea", "upvote_idea", "downvote_idea",
    // The Events page's events
    "list_events",
    // Writers' posts, and votes on them, as themselves (Posts.kt)
    "list_posts", "get_post", "list_post_votes", "vote_on_post", "upvote_post", "downvote_post",
)

/**
 * The MCP tools of writers (Posts.kt): staff, and members the team turned writing on for, who write and publish their own
 * posts. Members who aren't writers may call them, as [memberTools] can't tell a writer, and Posts refuses them; they
 * aren't listed them (MemberToolsFilter), as their assistant would offer what they can't use.
 */
val WRITER_TOOLS = setOf(
    "list_my_posts", "create_post", "update_post_draft", "publish_post", "unpublish_post", "archive_post", "unarchive_post",
    "discard_post_draft", "delete_post", "add_post_image", "set_my_handle",
)

/**
 * Whether whoever's asking sees what's the team's: staff, and MetaOS itself, with no one signed in, e.g. a workflow
 * (none of whose callers come from outside: /mcp and /graphql have a token, or none and only what's public)
 */
fun teamView(): Boolean = currentJwt()?.isStaff ?: (SecurityContextHolder.getContext().authentication == null)

/** Whether whoever's asking is a member, staff too, as their token says */
fun memberAsking(): Boolean = currentJwt()?.isMember == true

/** Refuses what only members may do, e.g. vote, to anyone else, such as a Discord user Keycloak hasn't verified */
fun requireMember() {
    if (!memberAsking()) throw AccessDeniedException("Only Ogrodje's members may do this: sign in with Discord or Google")
}

/** The tool's name, as MCP has it */
private val java.lang.reflect.Method.toolName: String
    get() = AnnotationUtils.findAnnotation(this, McpTool::class.java)?.name?.ifEmpty { null } ?: name

/**
 * Refuses a tool that isn't in [MEMBER_TOOLS] to anyone signed in who isn't staff, before it does anything. /mcp lets
 * members in (Security.kt), and Iva calls the tools as whoever asked in Discord (LocalTools), so the tools themselves
 * can't take the caller for staff, as they could when only staff got to them.
 */
fun memberTools(): Advisor =
    DefaultPointcutAdvisor(AnnotationMatchingPointcut.forMethodAnnotation(McpTool::class.java), MethodInterceptor {
        if (!teamView() && it.method.toolName !in MEMBER_TOOLS && it.method.toolName !in WRITER_TOOLS) {
            throw AccessDeniedException("${it.method.toolName} is for Ogrodje's team only; members have ${MEMBER_TOOLS.sorted().joinToString()}")
        }
        it.proceed()
    })

@Configuration(proxyBeanMethods = false)
@Role(BeanDefinition.ROLE_INFRASTRUCTURE)
class MembersConfig {

    // As Sentry's advisor (SentryConfig), an infrastructure bean, so it applies without AspectJ
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    fun memberToolsAdvisor() = memberTools()
}

/**
 * Lists a member only their tools (MEMBER_TOOLS): MCP's tools/list is the same for everyone in Spring AI, so a member's
 * answer to it has the others taken out, as their assistant would offer what they can't use. Only for those who aren't
 * staff, as it reads the whole answer; and only a JSON answer with a result's tools, which only tools/list has, so
 * every other answer, e.g. a tool's, goes as it was.
 */
@Component
class MemberToolsFilter(private val json: JsonMapper, private val accounts: ObjectProvider<Accounts>) : OncePerRequestFilter() {

    override fun shouldNotFilter(request: HttpServletRequest) =
        !request.requestURI.startsWith("/mcp") || request.method != "POST"

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (currentJwt()?.isStaff != false) return chain.doFilter(request, response)
        val wrapped = ContentCachingResponseWrapper(response)
        chain.doFilter(request, wrapped)
        val type = wrapped.contentType?.let { runCatching { MediaType.parseMediaType(it) }.getOrNull() }
        if (type?.isCompatibleWith(MediaType.APPLICATION_JSON) == true) {
            membersOnly(wrapped.contentAsByteArray) { accounts.ifAvailable?.signedInPerson()?.writer == true }?.let { body ->
                wrapped.resetBuffer()
                wrapped.setContentLength(body.size)
                wrapped.outputStream.write(body)
            }
        }
        wrapped.copyBodyToResponse()
    }

    /** The answer with only the member's tools in it, a [writer]'s too, or null when it isn't tools/list's */
    internal fun membersOnly(body: ByteArray, writer: () -> Boolean = { false }): ByteArray? {
        val answer = runCatching { json.readTree(body) }.getOrNull() as? ObjectNode ?: return null
        val tools = answer.get("result")?.get("tools") as? ArrayNode ?: return null
        val theirs = if (writer()) MEMBER_TOOLS + WRITER_TOOLS else MEMBER_TOOLS
        val kept = tools.values().filter { tool: JsonNode -> tool.get("name")?.asString() in theirs }
        tools.removeAll()
        kept.forEach(tools::add)
        return json.writeValueAsBytes(answer)
    }
}
