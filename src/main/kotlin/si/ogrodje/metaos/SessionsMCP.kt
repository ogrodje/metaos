package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

// cancelledAt is when it was called off (cancel_session), and cancelReason why; both null while it's on
data class SessionDto(
    val id: UUID?,
    val date: LocalDate,
    val name: String?,
    val location: String?,
    val address: String?,
    val cancelledAt: OffsetDateTime? = null,
    val cancelReason: String? = null,
)

fun Session.toDto() = SessionDto(id, date, name, location, address, cancelledAt, cancelReason)

@Component
class SessionsMCP(
    private val sessions: SessionsRepository,
    private val changes: Sessions,
    private val episodes: EpisodesRepository,
) {

    @McpTool(
        name = "list_sessions",
        annotations = McpTool.McpAnnotations(
            title = "List sessions",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "List all sessions, newest first, cancelled ones too (cancelledAt, cancelReason)"
    )
    fun list(): List<SessionDto> = sessions.findAllByOrderByDateDesc().map { it.toDto() }

    @Transactional
    @McpTool(
        name = "create_session",
        annotations = McpTool.McpAnnotations(
            title = "Create session",
            readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false
        ),
        description = "Create a new recording session: its date, what it's called, where it is and the address. " +
            "Without a name it goes by its location"
    )
    fun create(
        @McpToolParam(description = "Date of the session, e.g. 2026-10-19") date: LocalDate,
        @McpToolParam(description = "What the session is called, e.g. AWS Community Day Adria 2026", required = false) name: String? = null,
        @McpToolParam(description = "Location, e.g. the name of the venue", required = false) location: String?,
        @McpToolParam(description = "Street address of the location", required = false) address: String?,
    ): SessionDto = changes.create(date, name, location, address).toDto()

    @Transactional
    @McpTool(
        name = "update_session",
        annotations = McpTool.McpAnnotations(
            title = "Update session",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Change a session's date, name, location or address. Omitted fields are left as they are"
    )
    fun update(
        @McpToolParam(description = "Session ID") sessionId: UUID,
        @McpToolParam(description = "Date of the session, e.g. 2026-10-19", required = false) date: LocalDate?,
        @McpToolParam(
            description = "What the session is called; empty to clear, after which it goes by its location", required = false
        ) name: String? = null,
        @McpToolParam(description = "Location, e.g. the name of the venue; empty to clear", required = false) location: String?,
        @McpToolParam(description = "Street address of the location; empty to clear", required = false) address: String?,
    ): SessionDto = changes.update(sessionId, date, name, location, address).toDto()

    @Transactional
    @McpTool(
        name = "cancel_session",
        annotations = McpTool.McpAnnotations(
            title = "Cancel session",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Call off a recording session that won't happen, saying why. Unlike delete_session, it stays, with " +
            "its episodes, docs, folders and discussion, marked cancelled. Its episodes that weren't recorded yet (IDEA, " +
            "PLANNED, SCHEDULED, ON_HOLD) are cancelled with it: to record one another day, move it to another session " +
            "first (set_episode_session). A session an episode was recorded in happened, so it can't be cancelled. " +
            "Cancelling a cancelled session only changes why. reinstate_session takes it back"
    )
    fun cancel(
        @McpToolParam(description = "Session ID") sessionId: UUID,
        @McpToolParam(
            description = "Why it won't happen, e.g. the guest's employer didn't allow it; shown on its page", required = false
        ) reason: String? = null,
    ): SessionDto = changes.cancel(sessionId, reason).toDto()

    @Transactional
    @McpTool(
        name = "reinstate_session",
        annotations = McpTool.McpAnnotations(
            title = "Reinstate session",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Take a session's cancellation back: it's on again, and the episodes cancelling it cancelled are " +
            "back at the status they had (unless their status or session has changed since). One that isn't cancelled " +
            "stays as it is"
    )
    fun reinstate(@McpToolParam(description = "Session ID") sessionId: UUID): SessionDto =
        changes.reinstate(sessionId).toDto()

    @Transactional
    @McpTool(
        name = "delete_session",
        annotations = McpTool.McpAnnotations(
            title = "Delete session",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Soft-delete a session. Its episodes are kept and taken out of the session"
    )
    fun delete(@McpToolParam(description = "Session ID") sessionId: UUID): SessionDto? =
        sessions.findByIdOrNull(sessionId)?.also { session ->
            episodes.findBySessionOrderByCodeDesc(session).forEach { it.session = null }
            sessions.delete(session)
        }?.toDto()

    @Transactional
    @McpTool(
        name = "restore_session",
        annotations = McpTool.McpAnnotations(
            title = "Restore session",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Bring back a soft-deleted session, with the episodes deleting it took out of it " +
            "(unless they have been deleted or moved since)"
    )
    fun restore(@McpToolParam(description = "Session ID") sessionId: UUID): SessionDto {
        require(sessions.restore(sessionId) == 1) { "There is no deleted session $sessionId" }
        episodes.reattachToSession(sessionId)
        return requireNotNull(sessions.findByIdOrNull(sessionId)).toDto()
    }

    @Transactional(readOnly = true)
    @McpTool(
        name = "list_session_episodes",
        annotations = McpTool.McpAnnotations(
            title = "List session episodes",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "List the episodes of a session, latest season and episode first"
    )
    fun listEpisodes(@McpToolParam(description = "Session ID") sessionId: UUID): List<EpisodeDto> {
        val session = requireNotNull(sessions.findByIdOrNull(sessionId)) { "Session $sessionId not found" }
        return episodes.findBySessionOrderByCodeDesc(session).map { it.toDto() }
    }

    @Transactional
    @McpTool(
        name = "set_episode_session",
        annotations = McpTool.McpAnnotations(
            title = "Set episode session",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Move an episode into a session, or take it out of the session it is in. A cancelled session takes " +
            "no episodes"
    )
    fun setEpisodeSession(
        @McpToolParam(description = EPISODE_REF) code: String,
        @McpToolParam(description = "Session ID; omit to take the episode out of its session", required = false) sessionId: UUID?,
    ): EpisodeDto {
        val episode = requireNotNull(episodes.findByRef(code)) { "Episode $code not found" }
        episode.session = sessionId?.let { id ->
            requireNotNull(sessions.findByIdOrNull(id)) { "Session $id not found" }.also {
                require(!it.cancelled) { "Session $id is cancelled: reinstate it first (reinstate_session), or choose another" }
            }
        }
        return episode.toDto()
    }
}
