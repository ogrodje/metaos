package si.ogrodje.metaos

import io.sentry.Sentry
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
 * logged as an error, with what was logged before it, and a share of the requests' traces. GraphQL answers 200 with a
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

@Configuration(proxyBeanMethods = false)
class SentryConfig {

    // An infrastructure bean, as @Transactional's advisor is, so it applies without AspectJ: the tools' beans are
    // proxied, as many are for their transactions already
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    fun mcpToolErrorReportsAdvisor() = mcpToolErrorReports()
}
