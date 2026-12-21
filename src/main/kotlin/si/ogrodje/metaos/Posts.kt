package si.ogrodje.metaos

import jakarta.persistence.*
import org.hibernate.annotations.SoftDelete
import org.hibernate.annotations.SoftDeleteType
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.text.Normalizer
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/*
 * Blogs (OG-143, V57__blogs.sql): writers publish posts in Markdown at ogrodje.si/people/<handle>/<slug>, under their
 * page, which everyone has at their handle. Staff write, and turn writing on for a member (Person.writer); a writer publishes at once,
 * as no one approves a post, and staff hide one that shouldn't be there, saying why. What a writer writes is a draft
 * until they publish it, which copies it to the post, so the audit log has each version that went out and none of the
 * saves in between. Members vote posts up or down, as they do ideas. MCP (PostsMCP) and GraphQL (PostsGraphQL) both go
 * through these rules.
 */

const val MAX_POST_TITLE = 120
const val MAX_POST_SUMMARY = 300
const val MAX_POST_BODY = 100_000
const val MAX_HIDDEN_REASON = 1000
private const val MAX_SLUG = 80

/** What a post's text is in */
val POST_LANGUAGES = setOf("sl", "en")

/** Where a post is: written and never published, published, or taken off by its author since */
enum class PostStatus { DRAFT, PUBLISHED, UNPUBLISHED }

