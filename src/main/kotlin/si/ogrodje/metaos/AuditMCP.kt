package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.time.OffsetDateTime
import java.util.UUID

data class ColumnChange(val from: Any?, val to: Any?)
data class ChangeDto(
    // restore_link takes it, for a change that removed a link
    val id: Long,
    val at: OffsetDateTime,
    val table: String,
    val rowId: UUID,
    val operation: String,
    val changes: Map<String, ColumnChange>,
    val actor: String?,
    val actorId: String?,
    val client: String?,
    val tool: String?,
)

/** One row of audit_log: a row inserted, updated or deleted, as it was before and after (empty for none) */
data class AuditRow(
    val id: Long,
    val at: OffsetDateTime,
    val table: String,
    val rowId: UUID,
    val operation: String,
    val old: Map<String, Any?>,
    val new: Map<String, Any?>,
    val actor: String?,
    val actorId: String?,
    val client: String?,
    val tool: String?,
)

// Columns that change with every row and say nothing about what happened to it
private val BOOKKEEPING_COLUMNS = setOf("id", "created_at", "updated_at")

/** The columns that differ between a row's old and new values */
fun AuditRow.diff(): Map<String, ColumnChange> =
    (old.keys + new.keys).filter { it !in BOOKKEEPING_COLUMNS && old[it] != new[it] }
        .associateWith { ColumnChange(old[it], new[it]) }

private fun AuditRow.toDto() = ChangeDto(id, at, table, rowId, operation, diff(), actor, actorId, client, tool)

/**
 * Where an episode went out, as its history tells it: its posts, not its links, whose changes are the episode's, nor
 * their previews, which MetaOS fetches
 */
private val TOLD_DISTRIBUTIONS = """
    table_name = 'distributions'
    and coalesce(new_row ->> 'platform', old_row ->> 'platform') is null
    and (operation <> 'UPDATE' or (old_row - $DISTRIBUTION_PREVIEW_COLUMNS) is distinct from (new_row - $DISTRIBUTION_PREVIEW_COLUMNS))
""".trimIndent()

/**
 * The channel's videos, as the histories tell them: what someone did (a video MetaOS sent there for them, a change to
 * what it says about itself, or to whose it is), not what a look at the channel found, nor what YouTube made of it
 * since (its status, its thumbnail's address)
 */
// A writer's posts once they're published: what they write before isn't anyone else's (Posts.kt)
private val TOLD_POSTS = """
    table_name = 'posts' and coalesce(new_row ->> 'first_published_at', old_row ->> 'first_published_at') is not null
""".trimIndent()

private val TOLD_YOUTUBE = """
    table_name = 'youtube_videos'
    and actor_id is not null
    and (operation <> 'UPDATE'
         or old_row ->> 'title' is distinct from new_row ->> 'title'
         or old_row ->> 'description' is distinct from new_row ->> 'description'
         or old_row -> 'tags' is distinct from new_row -> 'tags'
         or old_row ->> 'episode_id' is distinct from new_row ->> 'episode_id')
""".trimIndent()

/**
 * Clips, as the histories tell them: what people did (made one, changed its title or spec, had its finals rendered,
 * took or dismissed an agent's suggestion, removed it), not how its renders went; an agent's suggestions as the run that
 * found them, once it's done, not each; and who a person said sits where in a video's cameras, not what the clipper
 * found
 */
private val TOLD_CLIPS = """
    ((table_name = 'clips'
      and ((operation = 'INSERT' and new_row ->> 'suggestion' is null)
           or operation = 'DELETE'
           or (operation = 'UPDATE'
               and (old_row ->> 'title' is distinct from new_row ->> 'title'
                    or old_row -> 'spec' is distinct from new_row -> 'spec'
                    or old_row ->> 'deleted_at' is distinct from new_row ->> 'deleted_at'
                    or old_row ->> 'accepted_at' is distinct from new_row ->> 'accepted_at'
                    or (new_row ->> 'status' = 'READY' and new_row ->> 'quality' = 'FINAL' and old_row ->> 'status' <> 'READY')))))
     or (table_name = 'clip_suggestion_runs' and operation = 'UPDATE' and new_row ->> 'status' = 'DONE'
         and old_row ->> 'status' <> 'DONE')
     or (table_name = 'clip_analyses' and operation = 'UPDATE' and coalesce(client, '') <> '$WORKFLOWS_CLIENT'
         and old_row -> 'angles' is distinct from new_row -> 'angles'))
""".trimIndent()

private const val DISTRIBUTION_PREVIEW_COLUMNS =
    "array['preview_status', 'preview_title', 'preview_description', 'preview_site', 'preview_published_at', " +
        "'preview_image_id', 'preview_error', 'previewed_at', 'updated_at']"

