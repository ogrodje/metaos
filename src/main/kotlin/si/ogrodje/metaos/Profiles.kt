package si.ogrodje.metaos

import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The longest bio a profile takes: a line or a few about who someone is */
const val MAX_BIO_LENGTH = 1000

/**
 * A person's profile, which they keep themselves once they're a member (OG-109): their bio, where they're online and
 * their picture. Theirs is the person they are (Accounts.signedInPerson): their account's, linked when they signed in
 * with the email the team gave their person, verified by Keycloak, so nobody claims another's. Staff keep anyone's.
 * Their name and email stay the team's: the name is how the episodes credit them, the email what links their account.
 */
@Component
class Profiles(private val people: PeopleRepository, private val accounts: Accounts) {

    /** The person, when whoever's asking may change their profile: staff anyone's, a member their own */
    fun editable(personId: UUID): Person {
        val person = requireNotNull(people.findByIdOrNull(personId)) { "Person $personId not found" }
        if (teamView()) return person
        requireMember()
        if (accounts.signedInPerson()?.id != person.id) throw AccessDeniedException("Members change only their own profile")
        return person
    }

    /**
     * Changes a profile: what's null stays as it is, and empty text clears it. Links as set_person_link takes them: a
     * homepage any http or https URL, the others https on their network's site.
     */
    @Transactional
    fun update(personId: UUID, bio: String?, links: Map<SocialNetwork, String?>): Person {
        val person = editable(personId)
        bio?.trim()?.let {
            require(it.length <= MAX_BIO_LENGTH) { "A bio is at most $MAX_BIO_LENGTH characters" }
            person.bio = it.ifEmpty { null }
        }
        links.forEach { (network, url) -> url?.let { person.setSocialLink(network, it.trim().ifEmpty { null }) } }
        return people.save(person)
    }
}

@Controller
class ProfilesGraphQL(private val profiles: Profiles) {

    @MutationMapping
    @PreAuthorize("$MEMBER_WRITES and $MEMBER_READS")
    fun updateProfile(
        @Argument personId: UUID,
        @Argument bio: String?,
        @Argument homepageUrl: String?,
        @Argument linkedinUrl: String?,
        @Argument twitterUrl: String?,
        @Argument instagramUrl: String?,
        @Argument facebookUrl: String?,
        @Argument githubUrl: String?,
    ): Person = profiles.update(
        personId, bio,
        mapOf(
            SocialNetwork.HOMEPAGE to homepageUrl, SocialNetwork.LINKEDIN to linkedinUrl, SocialNetwork.TWITTER to twitterUrl,
            SocialNetwork.INSTAGRAM to instagramUrl, SocialNetwork.FACEBOOK to facebookUrl, SocialNetwork.GITHUB to githubUrl,
        ),
    )
}