@Entity
@Table(name = "posts")
@SoftDelete(strategy = SoftDeleteType.TIMESTAMP, columnName = "deleted_at")
class Post(
    @Column(name = "person_id", nullable = false) val personId: UUID,
    // Keycloak user ID of whoever started it
    @Column(columnDefinition = "text") val createdBy: String?,
) {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    // Its address under its author's, set once it's published
    @Column(columnDefinition = "text") var slug: String? = null

    // As published; null until it is
    @Column(columnDefinition = "text") var title: String? = null
    @Column(columnDefinition = "text") var summary: String? = null
    @Column(columnDefinition = "text") var body: String? = null
    @Column(name = "cover_image_id") var coverImageId: UUID? = null
    @Column(nullable = false, columnDefinition = "text") var language: String = "sl"

    var publishedAt: OffsetDateTime? = null
    var firstPublishedAt: OffsetDateTime? = null
    var editedAt: OffsetDateTime? = null
    var archivedAt: OffsetDateTime? = null

    var hiddenAt: OffsetDateTime? = null
    @Column(columnDefinition = "text") var hiddenReason: String? = null
    @Column(columnDefinition = "text") var hiddenBy: String? = null

    @Column(nullable = false, insertable = false, updatable = false) var createdAt: OffsetDateTime? = null
    @Column(nullable = false, insertable = false, updatable = false) var updatedAt: OffsetDateTime? = null

    val status: PostStatus
        get() = when {
            publishedAt != null -> PostStatus.PUBLISHED
            firstPublishedAt != null -> PostStatus.UNPUBLISHED
            else -> PostStatus.DRAFT
        }

    /** Whether anyone may see it: published, and not hidden */
    val isPublic: Boolean get() = publishedAt != null && hiddenAt == null

    override fun equals(other: Any?) = this === other || (other is Post && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
    override fun toString() = "Post(id=$id, slug=$slug)"
}

/** What a post's author is writing and hasn't published; there while there's something not published yet */
@Entity
@Table(name = "post_drafts")
class PostDraft(
    @Id @Column(name = "post_id") val postId: UUID,
    @Column(nullable = false, columnDefinition = "text") var title: String = "",
    @Column(columnDefinition = "text") var summary: String? = null,
    @Column(nullable = false, columnDefinition = "text") var body: String = "",
    @Column(name = "cover_image_id") var coverImageId: UUID? = null,
    @Column(nullable = false, columnDefinition = "text") var language: String = "sl",
    @Column(nullable = false) var version: Int = 0,
    @Column(nullable = false) var savedAt: OffsetDateTime = postsNow(),
) {
    override fun equals(other: Any?) = this === other || (other is PostDraft && postId == other.postId)
    override fun hashCode() = postId.hashCode()
    override fun toString() = "PostDraft(postId=$postId, version=$version)"

    companion object {
        /** A draft of what's published, to go on from */
        fun of(post: Post) = PostDraft(
            checkNotNull(post.id), post.title.orEmpty(), post.summary, post.body.orEmpty(), post.coverImageId, post.language,
        )
    }
}

/** One user's vote on a post, as an idea's (Votes.kt) */
@Entity
@Table(name = "post_votes")
class PostVote(
    @Column(name = "post_id", nullable = false) val postId: UUID,
    @Column(nullable = false, columnDefinition = "text") val voterId: String,
    @Column(columnDefinition = "text") val voter: String?,
    @Column(nullable = false) val value: Short,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null
        protected set

    override fun equals(other: Any?) = this === other || (other is PostVote && id != null && id == other.id)
    override fun hashCode() = javaClass.hashCode()
}

interface PostsRepository : JpaRepository<Post, UUID> {
    fun findByPersonIdAndSlug(personId: UUID, slug: String): Post?
    fun findByPersonIdOrderByCreatedAtDesc(personId: UUID): List<Post>

    @Query(
        "select p from Post p where p.publishedAt is not null and p.hiddenAt is null " +
            "order by p.firstPublishedAt desc limit :limit offset :offset",
    )
    fun findPublic(limit: Int, offset: Int): List<Post>

    @Query(
        "select p from Post p where p.publishedAt is not null and p.hiddenAt is null and p.personId = :personId " +
            "order by p.firstPublishedAt desc limit :limit offset :offset",
    )
    fun findPublicOf(personId: UUID, limit: Int, offset: Int): List<Post>

    @Query(
        "select p from Post p where p.publishedAt is not null and p.personId in :personIds and p.hiddenAt is null " +
            "order by p.firstPublishedAt desc",
    )
    fun findPublicBy(personIds: Collection<UUID>): List<Post>

    @Query("select p from Post p where p.publishedAt is not null and p.hiddenAt is not null order by p.hiddenAt desc")
    fun findHidden(): List<Post>

    fun existsByPersonIdAndPublishedAtIsNotNullAndHiddenAtIsNull(personId: UUID): Boolean

    // Held till the transaction ends, so two changes to a post go one after the other; null for one deleted
    @Query("select id from posts where id = :id and deleted_at is null for update", nativeQuery = true)
    fun lock(id: UUID): UUID?

    // Whether it takes votes now, held till the vote's transaction ends, so it can't be unpublished, hidden or deleted
    // in between (as an idea's status, Votes.kt); its author's person, null for one deleted
    @Query(
        "select cast(person_id as text) || ':' || (published_at is not null and hidden_at is null) || ':' || " +
            "(archived_at is not null) from posts " +
            "where id = :id and deleted_at is null for share",
        nativeQuery = true,
    )
    fun lockedForVotes(id: UUID): String?
}

interface PostDraftsRepository : JpaRepository<PostDraft, UUID> {
    fun findByPostIdIn(ids: Collection<UUID>): List<PostDraft>
}

interface PostVotesRepository : JpaRepository<PostVote, UUID> {
    fun findByPostIdIn(postIds: Collection<UUID>): List<PostVote>

    @Modifying(clearAutomatically = true)
    @Query(
        "insert into post_votes (id, post_id, voter_id, voter, value) values (gen_random_uuid(), :postId, :voterId, :voter, :value) " +
            "on conflict (post_id, voter_id) do update set value = excluded.value where post_votes.value <> excluded.value",
        nativeQuery = true,
    )
    fun upsert(postId: UUID, voterId: String, voter: String?, value: Short)

    @Modifying(clearAutomatically = true)
    @Query("delete from post_votes where post_id = :postId and voter_id = :voterId", nativeQuery = true)
    fun remove(postId: UUID, voterId: String)
}

/** What a post's author is writing, as they get it */
data class PostDraftDto(
    val title: String,
    val summary: String?,
    val body: String,
    val coverImageId: UUID?,
    val language: String,
    // Sent back with the next save, which is refused once another saved meanwhile
    val version: Int,
    val savedAt: OffsetDateTime,
)

private fun PostDraft.toDto() = PostDraftDto(title, summary, body, coverImageId, language, version, savedAt)

/**
 * A post as whoever's asking may see it: as published, and to its author what they're writing. One never published goes
 * by its draft's title and body, as it has none of its own yet (its author's only).
 */
data class PostDto(
    val id: UUID,
    val personId: UUID,
    val handle: String?,
    val slug: String?,
    val status: PostStatus,
    val title: String,
    val summary: String?,
    val body: String,
    val coverImageId: UUID?,
    val language: String,
    val publishedAt: OffsetDateTime?,
    val firstPublishedAt: OffsetDateTime?,
    val editedAt: OffsetDateTime?,
    val updatedAt: OffsetDateTime?,
    // When its author archived it: still published, no longer current
    val archivedAt: OffsetDateTime?,
    val hidden: Boolean,
    // Its author's and staff's: why staff hid it
    val hiddenReason: String?,
    // Its author's only
    val draft: PostDraftDto?,
    val mine: Boolean,
) {
    /** Where it is on the site, under its author's page, once it's published */
    val path: String? = if (handle != null && slug != null) postPath(handle, slug) else null

    val archived: Boolean get() = archivedAt != null
}

/** A post found by its address, and its address as it is now, which may be another than the one asked for */
data class PostAtDto(val post: PostDto, val handle: String, val slug: String)

private val HANDLE = Regex("^[a-z0-9][a-z0-9-]{1,28}[a-z0-9]$")
private val SLUG = Regex("^[a-z0-9]([a-z0-9-]{0,78}[a-z0-9])?$")

/** A person's page on the site, at their handle, which everyone has */
fun personPath(handle: String) = "/people/$handle"

/** A post's address on the site: under its author's page, /people/<handle> */
fun postPath(handle: String, slug: String) = "${personPath(handle)}/$slug"

// Now, to the microsecond Postgres keeps, so what's answered is what's read back (Linux's clock has nanoseconds)
private fun postsNow() = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)

