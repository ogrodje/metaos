package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A post as assistants get it: a list's without its text, one on its own with it and its author's draft */
data class PostOutDto(
    val id: UUID,
    val author: String?,
    val authorId: UUID,
    val handle: String?,
    // Its page on the site, once it's published
    val url: String?,
    val slug: String?,
    val status: PostStatus,
    val title: String,
    val summary: String?,
    // Markdown
    val body: String?,
    val language: String,
    val publishedAt: String?,
    val firstPublishedAt: String?,
    val editedAt: String?,
    // When its author archived it: still at its address, no longer current, taking no more votes
    val archivedAt: String?,
    val hidden: Boolean,
    val hiddenReason: String?,
    val mine: Boolean,
    val draft: PostDraftDto?,
    val votes: VotesOutDto,
)

/** A picture published for a post, as assistants get it */
data class PostImageOutDto(val url: String, val markdown: String, val width: Int, val height: Int, val post: PostOutDto)

private const val POST_REF = "The post's ID, or its address: https://ogrodje.si/people/<handle>/<slug>, /people/<handle>/<slug> or <handle>/<slug>"
private const val MARKDOWN = "Markdown, as GitHub's: headings, lists, links, code, quotes, tables. Pictures show only from " +
    "Ogrodje's media (add_post_image gives their Markdown); others are links"
// Text that's there, not only spaces
private fun String?.given() = this?.trim()?.ifEmpty { null }

private const val WRITERS = "Writers only: staff, and members Ogrodje's team turned writing on for."

/**
 * Posts over MCP (Posts.kt): members read and vote on them; writers write and publish their own, at once, as no one
 * approves a post (WRITER_TOOLS, which members who aren't writers aren't listed); staff turn writing on and hide posts.
 * Each change is a transaction of its own, so the audit log has the tool's name (AuditingTransactionManager).
 */
