package si.ogrodje.metaos

import io.sentry.EventProcessor
import io.sentry.Hint
import io.sentry.SamplingContext
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import org.aopalliance.intercept.MethodInterceptor
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.aop.Advisor
import org.springframework.aop.support.DefaultPointcutAdvisor
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut
import org.springframework.beans.factory.config.BeanDefinition
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Role
import org.springframework.core.annotation.AnnotationUtils
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.AuthenticationException
import org.springframework.validation.BindException

/*
 * Sentry (application.properties, sentry.*): its SDK, on with SENTRY_DSN, gets what fails a request on its own, what's
 * logged as an error, with what was logged before it, and a share of the requests' traces, which its OpenTelemetry
 * agent, which the image runs the app with (docker/Dockerfile), fills with what they did: the queries, the calls out,
 * GraphQL's operations. GraphQL answers 200 with a
 * field's error in its body, which Spring for GraphQL logs as an error when no resolver takes it, so Sentry has it; the
 * caller's mistakes are resolved (BadRequestExceptionResolver, Spring Security's), or ignored (BindException,
 * sentry.ignored-exceptions-for-type). MCP tools fail into their results, which Spring AI doesn't log, so they're
 * reported here. Without SENTRY_DSN, Sentry's API does nothing.
 */

/** Tells Sentry about an error, with what it was in */
typealias ErrorReport = (Throwable, Map<String, String>) -> Unit

val sentryReport: ErrorReport = { error, tags -> Sentry.captureException(error) { scope -> tags.forEach(scope::setTag) } }

/**
 * The caller's mistake, which they're told about and Sentry isn't: an argument require(...) refused, or GraphQL couldn't
 * convert (an ID that isn't a UUID), or what they may not do
 */
fun callersMistake(error: Throwable) = error is IllegalArgumentException || error is BindException ||
    error is AccessDeniedException || error is AuthenticationException

/**
 * Drops what Tomcat logs as an error for a request with more Accept-Language locales than it takes (10), which a bot
 * sends, and is answered with a 400: it fails before Spring has the request, so no MetaOS code could keep it from the
 * log. sentry.ignored-errors doesn't do, as it matches an event's message, not its exception's
 */
class TooManyLocalesIgnored : EventProcessor {
    override fun process(event: SentryEvent, hint: Hint): SentryEvent? =
        if (event.throwable?.message?.startsWith(TOO_MANY_LOCALES) == true) null else event

    companion object {
        const val TOO_MANY_LOCALES = "More than the maximum allowed number of locales"
    }
}

/**
 * Reports what an MCP tool failed with, but the caller's mistakes, before Spring AI makes it the tool's result (an error
 * the client is shown), as it's thrown: with its stack trace, which the result hasn't
 */
fun mcpToolErrorReports(report: ErrorReport = sentryReport): Advisor =
    DefaultPointcutAdvisor(AnnotationMatchingPointcut.forMethodAnnotation(McpTool::class.java), MethodInterceptor {
        try {
            it.proceed()
        } catch (error: Throwable) {
            if (!callersMistake(error)) {
                val tool = AnnotationUtils.findAnnotation(it.method, McpTool::class.java)?.name.orEmpty()
                report(error, mapOf("mcp.tool" to tool.ifEmpty { it.method.name }))
            }
            throw error
        }
    })

/**
 * With Sentry's agent, every span without a parent starts a trace, also what MetaOS does by itself: Unleash asking for
 * its flags every 15 s, a workflow's activity calling Dropbox, a repository's call from an import. They aren't
 * requests, and would fill the month's spans, so with the agent only a trace that starts with a request MetaOS answers
 * (its path, and no URL of a call out) is kept, by sentry.traces-sample-rate (null: Sentry's own decision); the rest
 * aren't. Without the agent the SDK starts traces only for requests. The agent leaves Temporal's polls (gRPC) and the
 * scheduled tasks, e.g. the live updates' heartbeat, untraced itself (docker/Dockerfile).
 */
class OnlyRequestsTraced(private val agent: Boolean = AGENT) : SentryOptions.TracesSamplerCallback {

    override fun sample(context: SamplingContext): Double? = when {
        !agent -> null
        context.getAttribute("url.path") != null && context.getAttribute("url.full") == null -> null
        else -> 0.0
    }

    companion object {
        /** Whether the app runs with Sentry's agent, which has this class */
        val AGENT = runCatching { Class.forName("io.sentry.opentelemetry.agent.AgentMarker") }.isSuccess
    }
}

// Infrastructure, as Sentry's own beans, which Spring makes before the rest (the sampler is the SDK's): else it's made
// too early to be post-processed, and says so
@Configuration(proxyBeanMethods = false)
@Role(BeanDefinition.ROLE_INFRASTRUCTURE)
class SentryConfig {

    // Sentry's starter takes the one bean of its kind as its tracesSampler
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    fun onlyRequestsTraced() = OnlyRequestsTraced()

    // Sentry's starter adds the beans of its kind to the SDK's event processors
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    fun tooManyLocalesIgnored() = TooManyLocalesIgnored()

    // An infrastructure bean, as @Transactional's advisor is, so it applies without AspectJ: the tools' beans are
    // proxied, as many are for their transactions already
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    fun mcpToolErrorReportsAdvisor() = mcpToolErrorReports()
}