/** Handles nobody takes: the site's own words, and its people's (handle_for in V57 has them too, PostsTest checks) */
val RESERVED_HANDLES = setOf(
    "about", "admin", "administrator", "api", "auth", "blog", "blogs", "dev", "edit", "en", "feed", "help", "iva", "login",
    "logout", "me", "metaos", "new", "null", "ogrodje", "official", "post", "posts", "root", "rss", "settings", "staff",
    "support", "system", "team", "undefined", "user", "users", "write", "www",
)

/** Text as it is in an address: lower case, without diacritics (č as c), words between dashes, at most [max] long */
fun addressOf(text: String, max: Int): String {
    val plain = Normalizer.normalize(text.replace('đ', 'd').replace('Đ', 'D').replace("ß", "ss"), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
    return plain.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(max).trim('-')
}

/** A handle as written, e.g. @Ana-Novak, as it's kept */
fun normalHandle(handle: String) = handle.trim().removePrefix("@").lowercase()

/**
 * People's handles, their addresses at /people/<handle>: each one's own, and those they had, which lead to them and
 * nobody else takes. Everyone gets one from their name as they're added (handle_for, V57).
 */
@Component
class Handles(private val people: PeopleRepository, private val jdbc: JdbcTemplate) {

    /** The person a handle is, now or before; null for one nobody has */
    fun find(handle: String): Person? {
        val normal = normalHandle(handle)
        people.findByHandle(normal)?.let { return it }
        val before = jdbc.queryForList("select person_id from person_handles where handle = ?", UUID::class.java, normal).singleOrNull()
        return before?.let(people::findByIdOrNull)
    }

    /** Why [person] may not have [handle]; null when they may */
    fun refusal(handle: String, person: Person): String? {
        val whose = jdbc.queryForList("select person_id from person_handles where handle = ?", UUID::class.java, handle).singleOrNull()
        return when {
            !HANDLE.matches(handle) -> "A handle is 3 to 30 lower-case letters, digits and dashes, and doesn't start or end with a dash"
            handle in RESERVED_HANDLES -> "$handle is the site's own"
            people.findByHandle(handle)?.let { it.id != person.id } == true -> "Someone has the handle $handle"
            whose != null && whose != person.id -> "Someone had the handle $handle, which still leads to them"
            else -> null
        }
    }

    /** Gives [person] [handle], keeping the one they had, which leads to them still */
    fun set(person: Person, handle: String): Person {
        val normal = normalHandle(handle)
        if (person.handle == normal) return person
        refusal(normal, person)?.let { throw IllegalArgumentException(it) }
        // Theirs again, if they had it
        jdbc.update("delete from person_handles where handle = ? and person_id = ?", normal, person.id)
        person.handle?.let { old ->
            jdbc.update(
                "insert into person_handles (handle, person_id) values (?, ?) on conflict (handle) do update set person_id = excluded.person_id",
                old, person.id,
            )
        }
        person.handle = normal
        return people.saveAndFlush(person)
    }

    /** A handle for [person] from their name, the first one free: ana-novak, else ana-novak-2, ... as Postgres makes them */
    fun suggest(person: Person): String =
        checkNotNull(jdbc.queryForObject("select handle_for(?, ?)", String::class.java, person.name, person.id))

    /** Gives [person] a handle from their name, if they have none (everyone has, since V57) */
    fun ensure(person: Person): Person = if (person.handle != null) person else set(person, suggest(person))
}

/** The rules of posts, for their MCP tools and GraphQL alike */
@Component
class Posts(
    private val posts: PostsRepository,
    private val drafts: PostDraftsRepository,
    private val people: PeopleRepository,
    private val handles: Handles,
    private val accounts: Accounts,
    private val jdbc: JdbcTemplate,
    @Value("\${metaos.site-url:http://localhost:5173}") siteUrl: String,
) {

    private val siteUrl = siteUrl.trimEnd('/')

    /** Where [path] is on the site, as a whole URL, for assistants */
    fun url(path: String?) = path?.let { siteUrl + it }

    // Staff write anyway; they and members on the team's say so (Person.writer) are writers
    private fun staff() = currentJwt()?.isStaff == true

    /** The signed-in member's person, when they may write; why not otherwise */
    fun writer(): Person {
        val person = signedInPerson()
        if (!staff() && !person.writer) {
            throw AccessDeniedException("Writing posts is for Ogrodje's writers: ask the team to turn it on for you")
        }
        return person
    }

    // Who's signed in, as a person: posts are a person's, so a sign-in nobody's linked to one can't have any
    private fun signedInPerson(): Person {
        if (currentJwt() == null) throw AccessDeniedException("Sign in to write posts")
        requireMember()
        return accounts.signedInPerson() ?: throw AccessDeniedException(
            "Your sign-in isn't anyone's in MetaOS yet, so it has no posts: ask Ogrodje's team to link it to you",
        )
    }

    private fun requireStaff() {
        if (!teamView()) throw AccessDeniedException("Only Ogrodje's team does this")
    }

    /** A post of the signed-in user's, held till the transaction ends; [writing] when they're to write in it */
    private fun own(id: UUID, writing: Boolean): Pair<Person, Post> {
        val person = if (writing) writer() else signedInPerson()
        val post = locked(id)
        if (post.personId != person.id) throw AccessDeniedException("Only its author changes a post")
        return person to post
    }

    /** Refuses a post that isn't the signed-in writer's to write in, e.g. before a picture is published for it */
    fun requireWritable(id: UUID) {
        val person = writer()
        val post = requireNotNull(posts.findByIdOrNull(id)) { "Post $id not found" }
        if (post.personId != person.id) throw AccessDeniedException("Only its author changes a post")
    }

    private fun locked(id: UUID): Post {
        requireNotNull(posts.lock(id)) { "Post $id not found" }
        return checkNotNull(posts.findByIdOrNull(id))
    }

    // Whether the signed-in user may see [post]: anyone a public one, its author and staff any
    private fun visible(post: Post, me: Person?) = post.isPublic || teamView() || (me != null && post.personId == me.id)

    private fun me(): Person? = if (memberAsking()) accounts.signedInPerson() else null

    /**
     * Posts as whoever's asking may see them. An overload, not a default argument: Kotlin works a default out on the
     * caller's side, which for another bean is this one's Spring proxy, whose fields are null
     */
    fun dtos(of: List<Post>): List<PostDto> = dtos(of, me())

    /** Posts as [me] may see them, with their authors' handles and their own drafts, in a query each */
    fun dtos(of: List<Post>, me: Person?): List<PostDto> {
        val visible = of.filter { visible(it, me) }
        val handles = people.findAllById(visible.map { it.personId }.toSet()).associate { it.id to it.handle }
        val mine = visible.filter { it.personId == me?.id }
        val draftsOf = if (mine.isEmpty()) emptyMap() else drafts.findByPostIdIn(mine.mapNotNull { it.id }).associateBy { it.postId }
        val staff = teamView()
        return visible.map { post ->
            val isMine = post.personId == me?.id
            val draft = if (isMine) draftsOf[post.id] else null
            val never = post.firstPublishedAt == null
            PostDto(
                id = checkNotNull(post.id),
                personId = post.personId,
                handle = handles[post.personId],
                slug = post.slug,
                status = post.status,
                title = (if (never) draft?.title else post.title).orEmpty(),
                summary = if (never) draft?.summary else post.summary,
                body = (if (never) draft?.body else post.body).orEmpty(),
                coverImageId = if (never) draft?.coverImageId else post.coverImageId,
                language = if (never) draft?.language ?: post.language else post.language,
                publishedAt = post.publishedAt,
                firstPublishedAt = post.firstPublishedAt,
                editedAt = post.editedAt,
                updatedAt = maxOf(post.updatedAt ?: OffsetDateTime.MIN, draft?.savedAt ?: OffsetDateTime.MIN).takeIf { it != OffsetDateTime.MIN },
                archivedAt = post.archivedAt,
                hidden = post.hiddenAt != null,
                hiddenReason = post.hiddenReason?.takeIf { isMine || staff },
                draft = draft?.toDto(),
                mine = isMine,
            )
        }
    }

    private fun dto(post: Post): PostDto = dtos(listOf(post)).single()

    /** A post by its ID, when whoever's asking may see it */
    fun find(id: UUID): PostDto? = posts.findByIdOrNull(id)?.let { dtos(listOf(it)).singleOrNull() }

    /**
     * A post by its address, /people/<handle>/<slug>, also by a handle or slug it had, with its address as it is now; null
     * when there's none, or whoever's asking may not see it
     */
    fun at(handle: String, slug: String): PostAtDto? {
        val person = handles.find(handle) ?: return null
        val personId = checkNotNull(person.id)
        val normal = slug.trim().lowercase()
        val post = posts.findByPersonIdAndSlug(personId, normal) ?: jdbc.queryForList(
            "select post_id from post_slugs where person_id = ? and slug = ?", UUID::class.java, personId, normal,
        ).singleOrNull()?.let(posts::findByIdOrNull) ?: return null
        val dto = dtos(listOf(post)).singleOrNull() ?: return null
        return PostAtDto(dto, checkNotNull(person.handle), post.slug ?: return null)
    }

    /** The published posts, the newest first, all or one person's, as anyone may see them */
    fun published(personId: UUID?, limit: Int, offset: Int): List<PostDto> {
        val (first, skip) = limit.coerceIn(1, 100) to offset.coerceAtLeast(0)
        return dtos(if (personId == null) posts.findPublic(first, skip) else posts.findPublicOf(personId, first, skip))
    }

    /** Published posts staff hid, the latest hidden first */
    fun hidden(): List<PostDto> {
        requireStaff()
        return dtos(posts.findHidden())
    }

    /** The signed-in user's posts, all of them, the latest changed first */
    fun mine(): List<PostDto> {
        val person = signedInPerson()
        return dtos(posts.findByPersonIdOrderByCreatedAtDesc(checkNotNull(person.id)), person).sortedByDescending { it.updatedAt }
    }

    /** The person with a handle, now or before */
    fun writerOf(handle: String): Person? = handles.find(handle)

    /** Whether a person's page is public as a writer's: they have a post anyone may see */
    fun writes(person: Person): Boolean = person.id?.let(posts::existsByPersonIdAndPublishedAtIsNotNullAndHiddenAtIsNull) == true

    /**
     * Starts a post, as a draft, which nobody but its author sees until it's published. A writer without a handle gets
     * one from their name, so it has an address.
     */
    @Transactional
    fun create(title: String, summary: String?, body: String?, language: String?): PostDto {
        val person = handles.ensure(writer())
        val post = posts.saveAndFlush(Post(checkNotNull(person.id), currentJwt()?.subject))
        val draft = PostDraft(checkNotNull(post.id))
        draft.title = title.trim()
        draft.summary = summary?.trim()?.ifEmpty { null }
        draft.body = body.orEmpty()
        language?.let { draft.language = language(it) }
        checked(draft)
        draft.version = 1
        drafts.saveAndFlush(draft)
        return dtos(listOf(post), person).single()
    }

    /**
     * Saves what its author is writing: what's null stays as it is, empty text clears a summary. With
     * [version], the one the author last had, a save is refused once another saved meanwhile, e.g. in another tab.
     */
    @Transactional
    fun saveDraft(
        id: UUID,
        version: Int?,
        title: String?,
        summary: String?,
        body: String?,
        language: String?,
        coverImageId: UUID? = null,
        removeCover: Boolean = false,
    ): PostDto {
        val (person, post) = own(id, writing = true)
        val draft = drafts.findByIdOrNull(id) ?: PostDraft.of(post)
        if (version != null && version != draft.version) {
            throw IllegalStateException(
                "The draft was saved elsewhere since (version ${draft.version}, not $version): load it again before you save",
            )
        }
        title?.let { draft.title = it.trim() }
        summary?.let { draft.summary = it.trim().ifEmpty { null } }
        body?.let { draft.body = it }
        language?.let { draft.language = language(it) }
        if (removeCover) draft.coverImageId = null
        coverImageId?.let { draft.coverImageId = it }
        checked(draft)
        draft.version += 1
        draft.savedAt = postsNow()
        drafts.saveAndFlush(draft)
        return dtos(listOf(post), person).single()
    }

    /**
     * Publishes what its author wrote: its draft becomes the post, which anyone may see at once, at /people/<handle>/<slug>.
     * Its slug comes from its title the first time, unless one's given; given later, it changes, and the old one leads
     * to it still. A post published already, with nothing new written, stays as it is.
     */
    @Transactional
    fun publish(id: UUID, slug: String?): PostDto {
        val (writer, post) = own(id, writing = true)
        val person = handles.ensure(writer)
        val draft = drafts.findByIdOrNull(id)
        if (draft == null && post.publishedAt != null && (slug == null || normalSlug(slug) == post.slug)) return dtos(listOf(post), person).single()
        val content = draft ?: PostDraft.of(post)
        require(content.title.isNotBlank()) { "A post needs its title before it's published" }
        require(content.body.isNotBlank()) { "A post needs its text before it's published" }
        checked(content)
        val personId = checkNotNull(person.id)
        val address = slug?.let(::normalSlug)?.also { checkSlug(personId, it, post) } ?: post.slug ?: freeSlug(personId, content.title, post)
        if (post.slug != null && post.slug != address) {
            jdbc.update(
                "insert into post_slugs (person_id, slug, post_id) values (?, ?, ?) on conflict (person_id, slug) do update set post_id = excluded.post_id",
                personId, post.slug, post.id,
            )
        }
        jdbc.update("delete from post_slugs where person_id = ? and slug = ? and post_id = ?", personId, address, post.id)
        val now = postsNow()
        val changed = post.title != content.title || post.summary != content.summary || post.body != content.body ||
            post.coverImageId != content.coverImageId || post.language != content.language
        if (post.firstPublishedAt != null && changed) post.editedAt = now
        post.slug = address
        post.title = content.title
        post.summary = content.summary
        post.body = content.body
        post.coverImageId = content.coverImageId
        post.language = content.language
        if (post.publishedAt == null) post.publishedAt = now
        if (post.firstPublishedAt == null) post.firstPublishedAt = now
        posts.saveAndFlush(post)
        draft?.let(drafts::delete)
        return dtos(listOf(post), person).single()
    }

    /** Takes a published post off the site, and out of the archive; it stays its author's, to publish again */
    @Transactional
    fun unpublish(id: UUID): PostDto {
        val (person, post) = own(id, writing = false)
        if (post.publishedAt != null) {
            post.publishedAt = null
            post.archivedAt = null
            posts.saveAndFlush(post)
        }
        return dtos(listOf(post), person).single()
    }

    /**
     * Archives a published post that's no longer current: it stays at its address, which says it's archived, listed
     * apart on its author's page and out of their feed, its votes as they were. Its author's, as unpublishing is.
     */
    @Transactional
    fun archive(id: UUID): PostDto {
        val (person, post) = own(id, writing = false)
        require(post.publishedAt != null) { "Only a published post is archived: one that isn't on the site is its author's alone already" }
        if (post.archivedAt == null) {
            post.archivedAt = postsNow()
            posts.saveAndFlush(post)
        }
        return dtos(listOf(post), person).single()
    }

    /** Takes a post out of the archive: current again, in its author's feed, and taking votes */
    @Transactional
    fun unarchive(id: UUID): PostDto {
        val (person, post) = own(id, writing = false)
        if (post.archivedAt != null) {
            post.archivedAt = null
            posts.saveAndFlush(post)
        }
        return dtos(listOf(post), person).single()
    }

    /** Throws away what its author wrote since it was published; one never published is deleted instead ([delete]) */
    @Transactional
    fun discardDraft(id: UUID): PostDto {
        val (person, post) = own(id, writing = false)
        require(post.firstPublishedAt != null) { "The post was never published, so its draft is all it is: delete it instead" }
        drafts.findByIdOrNull(id)?.let(drafts::delete)
        return dtos(listOf(post), person).single()
    }

    /** Deletes a post, its draft too; its address leads nowhere since */
    @Transactional
    fun delete(id: UUID): Boolean {
        val (_, post) = own(id, writing = false)
        drafts.findByIdOrNull(id)?.let(drafts::delete)
        posts.delete(post)
        posts.flush()
        return true
    }

    /** Hides a post that shouldn't be on the site, saying why, which its author sees; staff only */
    @Transactional
    fun hide(id: UUID, reason: String): PostDto {
        requireStaff()
        val why = reason.trim()
        require(why.isNotEmpty()) { "Say why it's hidden: its author is told" }
        require(why.length <= MAX_HIDDEN_REASON) { "A reason is at most $MAX_HIDDEN_REASON characters" }
        val post = locked(id)
        post.hiddenAt = postsNow()
        post.hiddenReason = why
        post.hiddenBy = currentJwt()?.subject
        posts.saveAndFlush(post)
        return dto(post)
    }

    /** Shows a hidden post again; staff only */
    @Transactional
    fun unhide(id: UUID): PostDto {
        requireStaff()
        val post = locked(id)
        post.hiddenAt = null
        post.hiddenReason = null
        post.hiddenBy = null
        posts.saveAndFlush(post)
        return dto(post)
    }

    /** Turns writing on or off for a person, staff only; one who's to write gets a handle, if they have none */
    @Transactional
    fun setWriter(personId: UUID, writer: Boolean): Person {
        requireStaff()
        val person = requireNotNull(people.findByIdOrNull(personId)) { "Person $personId not found" }
        person.writer = writer
        people.saveAndFlush(person)
        return if (writer) handles.ensure(person) else person
    }

    /** Gives a person a handle, staff only */
    @Transactional
    fun setHandle(personId: UUID, handle: String): Person {
        requireStaff()
        val person = requireNotNull(people.findByIdOrNull(personId)) { "Person $personId not found" }
        return handles.set(person, handle)
    }

    /** Changes the signed-in writer's own handle; the one they had leads to them still */
    @Transactional
    fun setMyHandle(handle: String): Person = handles.set(writer(), handle)

    private fun language(value: String): String =
        value.trim().lowercase().also { require(it in POST_LANGUAGES) { "A post is in sl or en, not $value" } }

    private fun checked(draft: PostDraft) {
        require(draft.title.length <= MAX_POST_TITLE) { "A title is at most $MAX_POST_TITLE characters" }
        require((draft.summary?.length ?: 0) <= MAX_POST_SUMMARY) { "A summary is at most $MAX_POST_SUMMARY characters" }
        require(draft.body.length <= MAX_POST_BODY) { "A post is at most $MAX_POST_BODY characters" }
    }

    private fun normalSlug(slug: String) = addressOf(slug, MAX_SLUG)

    private fun slugRefusal(personId: UUID, slug: String, post: Post): String? {
        val other = posts.findByPersonIdAndSlug(personId, slug)
        val before = jdbc.queryForList(
            "select post_id from post_slugs where person_id = ? and slug = ?", UUID::class.java, personId, slug,
        ).singleOrNull()
        return when {
            !SLUG.matches(slug) -> "A slug is lower-case letters, digits and dashes, at most $MAX_SLUG"
            other != null && other.id != post.id -> "Another of your posts is at $slug"
            before != null && before != post.id -> "Another of your posts was at $slug, which still leads to it"
            else -> null
        }
    }

    private fun checkSlug(personId: UUID, slug: String, post: Post) {
        slugRefusal(personId, slug, post)?.let { throw IllegalArgumentException(it) }
    }

    // A slug from its title, the first that's free: zapis, else zapis-2, ...
    private fun freeSlug(personId: UUID, title: String, post: Post): String {
        val base = addressOf(title, MAX_SLUG - 4).ifEmpty { "zapis" }
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }
            .first { slugRefusal(personId, it, post) == null }
    }
}

