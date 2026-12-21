package si.ogrodje.metaos

import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Controller
import java.util.UUID

/** A picture published for a post, with the Markdown to put in it */
data class PostImageDto(val image: ImageDto, val url: String, val markdown: String, val post: PostDto)

// The copy a post shows a picture as: the widest up to 1280 px, or the original where it's narrower
private const val POST_PICTURE_WIDTH = 1280

/** The Markdown of a picture in a post, with its alt text: brackets and line breaks in it would end it early */
fun postPictureMarkdown(url: String, alt: String?): String {
    val text = alt.orEmpty().replace(Regex("[\\[\\]\\r\\n]+"), " ").trim()
    return "![$text]($url)"
}

/** The URL a post shows a picture by: its copy at most [POST_PICTURE_WIDTH] wide, else the original */
fun ImageDto.postUrl(): String = sizes.filter { it.width <= POST_PICTURE_WIDTH }.maxByOrNull { it.width }?.url ?: url

/**
 * Posts over GraphQL (Posts.kt): published ones are anyone's, as their pages are; writing is a writer's, with a
 * member's token (metaos:write), as Posts says who's a writer; hiding and turning writing on are staff's.
 */
@Controller
class PostsGraphQL(
    private val posts: Posts,
    private val postsRepository: PostsRepository,
    private val votes: PostVotes,
    private val people: PeopleRepository,
    private val imagesRepository: ImagesRepository,
    private val images: ObjectProvider<Images>,
    private val uploads: ObjectProvider<ImageUploads>,
) {

    @QueryMapping
    fun post(@Argument id: UUID): PostDto? = posts.find(id)

    @QueryMapping
    fun postAt(@Argument handle: String, @Argument slug: String): PostAtDto? = posts.at(handle, slug)

    @QueryMapping("posts")
    fun publishedPosts(@Argument limit: Int, @Argument offset: Int): List<PostDto> = posts.published(null, limit, offset)

    @QueryMapping
    @PreAuthorize(MEMBER_READS)
    fun myPosts(): List<PostDto> = posts.mine()

    @QueryMapping
    @PreAuthorize(SIGNED_IN)
    fun hiddenPosts(): List<PostDto> = posts.hidden()

    // A person's published posts, for the people in an answer at once
    @BatchMapping(typeName = "Person", field = "posts")
    fun personPosts(of: List<Person>): Map<Person, List<PostDto>> {
        val byPerson = posts.dtos(postsRepository.findPublicBy(of.mapNotNull { it.id }.toSet())).groupBy { it.personId }
        return of.associateWith { byPerson[it.id].orEmpty() }
    }

    @SchemaMapping(typeName = "CurrentUser")
    fun writer(user: CurrentUserDto): Boolean {
        val person = user.person?.id?.let(people::findByIdOrNull) ?: return false
        return user.member && (user.staff || person.writer)
    }

    @BatchMapping(typeName = "Post", field = "author")
    fun authors(of: List<PostDto>): Map<PostDto, Person> {
        val byId = people.findAllById(of.map { it.personId }.toSet()).associateBy { it.id }
        return of.mapNotNull { post -> byId[post.personId]?.let { post to it } }.toMap()
    }

    @BatchMapping(typeName = "Post", field = "cover")
    fun covers(of: List<PostDto>): Map<PostDto, ImageDto> = pictures(of) { it.coverImageId }

    @BatchMapping(typeName = "Post", field = "votes")
    fun postVotes(of: List<PostDto>): Map<PostDto, VotesDto> {
        val byId = votes.on(of.map { it.id })
        return of.associateWith { byId.getValue(it.id) }
    }

    @SchemaMapping(typeName = "PostDraft", field = "cover")
    fun draftCover(draft: PostDraftDto): ImageDto? = pictures(listOf(draft)) { it.coverImageId }[draft]

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun createPost(
        @Argument title: String,
        @Argument summary: String?,
        @Argument body: String?,
        @Argument language: String?,
    ): PostDto = posts.create(title, summary, body, language)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun savePostDraft(
        @Argument id: UUID,
        @Argument version: Int?,
        @Argument title: String?,
        @Argument summary: String?,
        @Argument body: String?,
        @Argument language: String?,
        @Argument removeCover: Boolean,
    ): PostDto = posts.saveDraft(id, version, title, summary, body, language, removeCover = removeCover)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun publishPost(@Argument id: UUID, @Argument slug: String?): PostDto = posts.publish(id, slug)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun unpublishPost(@Argument id: UUID): PostDto = posts.unpublish(id)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun archivePost(@Argument id: UUID): PostDto = posts.archive(id)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun unarchivePost(@Argument id: UUID): PostDto = posts.unarchive(id)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun discardPostDraft(@Argument id: UUID): PostDto = posts.discardDraft(id)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun deletePost(@Argument id: UUID): Boolean = posts.delete(id)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun addPostImage(
        @Argument id: UUID,
        @Argument upload: UUID,
        @Argument name: String,
        @Argument alt: String?,
        @Argument cover: Boolean,
    ): PostImageDto = addPicture(posts, uploads, images, id, PictureFrom.Upload(upload, name), alt, cover)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun setMyHandle(@Argument handle: String): Person = posts.setMyHandle(handle)

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun voteOnPost(@Argument id: UUID, @Argument vote: Vote): VotesDto = votes.vote(id, vote)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun setPersonWriter(@Argument personId: UUID, @Argument writer: Boolean): Person = posts.setWriter(personId, writer)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun setPersonHandle(@Argument personId: UUID, @Argument handle: String): Person = posts.setHandle(personId, handle)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun hidePost(@Argument id: UUID, @Argument reason: String): PostDto = posts.hide(id, reason)

    @MutationMapping
    @PreAuthorize(WRITES)
    fun unhidePost(@Argument id: UUID): PostDto = posts.unhide(id)

    // None while the public bucket is off; those without one are left out, and so null
    private fun <T : Any> pictures(items: List<T>, imageId: (T) -> UUID?): Map<T, ImageDto> {
        val images = images.ifAvailable ?: return emptyMap()
        val byId = imagesRepository.findAllById(items.mapNotNull(imageId).toSet()).associateBy { it.id }
        return items.mapNotNull { item -> imageId(item)?.let(byId::get)?.let { item to images.toDto(it) } }.toMap()
    }
}

/**
 * Publishes a picture for one of the signed-in writer's posts, after making sure it's theirs to write in, and, as its
 * cover, sets it as the draft's; for GraphQL and MCP alike
 */
fun addPicture(
    posts: Posts,
    uploads: ObjectProvider<ImageUploads>,
    images: ObjectProvider<Images>,
    id: UUID,
    from: PictureFrom,
    alt: String?,
    cover: Boolean,
): PostImageDto {
    posts.requireWritable(id)
    val publish = checkNotNull(uploads.ifAvailable) { "MetaOS has no public bucket for pictures (METAOS_MEDIA_BUCKET)" }
    val image = publish.postPicture(from)
    val dto = checkNotNull(images.ifAvailable).toDto(image)
    val post = if (cover) posts.saveDraft(id, null, null, null, null, null, coverImageId = image.id)
    else checkNotNull(posts.find(id))
    val url = dto.postUrl()
    return PostImageDto(dto, url, postPictureMarkdown(url, alt), post)
}
