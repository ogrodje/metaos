package si.ogrodje.metaos

import org.springframework.beans.factory.annotation.Value
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** The OAuth client the audit log names for what people do through Iva, MetaOS's Discord bot, as if it were one */
const val DISCORD_CLIENT = "discord"

/** Keycloak's identity provider that Discord's sign-ins come through (infra/keycloak/realm/identity_providers.tf) */
const val DISCORD_IDP = "discord"

/**
 * Who someone in Discord is in MetaOS: the Keycloak user their Discord account is linked to, as they signed in with
 * Discord (or linked it from their menu), and their realm roles as Keycloak has them now
 */
data class DiscordUser(
    val discordId: String,
    val subject: String,
    val username: String?,
    val name: String?,
    val email: String?,
    val emailVerified: Boolean,
    val roles: Set<String>,
) {
    val staff get() = APPROVED_ROLE in roles
    val member get() = staff || MEMBER_ROLE in roles && emailVerified

    /**
     * What a token of theirs would say, for MetaOS's own rules to read as for anyone signed in (Security.kt): their
     * Keycloak user and roles, and the scopes staff's tokens have, through [DISCORD_CLIENT]. Never signed nor sent
     * anywhere: it's made only from an interaction Discord signed and a lookup in Keycloak.
     */
    fun token(now: Instant = Instant.now()): JwtAuthenticationToken {
        val scopes = if (staff) listOf(MCP_SCOPE, API_READ_SCOPE, API_WRITE_SCOPE, API_ACCOUNT_SCOPE) else listOf(API_ACCOUNT_SCOPE)
        val jwt = Jwt.withTokenValue("discord:$discordId")
            .header("alg", "none")
            .subject(subject)
            .issuedAt(now)
            .expiresAt(now.plusSeconds(300))
            .claims { claims ->
                claims["azp"] = DISCORD_CLIENT
                claims["preferred_username"] = username ?: subject
                claims["realm_access"] = mapOf("roles" to roles.toList())
                claims["scope"] = scopes.joinToString(" ")
                claims["email_verified"] = emailVerified
                name?.let { claims["name"] = it }
                email?.let { claims["email"] = it }
            }
            .build()
        return JwtAuthenticationToken(jwt, scopes.map { SimpleGrantedAuthority("SCOPE_$it") }, username ?: subject)
    }
}

/** Runs [block] as [user], so what it does checks, and the audit log names, them (Audit.kt), through [DISCORD_CLIENT] */
fun <T> DiscordUser.acting(block: () -> T): T {
    val context = SecurityContextHolder.getContext()
    val before = context.authentication
    context.authentication = token()
    try {
        return block()
    } finally {
        context.authentication = before
    }
}

/**
 * Keycloak's admin API as the service account of the client metaos-discord (infra/keycloak/realm/discord.tf), which
 * may only look users up: who a Discord account is, and who's staff. A minute's answers are kept, misses too, so taking
 * metaos-user away from someone takes as long in Discord as an access token lives on the pages.
 */
@Component
class DiscordUsers(
    @Value("\${spring.security.oauth2.resourceserver.jwt.issuer-uri}") issuer: String,
    @Value("\${metaos.discord.keycloak-client-id:metaos-discord}") private val clientId: String,
    @Value("\${metaos.discord.keycloak-client-secret:}") private val clientSecret: String,
    private val json: JsonMapper,
) {
    private val issuer = issuer.trimEnd('/')
    private val admin = this.issuer.replace("/realms/", "/admin/realms/")
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private class Kept(val user: DiscordUser?, val until: Long)

    private val kept = ConcurrentHashMap<String, Kept>()

    @Volatile
    private var accessToken: Pair<String, Long>? = null

    val enabled get() = clientSecret.isNotBlank()

    /** The MetaOS user with this Discord account, or null when nobody signed in with it, or they're disabled */
    fun find(discordId: String): DiscordUser? {
        val now = System.currentTimeMillis()
        kept[discordId]?.takeIf { it.until > now }?.let { return it.user }
        val user = lookUp(discordId)
        kept[discordId] = Kept(user, now + if (user != null) 60_000 else 30_000)
        if (kept.size > 5000) kept.entries.removeIf { it.value.until <= now }
        return user
    }

    /** The Discord accounts of everyone who's staff (who has metaos-user), by their Discord IDs, with their Keycloak IDs */
    fun staffDiscordIds(): Map<String, String> {
        val users = mutableListOf<JsonNode>()
        var first = 0
        do {
            val page = get("/roles/$APPROVED_ROLE/users?first=$first&max=200").toList()
            users += page
            first += 200
        } while (page.size == 200)
        return users.filter { it.path("enabled").asBoolean(true) }.mapNotNull { user ->
            val id = user.path("id").asString()
            get("/users/$id/federated-identity").firstOrNull { it.path("identityProvider").asString() == DISCORD_IDP }
                ?.path("userId")?.asString()?.let { it to id }
        }.toMap()
    }

    private fun lookUp(discordId: String): DiscordUser? {
        require(discordId.all(Char::isDigit)) { "Not a Discord ID: $discordId" }
        val user = get("/users?idpAlias=$DISCORD_IDP&idpUserId=$discordId&briefRepresentation=false&max=2")
            .firstOrNull { it.path("enabled").asBoolean(false) } ?: return null
        val id = user.path("id").asString()
        val roles: Set<String> = get("/users/$id/role-mappings/realm/composite").toList().map { role -> role.path("name").asString() }.toSet()
        val name = listOf("firstName", "lastName").mapNotNull { user.path(it).asString("").ifBlank { null } }.joinToString(" ").ifBlank { null }
        return DiscordUser(
            discordId = discordId,
            subject = id,
            username = user.path("username").asString("").ifBlank { null },
            name = name,
            email = user.path("email").asString("").ifBlank { null },
            emailVerified = user.path("emailVerified").asBoolean(false),
            roles = roles,
        )
    }

    private fun get(path: String): JsonNode {
        check(enabled) { "Discord's users can't be looked up: METAOS_DISCORD_CLIENT_SECRET isn't set" }
        fun send(token: String) = http.send(
            HttpRequest.newBuilder(URI.create(admin + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $token").header("Accept", "application/json").GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        var response = send(token())
        if (response.statusCode() == 401) {
            accessToken = null
            response = send(token())
        }
        check(response.statusCode() in 200..299) { "Keycloak answered ${response.statusCode()} for its users" }
        return json.readTree(response.body())
    }

    private fun token(): String {
        val now = System.currentTimeMillis()
        accessToken?.takeIf { it.second > now }?.let { return it.first }
        val form = mapOf("grant_type" to "client_credentials", "client_id" to clientId, "client_secret" to clientSecret)
            .entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val response = http.send(
            HttpRequest.newBuilder(URI.create("$issuer/protocol/openid-connect/token")).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        check(response.statusCode() == 200) { "Keycloak refused metaos-discord's sign-in (${response.statusCode()})" }
        val body = json.readTree(response.body())
        val token = body.path("access_token").asString()
        accessToken = token to now + (body.path("expires_in").asLong(60) - 15).coerceAtLeast(5) * 1000
        return token
    }
}
