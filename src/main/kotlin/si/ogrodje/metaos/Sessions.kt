package si.ogrodje.metaos

import jakarta.persistence.*
import org.hibernate.annotations.SoftDelete
import org.hibernate.annotations.SoftDeleteType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

@Entity
@Table(name = "sessions")
@SoftDelete(strategy = SoftDeleteType.TIMESTAMP, columnName = "deleted_at")
class Session(
    @Column(nullable = false) var date: LocalDate,
    @Column(nullable = true, columnDefinition = "text") var location: String?,
    @Column(nullable = true, columnDefinition = "text") var address: String?,
    // What it's called, e.g. AWS Community Day Adria 2026, apart from where it is. Without one it goes by its location,
    // else by its date (History.kt, the front-end's sessionTitle)
    @Column(nullable = true, columnDefinition = "text") var name: String? = null,
) {

    // Called off (Sessions.cancel), and why: it stays, with its episodes, until it's reinstated
    var cancelledAt: OffsetDateTime? = null
    @Column(columnDefinition = "text") var cancelReason: String? = null

    val cancelled: Boolean get() = cancelledAt != null

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    override fun equals(other: Any?) = this === other || (other is Session && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "Session(id=$id, date=$date, name=$name, location=$location)"
}

interface SessionsRepository : JpaRepository<Session, UUID> {
    fun findAllByOrderByDateDesc(): List<Session>

    // Soft-deleted sessions are hidden from JPA queries, so restoring one takes native SQL
    @Modifying(clearAutomatically = true)
    @Query("update sessions set deleted_at = null where id = :id and deleted_at is not null", nativeQuery = true)
    fun restore(id: UUID): Int
}

// An episode in a session that's cancelled which wasn't recorded yet is cancelled with it; one that was recorded says
// the session happened, so it isn't cancelled
private val NOT_RECORDED = setOf(EpisodeStatus.IDEA, EpisodeStatus.PLANNED, EpisodeStatus.SCHEDULED, EpisodeStatus.ON_HOLD)
private val RECORDED = setOf(
    EpisodeStatus.RECORDED, EpisodeStatus.IN_PRODUCTION, EpisodeStatus.READY, EpisodeStatus.EARLY_ACCESS, EpisodeStatus.PUBLISHED,
)

/**
 * Changes to sessions, for MCP (SessionsMCP) and GraphQL (SessionsGraphQL) alike. Text is trimmed, and empty text clears
 * a field; what's left out (null) is left as it is.
 */
@Component
class Sessions(private val sessions: SessionsRepository, private val episodes: EpisodesRepository) {

    @Transactional
    fun create(date: LocalDate, name: String?, location: String?, address: String?): Session =
        sessions.save(Session(date = date, location = location.cleared(), address = address.cleared(), name = name.cleared()))

    @Transactional
    fun update(id: UUID, date: LocalDate? = null, name: String? = null, location: String? = null, address: String? = null): Session {
        val session = find(id)
        date?.let { session.date = it }
        name?.let { session.name = it.cleared() }
        location?.let { session.location = it.cleared() }
        address?.let { session.address = it.cleared() }
        return session
    }

    /**
     * Calls off a session that won't happen, saying why. Unlike deleting it, it stays where it was, with its episodes,
     * docs, folders and discussion, known to be off. Its episodes that weren't recorded yet are cancelled with it
     * (EpisodeStatus.CANCELLED); one to record another day is moved to another session first. A session an episode was
     * recorded in happened, so isn't cancelled. Cancelling one that is changes only why, when [reason] is given.
     */
    @Transactional
    fun cancel(id: UUID, reason: String?): Session {
        val session = find(id)
        if (session.cancelled) {
            reason?.let { session.cancelReason = it.cleared() }
            return session
        }
        val inIt = episodes.findBySessionOrderByCodeDesc(session)
        val recorded = inIt.filter { it.status in RECORDED }.map { it.label }
        require(recorded.isEmpty()) {
            "The session happened: ${recorded.joinToString()} ${if (recorded.size == 1) "was" else "were"} recorded in it. " +
                "Cancel its episodes that weren't instead (set_episode_status), or move the recorded ones out of it first"
        }
        inIt.filter { it.status in NOT_RECORDED }.forEach { it.status = EpisodeStatus.CANCELLED }
        // As Postgres keeps it, so it reads back the same
        session.cancelledAt = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)
        session.cancelReason = reason.cleared()
        return session
    }

    /**
     * Takes a session's cancellation back: it's on again, and the episodes cancelling it cancelled are back at the
     * status they had, unless they've changed status or session since. Reinstating one that isn't cancelled does nothing.
     */
    @Transactional
    fun reinstate(id: UUID): Session {
        val session = find(id)
        if (!session.cancelled) return session
        // Before the session's cancellation is cleared, as it finds the episodes by it; it clears what JPA holds
        episodes.uncancelWithSession(id)
        return find(id).apply {
            cancelledAt = null
            cancelReason = null
        }
    }

    private fun find(id: UUID): Session = requireNotNull(sessions.findByIdOrNull(id)) { "Session $id not found" }

    private fun String?.cleared(): String? = this?.trim()?.ifEmpty { null }
}