/** The audit trail (V6__audit_log.sql), for get_history and for the front-end's history (History.kt) */
@Component
class AuditLog(
    private val jdbcTemplate: JdbcTemplate,
    private val jsonMapper: JsonMapper,
) {

    private val toRow = RowMapper { rs, _ ->
        fun row(column: String) = rs.getString(column)?.let { jsonMapper.readValue<Map<String, Any?>>(it) }.orEmpty()
        AuditRow(
            id = rs.getLong("id"),
            at = rs.getObject("changed_at", OffsetDateTime::class.java),
            table = rs.getString("table_name"),
            rowId = rs.getObject("row_id", UUID::class.java),
            operation = rs.getString("operation"),
            old = row("old_row"),
            new = row("new_row"),
            actor = rs.getString("actor"),
            actorId = rs.getString("actor_id"),
            client = rs.getString("client"),
            tool = rs.getString("tool"),
        )
    }

    /**
     * Every change to an episode, person, session, show or organisation, oldest first, with people's roles on an
     * episode, the documents, Koofr and Dropbox folders linked to an episode or session, the comments in an episode's or
     * session's discussion, the votes on an idea, an episode's video and audio, its clips and where it went out (its posts), the accounts linked to a
     * person, where people work, the organisations that supported an episode, and episodes
     * moving in and out of a session or show
     */
    fun history(id: UUID): List<AuditRow> =
        jdbcTemplate.query(
            """
            select * from audit_log
            where row_id = ?
               or (table_name in ('episode_people', 'episode_documents', 'episode_koofr_folders', 'episode_dropbox_folders', 'episode_media',
                                  'transcripts', 'transcript_edits')
                   and ? in (old_row ->> 'episode_id', new_row ->> 'episode_id', old_row ->> 'person_id', new_row ->> 'person_id'))
               or (table_name in ('session_documents', 'session_koofr_folders', 'session_dropbox_folders')
                   and ? in (old_row ->> 'session_id', new_row ->> 'session_id'))
               or (table_name = 'idea_votes' and ? in (old_row ->> 'episode_id', new_row ->> 'episode_id'))
               or (table_name = 'post_votes' and ? in (old_row ->> 'post_id', new_row ->> 'post_id'))
               or ($TOLD_POSTS and ? in (old_row ->> 'person_id', new_row ->> 'person_id'))
               or (table_name = 'comments'
                   and ? in (old_row ->> 'episode_id', new_row ->> 'episode_id', old_row ->> 'session_id', new_row ->> 'session_id'))
               or ($TOLD_DISTRIBUTIONS and ? in (old_row ->> 'episode_id', new_row ->> 'episode_id'))
               or (table_name = 'accounts'
                   and old_row ->> 'person_id' is distinct from new_row ->> 'person_id'
                   and ? in (old_row ->> 'person_id', new_row ->> 'person_id'))
               or (table_name = 'events' and coalesce(client, '') <> '$WORKFLOWS_CLIENT'
                   and ? in (old_row ->> 'organisation_id', new_row ->> 'organisation_id'))
               or ($TOLD_YOUTUBE and ? in (old_row ->> 'episode_id', new_row ->> 'episode_id'))
               or ($TOLD_CLIPS and ? in (old_row ->> 'episode_id', new_row ->> 'episode_id'))
               or (table_name in ('person_organisations', 'episode_organisations')
                   and ? in (old_row ->> 'person_id', new_row ->> 'person_id', old_row ->> 'episode_id', new_row ->> 'episode_id',
                             old_row ->> 'organisation_id', new_row ->> 'organisation_id'))
               or (table_name = 'episodes'
                   and ((old_row ->> 'session_id' is distinct from new_row ->> 'session_id'
                         and ? in (old_row ->> 'session_id', new_row ->> 'session_id'))
                     or (old_row ->> 'show_id' is distinct from new_row ->> 'show_id'
                         and ? in (old_row ->> 'show_id', new_row ->> 'show_id'))
                     or (old_row ->> 'recommended_by' is distinct from new_row ->> 'recommended_by'
                         and ? in (old_row ->> 'recommended_by', new_row ->> 'recommended_by'))))
            order by id
            """.trimIndent(),
            toRow, id, id.toString(), id.toString(), id.toString(), id.toString(), id.toString(), id.toString(), id.toString(),
            id.toString(), id.toString(), id.toString(), id.toString(), id.toString(), id.toString(), id.toString(), id.toString(),
        )

    fun recent(limit: Int): List<AuditRow> =
        jdbcTemplate.query("select * from audit_log order by id desc limit ?", toRow, limit)

    /**
     * The latest changes to episodes, sessions and people and to what's linked to them, newest first: those their
     * histories tell, without sign-ins kept up to date at sign-in, which change no link (AccountsFilter)
     */
    fun recentTold(limit: Int): List<AuditRow> =
        jdbcTemplate.query("select * from audit_log where $TOLD order by id desc limit ?", toRow, limit)

    /**
     * What the histories tell after [after], oldest first, up to [limit], as [recentTold] has them: those that
     * started [settled] ago, as a transaction that started earlier may still commit a lower ID (DiscordFeed)
     */
    fun toldAfter(after: Long, limit: Int, settled: java.time.Duration): List<AuditRow> =
        jdbcTemplate.query(
            "select * from audit_log where id > ? and changed_at < now() - make_interval(secs => ?) and ($TOLD) order by id limit ?",
            toRow, after, settled.toSeconds().toDouble(), limit,
        )

    /** The latest change's ID, where a feed starts */
    fun latestId(): Long = jdbcTemplate.queryForObject("select coalesce(max(id), 0) from audit_log", Long::class.java) ?: 0

    private companion object {
        // The changes the histories tell, without sign-ins kept up to date at sign-in, which change no link (AccountsFilter)
        val TOLD = """
            (table_name in ('episodes', 'sessions', 'people', 'episode_people', 'episode_documents', 'session_documents',
                                 'episode_koofr_folders', 'session_koofr_folders', 'episode_dropbox_folders',
                                 'session_dropbox_folders', 'comments', 'episode_media', 'transcripts', 'organisations',
                                 'person_organisations', 'episode_organisations', 'idea_votes', 'post_votes')
               or (table_name = 'accounts' and old_row ->> 'person_id' is distinct from new_row ->> 'person_id')
               or ($TOLD_DISTRIBUTIONS)
               or (table_name = 'events' and coalesce(client, '') <> '$WORKFLOWS_CLIENT')
               or ($TOLD_YOUTUBE)
               or ($TOLD_CLIPS)
               or ($TOLD_POSTS))
            """.trimIndent()
    }

    fun find(id: Long): AuditRow? = jdbcTemplate.query("select * from audit_log where id = ?", toRow, id).singleOrNull()

    /** The clients some rows of a table were inserted through, by row, but MetaOS's own pages (metaos-ui) */
    fun creatingClients(table: String, rowIds: Collection<UUID>): Map<UUID, String> =
        if (rowIds.isEmpty()) emptyMap()
        else jdbcTemplate.query(
            "select row_id, client from audit_log where table_name = ? and operation = 'INSERT' and client is not null " +
                "and client not in ('', 'metaos-ui') and row_id in (${rowIds.joinToString { "?" }})",
            { rs, _ -> rs.getObject("row_id", UUID::class.java) to rs.getString("client") },
            table, *rowIds.toTypedArray(),
        ).toMap()

    /** The MCP tools some rows of a table were inserted with, by row; those inserted another way are left out */
    fun creatingTools(table: String, rowIds: Collection<UUID>): Map<UUID, String> =
        if (rowIds.isEmpty()) emptyMap()
        else jdbcTemplate.query(
            "select row_id, tool from audit_log where table_name = ? and operation = 'INSERT' and tool is not null " +
                "and row_id in (${rowIds.joinToString { "?" }})",
            { rs, _ -> rs.getObject("row_id", UUID::class.java) to rs.getString("tool") },
            table, *rowIds.toTypedArray(),
        ).toMap()
}

