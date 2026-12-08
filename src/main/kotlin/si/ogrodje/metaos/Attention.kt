package si.ogrodje.metaos

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

// As the front-end's (fe/src/attention.ts): how far ahead a recording should have its guest confirmed and a doc, how
// long after its recording an episode that isn't out is worth asking about, and how soon after its release it should
// be on YouTube or Patreon
const val SOON_DAYS = 14L
const val LONG_IN_PRODUCTION_DAYS = 60L
const val DISTRIBUTED_DAYS = 3L

// How far back a release that isn't on YouTube or Patreon is still asked about, as Home asks only of the latest ones
private const val RELEASES_ASKED_DAYS = 30L

/** What needs attention of an episode, in Slovenian, as Home says it, with the day it's about */
data class Concern(
    val episodeId: UUID,
    val code: String?,
    val title: String,
    val status: EpisodeStatus,
    val reasons: List<String>,
    val date: LocalDate?,
    val rank: Long,
)

/**
 * What needs the team's attention, by Home's rules (fe/src/attention.ts, which has to change with these): episodes
 * whose recording date passed while they're still to be recorded, or whose session was called off; recordings in the
 * next two weeks without a confirmed guest (where someone's asked) or a doc; episodes recorded 60 days ago that aren't
 * out; and those released 3 days ago that aren't on YouTube or Patreon. For Iva's /attention and its morning post.
 */
@Component
class Attention(private val jdbcTemplate: JdbcTemplate) {

    fun concerns(today: LocalDate = LocalDate.now(LJUBLJANA), episodeId: UUID? = null): List<Concern> =
        jdbcTemplate.query(
            """
            select e.id, e.code, e.title, e.status, coalesce(e.recording_date, s.date) as day, s.cancelled_at is not null as cancelled,
                   e.aired_date, e.youtube_url is not null or e.patreon_url is not null
                       or exists(select 1 from distributions d where d.episode_id = e.id and d.channel in ('YOUTUBE', 'PATREON')) as distributed,
                   exists(select 1 from episode_documents d where d.episode_id = e.id)
                       or exists(select 1 from session_documents d where d.session_id = s.id) as has_doc,
                   exists(select 1 from episode_people p where p.episode_id = e.id and p.role = 'CANDIDATE') as has_candidates,
                   exists(select 1 from episode_people p where p.episode_id = e.id and p.role = 'GUEST') as has_guests
            from episodes e
                left join sessions s on s.id = e.session_id and s.deleted_at is null
            where e.deleted_at is null
              and e.status in ('IDEA', 'PLANNED', 'SCHEDULED', 'RECORDED', 'IN_PRODUCTION', 'READY', 'EARLY_ACCESS', 'PUBLISHED')
              and (cast(? as uuid) is null or e.id = cast(? as uuid))
            """.trimIndent(),
            { rs, _ ->
                Row(
                    id = rs.getObject("id", UUID::class.java),
                    code = rs.getString("code"),
                    title = rs.getString("title"),
                    status = EpisodeStatus.valueOf(rs.getString("status")),
                    day = rs.getObject("day", LocalDate::class.java),
                    cancelled = rs.getBoolean("cancelled"),
                    aired = rs.getObject("aired_date", LocalDate::class.java),
                    distributed = rs.getBoolean("distributed"),
                    hasDoc = rs.getBoolean("has_doc"),
                    hasCandidates = rs.getBoolean("has_candidates"),
                    hasGuests = rs.getBoolean("has_guests"),
                )
            },
            episodeId, episodeId,
        ).mapNotNull { it.concern(today) }.sortedBy { it.rank }

    private data class Row(
        val id: UUID, val code: String?, val title: String, val status: EpisodeStatus, val day: LocalDate?, val cancelled: Boolean,
        val aired: LocalDate?, val distributed: Boolean, val hasDoc: Boolean, val hasCandidates: Boolean, val hasGuests: Boolean,
    ) {
        fun concern(today: LocalDate): Concern? {
            fun of(reasons: List<String>, date: LocalDate?, rank: Long) =
                reasons.takeIf { it.isNotEmpty() }?.let { Concern(id, code, title, status, it, date, rank) }
            return when (status) {
                EpisodeStatus.IDEA, EpisodeStatus.PLANNED, EpisodeStatus.SCHEDULED -> {
                    val day = day ?: return null
                    val days = ChronoUnit.DAYS.between(today, day)
                    if (cancelled) return of(listOf(SESSION_CANCELLED), day, minOf(days, 0) - 100_000)
                    val reasons = buildList {
                        if (days < 0) add("Datum snemanja je minil, a je še vedno ${status.label().lowercase()}")
                        else if (days <= SOON_DAYS) {
                            if (hasCandidates && !hasGuests) add("Gost ni potrjen")
                            if (!hasDoc) add("Ni dokumenta")
                        }
                    }
                    of(reasons, day, if (days < 0) days - 100_000 else days)
                }
                EpisodeStatus.PUBLISHED -> {
                    val aired = aired ?: return null
                    val days = ChronoUnit.DAYS.between(aired, today)
                    if (distributed || days < DISTRIBUTED_DAYS || days > RELEASES_ASKED_DAYS) return null
                    of(listOf("Objavljena pred $days ${slovenianPlural(days, "dnem", "dnevoma", "dnevi", "dnevi")}, a še ni na YouTubu ali Patreonu"), aired, 50_000 - days)
                }
                else -> {
                    val day = day ?: return null
                    val days = ChronoUnit.DAYS.between(day, today)
                    if (days < LONG_IN_PRODUCTION_DAYS) return null
                    of(listOf("Posneta pred $days ${slovenianPlural(days, "dnem", "dnevoma", "dnevi", "dnevi")}, še ni objavljena"), day, 100_000 - days)
                }
            }
        }
    }

    private companion object {
        const val SESSION_CANCELLED = "Snemanje je preklicano: epizodo prestavite v drugo ali pa jo prav tako prekličite"
    }
}

/** Slovenian's four forms of a count: one, two, three and four, the rest (fe/src/i18n.ts's slovenianPlural) */
fun slovenianPlural(n: Long, one: String, two: String, few: String, other: String): String = when (n % 100) {
    1L -> one
    2L -> two
    3L, 4L -> few
    else -> other
}

/** An episode's stage, as the pages name it in Slovenian */
fun EpisodeStatus.label(): String = when (this) {
    EpisodeStatus.IDEA -> "Ideja"
    EpisodeStatus.PLANNED -> "Načrtovana"
    EpisodeStatus.SCHEDULED -> "Na urniku"
    EpisodeStatus.RECORDED -> "Posneta"
    EpisodeStatus.IN_PRODUCTION -> "V produkciji"
    EpisodeStatus.READY -> "Pripravljena"
    EpisodeStatus.EARLY_ACCESS -> "Zgodnji dostop"
    EpisodeStatus.PUBLISHED -> "Objavljena"
    EpisodeStatus.ON_HOLD -> "Na čakanju"
    EpisodeStatus.CANCELLED -> "Preklicana"
}

/** Someone's role on an episode, as the pages name it in Slovenian */
fun Role.label(): String = when (this) {
    Role.HOST -> "voditelj"
    Role.CO_HOST -> "sovoditelj"
    Role.GUEST -> "gost"
    Role.PRODUCER -> "producent"
    Role.CONSULTANT -> "svetovalec"
    Role.DESIGNER -> "oblikovalec"
    Role.CANDIDATE -> "kandidat"
}