@Component
class PostsMCP(
    private val posts: Posts,
    private val votes: PostVotes,
    private val people: PeopleRepository,
    private val uploads: ObjectProvider<ImageUploads>,
    private val images: ObjectProvider<Images>,
) {

    private fun out(of: List<PostDto>, withBody: Boolean): List<PostOutDto> {
        val names = people.findAllById(of.map { it.personId }.toSet()).associate { it.id to it.name }
        val votesOf = votes.on(of.map { it.id })
        return of.map {
            PostOutDto(
                it.id, names[it.personId], it.personId, it.handle, posts.url(it.path), it.slug, it.status, it.title, it.summary,
                it.body.takeIf { withBody }, it.language, it.publishedAt?.toString(), it.firstPublishedAt?.toString(),
                it.editedAt?.toString(), it.archivedAt?.toString(), it.hidden, it.hiddenReason, it.mine, it.draft.takeIf { withBody },
                votesOf.getValue(it.id).out(),
            )
        }
    }

    private fun out(post: PostDto) = out(listOf(post), withBody = true).single()

    // By its ID or its address, as whoever's asking may see it
    private fun find(ref: String): PostDto {
        val text = ref.trim()
        runCatching { UUID.fromString(text) }.getOrNull()?.let { id -> return requireNotNull(posts.find(id)) { "Post $ref not found" } }
        val parts = text.substringAfter("://").let { if (text.contains("://")) it.substringAfter('/') else it }
            .removePrefix("/").removePrefix("en/").removePrefix("people/").trimEnd('/').split('/')
        require(parts.size == 2) { "A post is its ID, or its address: /people/<handle>/<slug>" }
        return requireNotNull(posts.at(parts[0], parts[1])?.post) { "Post $ref not found" }
    }

    @McpTool(
        name = "list_posts",
        annotations = McpTool.McpAnnotations(
            title = "List posts",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "The posts writers published on ogrodje.si, the newest first, without their text (get_post has it): " +
            "everyone's, or one writer's by their handle. Staff also list those they hid (hidden)"
    )
    fun listPosts(
        @McpToolParam(description = "A writer's handle, e.g. ana-novak; everyone's when omitted", required = false) handle: String?,
        @McpToolParam(description = "How many, up to 100; 20 when omitted", required = false) limit: Int?,
        @McpToolParam(description = "How many to skip, for the next ones", required = false) offset: Int?,
        @McpToolParam(description = "Staff only: the published posts staff hid instead", required = false) hidden: Boolean?,
    ): List<PostOutDto> {
        if (hidden == true) return out(posts.hidden(), withBody = false)
        val person = handle?.takeIf { it.isNotBlank() }?.let { requireNotNull(posts.writerOf(it)) { "Nobody has the handle $it" } }
        return out(posts.published(person?.id, limit ?: 20, offset ?: 0), withBody = false)
    }

    @McpTool(
        name = "get_post",
        annotations = McpTool.McpAnnotations(
            title = "Get post",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "A post with its text, in Markdown, and its votes; to its author also what they're writing and " +
            "haven't published (draft, with its version, which update_post_draft takes)"
    )
    fun getPost(@McpToolParam(description = POST_REF) post: String): PostOutDto = out(find(post))

    @McpTool(
        name = "list_my_posts",
        annotations = McpTool.McpAnnotations(
            title = "List my posts",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "The signed-in writer's own posts, drafts, published and unpublished, the latest changed first, " +
            "without their text (get_post has it). Hidden ones say why staff hid them"
    )
    fun listMyPosts(): List<PostOutDto> = out(posts.mine(), withBody = false)

    @Transactional
    @McpTool(
        name = "create_post",
        annotations = McpTool.McpAnnotations(
            title = "Create post",
            readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false
        ),
        description = "Start a post as the signed-in writer, as a draft nobody else sees until publish_post. $WRITERS " +
            "A writer without a handle gets one from their name (set_my_handle changes it)"
    )
    fun createPost(
        @McpToolParam(description = "Its title, up to $MAX_POST_TITLE characters") title: String,
        @McpToolParam(description = "Its text. $MARKDOWN. Up to $MAX_POST_BODY characters", required = false) body: String?,
        @McpToolParam(description = "A line or two about it, for lists and link previews, up to $MAX_POST_SUMMARY characters", required = false) summary: String?,
        @McpToolParam(description = "What it's written in: sl (the default) or en", required = false) language: String?,
    ): PostOutDto = out(posts.create(title, summary, body, language))

    @Transactional
    @McpTool(
        name = "update_post_draft",
        annotations = McpTool.McpAnnotations(
            title = "Update post draft",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Change the draft of one of the signed-in writer's posts; nobody else sees it until publish_post. " +
            "What's omitted stays as it is, empty text clears a summary. The text replaces the draft's whole: " +
            "get_post first to change part of it. With version, a save is refused once another was saved meanwhile. $WRITERS"
    )
    fun updatePostDraft(
        @McpToolParam(description = POST_REF) post: String,
        @McpToolParam(description = "Its title, up to $MAX_POST_TITLE characters", required = false) title: String?,
        @McpToolParam(description = "Its whole text. $MARKDOWN", required = false) body: String?,
        @McpToolParam(description = "A line or two about it, up to $MAX_POST_SUMMARY characters", required = false) summary: String?,
        @McpToolParam(description = "sl or en", required = false) language: String?,
        @McpToolParam(description = "The draft's version as get_post gave it", required = false) version: Int?,
        @McpToolParam(description = "Take its cover picture off", required = false) removeCover: Boolean?,
    ): PostOutDto = out(posts.saveDraft(find(post).id, version, title, summary, body, language, removeCover = removeCover == true))

    @Transactional
    @McpTool(
        name = "publish_post",
        annotations = McpTool.McpAnnotations(
            title = "Publish post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Publish one of the signed-in writer's posts: its draft becomes what anyone sees on ogrodje.si, at " +
            "once, at /people/<handle>/<slug>; nobody approves it first. Its slug comes from its title the first time, unless one's " +
            "given; given later, the old one leads to it still. Returns it with its url. $WRITERS"
    )
    fun publishPost(
        @McpToolParam(description = POST_REF) post: String,
        @McpToolParam(description = "Its address under the writer's, e.g. moj-prvi-zapis; from its title when omitted", required = false) slug: String?,
    ): PostOutDto = out(posts.publish(find(post).id, slug))

    @Transactional
    @McpTool(
        name = "unpublish_post",
        annotations = McpTool.McpAnnotations(
            title = "Unpublish post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Take one of the signed-in writer's published posts off the site; it stays theirs, to publish again"
    )
    fun unpublishPost(@McpToolParam(description = POST_REF) post: String): PostOutDto = out(posts.unpublish(find(post).id))

    @Transactional
    @McpTool(
        name = "archive_post",
        annotations = McpTool.McpAnnotations(
            title = "Archive post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Archive one of the signed-in writer's published posts that's no longer current: it stays at its " +
            "address, which says it's archived, listed apart on their page and out of their feed, and takes no more votes. " +
            "unarchive_post brings it back; unpublish_post takes it off the site instead"
    )
    fun archivePost(@McpToolParam(description = POST_REF) post: String): PostOutDto = out(posts.archive(find(post).id))

    @Transactional
    @McpTool(
        name = "unarchive_post",
        annotations = McpTool.McpAnnotations(
            title = "Unarchive post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Take one of the signed-in writer's posts out of the archive: current again, in their feed, taking votes"
    )
    fun unarchivePost(@McpToolParam(description = POST_REF) post: String): PostOutDto = out(posts.unarchive(find(post).id))

    @Transactional
    @McpTool(
        name = "discard_post_draft",
        annotations = McpTool.McpAnnotations(
            title = "Discard post draft",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Throw away what the signed-in writer wrote in one of their posts since it was published; the " +
            "published post stays as it is. One never published is deleted instead (delete_post)"
    )
    fun discardPostDraft(@McpToolParam(description = POST_REF) post: String): PostOutDto = out(posts.discardDraft(find(post).id))

    @Transactional
    @McpTool(
        name = "delete_post",
        annotations = McpTool.McpAnnotations(
            title = "Delete post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Delete one of the signed-in writer's posts, its draft too; its address leads nowhere since"
    )
    fun deletePost(@McpToolParam(description = POST_REF) post: String): Boolean = posts.delete(find(post).id)

    @McpTool(
        name = "add_post_image",
        annotations = McpTool.McpAnnotations(
            title = "Add post image",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Publish a picture for one of the signed-in writer's posts, from the web (url) or sent inline " +
            "(data): PNG, JPEG, WebP or GIF. It's public at once, at its URL; returns the Markdown to put in the post, " +
            "which update_post_draft does. As its cover, it's the draft's cover too, shown at the top and in link " +
            "previews. Members who aren't staff add up to 20 pictures an hour. $WRITERS"
    )
    fun addPostImage(
        @McpToolParam(description = POST_REF) post: String,
        @McpToolParam(description = "An https URL of the picture, on any public site", required = false) url: String?,
        @McpToolParam(description = "Instead of url: the picture itself, base64 (also a data: URL), up to ${MAX_DATA_BYTES / 1024 / 1024} MB", required = false) data: String?,
        @McpToolParam(description = "Staff, instead: the ID start_image_upload gave, once the file's been sent there", required = false) upload: String?,
        @McpToolParam(description = "The file's name, e.g. diagram.png; required with data or upload", required = false) name: String?,
        @McpToolParam(description = "What's in it, for those who can't see it", required = false) alt: String?,
        @McpToolParam(description = "Make it the post's cover", required = false) cover: Boolean?,
    ): PostImageOutDto {
        val from = when {
            url.given() != null && data.given() == null && upload.given() == null -> PictureFrom.Url(url!!.trim(), name.given())
            data.given() != null && url.given() == null && upload.given() == null ->
                PictureFrom.data(data!!, requireNotNull(name.given()) { "A picture sent as data needs its file's name" })
            upload.given() != null && url.given() == null && data.given() == null -> PictureFrom.Upload(
                runCatching { UUID.fromString(upload!!.trim()) }.getOrElse { throw IllegalArgumentException("$upload isn't an upload's ID") },
                requireNotNull(name.given()) { "An upload needs its file's name" },
            )
            else -> throw IllegalArgumentException("Give the picture as one of url, data or upload")
        }
        val added = addPicture(posts, uploads, images, find(post).id, from, alt, cover == true)
        return PostImageOutDto(added.url, added.markdown, added.image.width, added.image.height, out(added.post))
    }

    @Transactional
    @McpTool(
        name = "set_my_handle",
        annotations = McpTool.McpAnnotations(
            title = "Set my handle",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Change the signed-in writer's handle, their address on ogrodje.si, /people/<handle>, and their posts': " +
            "3 to 30 lower-case letters, digits and dashes. The one they had leads to them still, and nobody else takes it. $WRITERS"
    )
    fun setMyHandle(@McpToolParam(description = "The handle, e.g. ana-novak") handle: String): PersonDto = posts.setMyHandle(handle).toDto()

    @McpTool(
        name = "list_post_votes",
        annotations = McpTool.McpAnnotations(
            title = "List post votes",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "A post's votes: its score (ups minus downs), how many up and down, the signed-in user's own vote, " +
            "and, for the team, who voted which way, ups first"
    )
    fun listPostVotes(@McpToolParam(description = POST_REF) post: String): VotesOutDto = votes.of(find(post).id).out()

    @Transactional
    @McpTool(
        name = "vote_on_post",
        annotations = McpTool.McpAnnotations(
            title = "Vote on post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Vote on a published post as the signed-in member: UP or DOWN, which replaces their earlier vote, or " +
            "NONE, which takes it back. Not on one's own posts. Returns the post's votes"
    )
    fun voteOnPost(
        @McpToolParam(description = POST_REF) post: String,
        @McpToolParam(description = "UP, DOWN or NONE") vote: Vote,
    ): VotesOutDto = votes.vote(find(post).id, vote).out()

    @Transactional
    @McpTool(
        name = "upvote_post",
        annotations = McpTool.McpAnnotations(
            title = "Upvote post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Vote a published post up as the signed-in member, which replaces their vote down, if any; voting " +
            "up again changes nothing (vote_on_post with NONE takes a vote back). Returns the post's votes"
    )
    fun upvotePost(@McpToolParam(description = POST_REF) post: String): VotesOutDto = votes.vote(find(post).id, Vote.UP).out()

    @Transactional
    @McpTool(
        name = "downvote_post",
        annotations = McpTool.McpAnnotations(
            title = "Downvote post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Vote a published post down as the signed-in member, which replaces their vote up, if any; voting " +
            "down again changes nothing (vote_on_post with NONE takes a vote back). Returns the post's votes"
    )
    fun downvotePost(@McpToolParam(description = POST_REF) post: String): VotesOutDto = votes.vote(find(post).id, Vote.DOWN).out()

    @Transactional
    @McpTool(
        name = "set_person_writer",
        annotations = McpTool.McpAnnotations(
            title = "Set person writer",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Turn writing posts on or off for a person, who then publishes at once, as nobody approves a post. " +
            "One who's to write gets a handle from their name, if they have none. Their posts stay when it's turned off; " +
            "hide_post hides one. Staff write anyway"
    )
    fun setPersonWriter(
        @McpToolParam(description = "Person ID") personId: UUID,
        @McpToolParam(description = "Whether they write") writer: Boolean,
    ): PersonDto = posts.setWriter(personId, writer).toDto()

    @Transactional
    @McpTool(
        name = "set_person_handle",
        annotations = McpTool.McpAnnotations(
            title = "Set person handle",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false
        ),
        description = "Change a person's handle, their address on ogrodje.si, /people/<handle>, and their posts': 3 to 30 " +
            "lower-case letters, digits and dashes. Everyone has one from their name; the one they had leads to them still"
    )
    fun setPersonHandle(
        @McpToolParam(description = "Person ID") personId: UUID,
        @McpToolParam(description = "The handle, e.g. ana-novak") handle: String,
    ): PersonDto = posts.setHandle(personId, handle).toDto()

    @Transactional
    @McpTool(
        name = "hide_post",
        annotations = McpTool.McpAnnotations(
            title = "Hide post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Hide a post that shouldn't be on ogrodje.si, e.g. one reported as unlawful or against Ogrodje's " +
            "rules, saying why: its author sees the reason. Nobody but its author and staff sees it then"
    )
    fun hidePost(
        @McpToolParam(description = POST_REF) post: String,
        @McpToolParam(description = "Why, for its author, up to $MAX_HIDDEN_REASON characters") reason: String,
    ): PostOutDto = out(posts.hide(find(post).id, reason))

    @Transactional
    @McpTool(
        name = "unhide_post",
        annotations = McpTool.McpAnnotations(
            title = "Unhide post",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Show a post staff hid again, as it was"
    )
    fun unhidePost(@McpToolParam(description = POST_REF) post: String): PostOutDto = out(posts.unhide(find(post).id))
}