@Component
class AuditMCP(private val auditLog: AuditLog) {

    @McpTool(
        name = "get_history",
        annotations = McpTool.McpAnnotations(
            title = "Get history",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "List every change to an episode, person, session, show or organisation, oldest first: what " +
            "changed, when, by whom, through which MCP client and tool. Includes people's roles on an episode, the " +
            "documents, Koofr and Dropbox folders linked to an episode or session, the comments in an episode's or " +
            "session's discussion, the votes on an idea, an episode's video and audio, the accounts linked to and unlinked from a person, " +
            "where people work, the organisations that supported an episode, episodes moving in and out of a session " +
            "or show and the episodes a person is credited with recommending. Soft deletes show up as updates that set deleted_at; " +
            "a removed link comes back with restore_link and the ID of the change that removed it"
    )
    fun history(@McpToolParam(description = "ID of the episode, person, session, show or organisation") id: UUID): List<ChangeDto> =
        auditLog.history(id).map { it.toDto() }

    @McpTool(
        name = "list_recent_changes",
        annotations = McpTool.McpAnnotations(
            title = "List recent changes",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "List the latest changes to all data, newest first"
    )
    fun recentChanges(
        @McpToolParam(description = "How many changes to list, 20 by default", required = false) limit: Int?,
    ): List<ChangeDto> = auditLog.recent((limit ?: 20).coerceIn(1, 200)).map { it.toDto() }
}
