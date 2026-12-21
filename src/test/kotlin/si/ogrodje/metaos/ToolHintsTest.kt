package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.core.type.classreading.CachingMetadataReaderFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every MCP tool has a title and says what it does to what's there, so clients show it by name and those that honour
 * the hints ask before a destructive call even when the user auto-approves the rest. Spring AI's defaults are the
 * cautious ones (destructive, not idempotent, open world), and it sends all four hints, also those left out, so this
 * checks every tool's against what its name says it does.
 * - readOnlyHint: only reads. Those also say they're idempotent and not destructive, as ChatGPT wants them explicit.
 *   So does prepare_patreon_post, which checks a draft is ready for a person to publish.
 * - destructiveHint: changes or removes what's there. Adding isn't, a comment included (add_episode_distribution is, as
 *   it changes the entry a URL has, or one of the episode's links), nor is restore_link, which only
 *   puts a removed link back as it was, nor start_image_upload, which only makes a place to upload to, nor
 *   generate_episode_artwork, which only adds drafts, nor prepare_episode_for_clips, which only fetches and transcribes
 *   what an episode hasn't got, nor suggest_clips, which only adds an agent's suggestions, nor export_youtube_videos,
 *   which only asks Google for an export of the channel's videos, nor fetch_missing_episode_videos, which only fetches
 *   the videos episodes haven't got; the other restore_* can rename, recode or clear the email of what they bring back.
 * - idempotentHint: a second call changes nothing more. Only creating episodes, people, sessions, organisations, events, clips, posts and Patreon drafts,
 *   commenting, asking for clips' suggestions (more each time), starting an upload (a new place each time) and drafting artwork (new drafts each time) isn't: the others find what's there (shows by name, folders and files by path, links) and fail or
 *   keep it.
 * - openWorldHint: reaches out to anyone, or changes what's public elsewhere. Setting a picture is: it may fetch it from anywhere on the web and publishes it at
 *   the public bucket, a draft of artwork too; and logging where an episode went out, or setting its link, changing one or fetching its preview
 *   again, as MetaOS fetches its page, from anywhere on the web, and publishes its picture; and refreshing events, as the
 *   scrapers read the organisers' pages. So is every change in Patreon, which reaches published posts too, and one of a YouTube
 *   video's title, description, tags or thumbnail, or of an event on the Events page, which anyone sees, and publishing a post, taking one off or hiding
 *   it (Posts.kt), or a picture for one, which anyone then reads; not a draft, a vote or a handle. Drive, Dropbox and Koofr aren't, as MetaOS works
 *   only in the folders shared with its bot.
 */
class ToolHintsTest {

    private data class Hints(
        val name: String,
        val title: String,
        val readOnly: Boolean,
        val destructive: Boolean,
        val idempotent: Boolean,
        val openWorld: Boolean,
    )

    // Read from the class files: a component scan would skip the integrations that are off without their credentials
    private val tools = CachingMetadataReaderFactory().let { readers ->
        PathMatchingResourcePatternResolver().getResources("classpath*:si/ogrodje/metaos/**/*.class")
            .flatMap { readers.getMetadataReader(it).annotationMetadata.getAnnotatedMethods(McpTool::class.java.name) }
            .map {
                val tool = it.annotations.get(McpTool::class.java)
                val hints = tool.getAnnotation("annotations", McpTool.McpAnnotations::class.java)
                Hints(
                    tool.getString("name"),
                    hints.getString("title"),
                    hints.getBoolean("readOnlyHint"),
                    hints.getBoolean("destructiveHint"),
                    hints.getBoolean("idempotentHint"),
                    hints.getBoolean("openWorldHint"),
                )
            }
    }

    private val reads = Regex("^(list_|get_|read_|search|view_)|^(whoami|my_episodes|prepare_patreon_post)$")
    private val adds = Regex("^(create_|link_|assign_|comment_on_)|^(match_episode_documents|restore_link|start_image_upload|generate_episode_artwork|prepare_episode_for_clips|suggest_clips|export_youtube_videos|fetch_missing_episode_videos)$")
    private val repeatsAdd = setOf(
        "create_episode", "create_person", "create_session", "create_organisation", "create_event", "comment_on_episode", "comment_on_session", "create_patreon_draft",
        "start_image_upload", "generate_episode_artwork", "create_clip", "suggest_clips", "create_post",
    )
    private val openWorld = setOf(
        "set_episode_image", "set_person_avatar", "set_organisation_logo", "use_artwork_draft", "set_episode_link", "add_episode_distribution", "update_episode_distribution",
        "refresh_distribution_preview", "refresh_events",
        "create_patreon_draft", "update_patreon_post", "set_patreon_post_media", "set_patreon_post_image", "delete_patreon_post",
        "update_youtube_video", "set_youtube_video_thumbnail", "create_event", "update_event",
        "publish_post", "unpublish_post", "archive_post", "unarchive_post", "delete_post", "add_post_image", "hide_post", "unhide_post",
    )

    private fun List<Hints>.names() = map { it.name }.sorted()

    @Test
    fun `every tool has a title`() {
        assertTrue(tools.size > 80, "found ${tools.size} tools")
        assertEquals(emptyList(), tools.filter { it.title.isBlank() }.names())
    }

    @Test
    fun `tools that only read say so, and only they do`() {
        assertEquals(tools.filter { reads.containsMatchIn(it.name) }.names(), tools.filter { it.readOnly }.names())
        assertEquals(emptyList(), tools.filter { it.readOnly && (it.destructive || !it.idempotent) }.names())
    }

    @Test
    fun `tools that only add aren't marked destructive, and every other change is`() {
        val changes = tools.filterNot { it.readOnly }
        assertEquals(
            changes.filter { adds.containsMatchIn(it.name) }.names(),
            changes.filterNot { it.destructive }.names(),
        )
    }

    @Test
    fun `only the tools that add again on a second call aren't idempotent`() {
        assertEquals(repeatsAdd.sorted(), tools.filterNot { it.idempotent }.names())
    }

    @Test
    fun `only the tools that reach the open world or change what's public are open world`() {
        assertEquals(openWorld.sorted(), tools.filter { it.openWorld }.names())
    }
}