/**
 * Votes on posts, as on ideas (Votes.kt): any member votes on a published post as themselves, once, which they change
 * or take back, but not on their own. The score is anyone's, as the post is; who voted, the team's.
 */
@Component
class PostVotes(private val votes: PostVotesRepository, private val posts: PostsRepository, private val accounts: Accounts) {

    fun on(postIds: Collection<UUID>): Map<UUID, VotesDto> {
        val byPost = if (postIds.isEmpty()) emptyMap() else votes.findByPostIdIn(postIds.toSet()).groupBy { it.postId }
        val named = teamView() && currentJwt() != null
        val people = if (named) accounts.people(byPost.values.flatten().map { it.voterId }) else null
        val me = currentJwt()?.subject
        return postIds.associateWith { id ->
            VotesDto.of(byPost[id].orEmpty().map { CastVote(it.voterId, it.voter, it.value) }, me, people)
        }
    }

    fun of(postId: UUID): VotesDto = on(listOf(postId)).getValue(postId)

    /** Votes on a post as the signed-in member, changes their vote, or takes it back with [Vote.NONE]; its votes then */
    @Transactional
    fun vote(postId: UUID, vote: Vote): VotesDto {
        val jwt = checkNotNull(currentJwt()) { "Not signed in" }
        requireMember()
        val voterId = checkNotNull(jwt.subject) { "The token doesn't say who's signed in" }
        val state = requireNotNull(posts.lockedForVotes(postId)) { "Post $postId not found" }
        val (author, open, archived) = state.split(':')
        require(open == "true") { "Only published posts take votes" }
        require(archived != "true") { "An archived post keeps the votes it had, and takes no more" }
        require(accounts.signedInPerson()?.id?.toString() != author) { "Authors don't vote on their own posts" }
        if (vote == Vote.NONE) votes.remove(postId, voterId)
        else votes.upsert(postId, voterId, jwt.getClaimAsString("preferred_username"), vote.value.toShort())
        return of(postId)
    }
}
