package si.ogrodje.metaos

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

// How a command is shown in Discord's list; types of its options (Discord's)
private const val STRING = 3
private const val BOOLEAN = 5
private const val CHAT_INPUT = 1
private const val MESSAGE = 3

private val DAY = DateTimeFormatter.ofPattern("EEEE, d. M.", Locale.forLanguageTag("sl"))
private val DATE = DateTimeFormatter.ofPattern("d. M. yyyy")
private val TIME = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Iva's commands, buttons and modals (CLAUDE.md, Discord), in Slovenian, with English names as the API's are. Each
 * runs as whoever used it (DiscordUsers), through MetaOS's own MCP tools (LocalTools), so their rules, the history and
 * the live updates are as for anyone signed in; only staff get the team's, members and the rest the events. What's the
 * team's is answered for the one who asked only, but in the team's channels (metaos.discord.team-channels).
 */
@Component
class DiscordCommands(
    private val config: DiscordConfig,
    private val users: DiscordUsers,
    private val tools: LocalTools,
    private val cards: DiscordCards,
    private val threads: DiscordThreads,
    private val attention: Attention,
    private val asker: DiscordAsk,
    private val eventsMcp: EventsMCP,
    private val sessions: SessionsRepository,
    private val episodes: EpisodesRepository,
    private val votes: Votes,
    private val json: JsonMapper,
    transactions: PlatformTransactionManager,
) {
    private val reading = TransactionTemplate(transactions).apply { isReadOnly = true }

    /** What Iva declares to Discord, every time it starts (DiscordCommandsRegistration) */
    fun definitions(): List<Map<String, Any?>> = listOf(
        command("search", "Poišči epizode, ideje, ljudi, snemanja, organizacije in dogodke", option("query", "Kaj iščete", required = true)),
        command("episode", "Pokaži epizodo ali idejo", option("episode", "Koda ali naslov", required = true, autocomplete = true)),
        command(
            "idea", "Dodaj idejo za epizodo",
            option("title", "Naslov ideje", required = true), option("summary", "Kratek povzetek, v stavku ali dveh"),
        ),
        command("ideas", "Najbolj želene ideje"),
        command("sessions", "Prihajajoča snemanja"),
        command(
            "events", "Dogodki v Sloveniji",
            option("when", "Kdaj", choices = listOf("Danes" to "today", "Ta teden" to "week", "Naslednji teden" to "next")),
            option("region", "Regija", choices = Region.entries.take(25).map { it.label to it.name }),
        ),
        command("attention", "Kaj potrebuje pozornost ekipe"),
        command("ask", "Vprašajte Ivo o čemerkoli v MetaOS", option("question", "Vprašanje", required = true)),
        command(
            "tool", "Pokličite katerokoli orodje MetaOS (MCP)",
            option("name", "Ime orodja", required = true, autocomplete = true),
            option("arguments", "Argumenti kot JSON, npr. {\"code\": \"S05E08\"}"),
            mapOf("type" to BOOLEAN, "name" to "confirm", "description" to "Potrdite orodje, ki spreminja ali briše"),
        ),
        command("whoami", "Kdo ste v MetaOS"),
        mapOf("type" to MESSAGE, "name" to "Shrani kot idejo", "contexts" to listOf(0), "integration_types" to listOf(0)),
        mapOf("type" to MESSAGE, "name" to "Zabeleži objavo", "contexts" to listOf(0), "integration_types" to listOf(0)),
    )

    fun handle(interaction: Interaction): DiscordAnswer = when (interaction.type) {
        Interaction.AUTOCOMPLETE -> DiscordAnswer.Now(autocomplete(interaction))
        Interaction.COMMAND -> command(interaction)
        Interaction.COMPONENT -> component(interaction)
        Interaction.MODAL -> modal(interaction)
        else -> DiscordAnswer.Now(Reply.note("Iva tega ne pozna."))
    }

    // --- Commands

    private fun command(interaction: Interaction): DiscordAnswer = when (interaction.commandName) {
        "events" -> later(interaction, private = false) { events(interaction) }
        "whoami" -> whoami(interaction)
        else -> {
            val user = staff(interaction)
            val private = interaction.channelId !in config.teamChannels
            when (interaction.commandName) {
                "search" -> later(interaction, private) {
                    val text = requireNotNull(interaction.string("query")) { "Kaj naj poiščem?" }
                    cards.search(text, user.acting { tools.call("search", mapOf("text" to text, "limit" to 6)) as SearchResultsDto }, private)
                }
                "episode" -> later(interaction, private) {
                    cards.episode(user, requireNotNull(interaction.string("episode")) { "Katero epizodo?" }, private)
                }
                "idea" -> later(interaction, private) {
                    idea(user, requireNotNull(interaction.string("title")) { "Ideja potrebuje naslov." }, interaction.string("summary"), private)
                }
                "ideas" -> later(interaction, private) { ideas(user, private) }
                "sessions" -> later(interaction, private) { sessions(private) }
                "attention" -> later(interaction, private) { cards.attention(attention.concerns(), private) }
                "ask" -> later(interaction, private) {
                    asker.ask(user, requireNotNull(interaction.string("question")) { "Kaj naj odgovorim?" }, private)
                }
                "tool" -> later(interaction, private = true) { tool(user, interaction) }
                "Shrani kot idejo" -> {
                    val text = interaction.targetMessage?.path("content")?.asString("").orEmpty().trim()
                    DiscordAnswer.Now(Reply.modal(ideaModal(text.lineSequence().firstOrNull().orEmpty(), text.lines().drop(1).joinToString("\n").trim())))
                }
                "Zabeleži objavo" -> {
                    val text = interaction.targetMessage?.path("content")?.asString("").orEmpty()
                    val url = Regex("""https://\S+""").find(text)?.value?.trimEnd('>', ')', '.', ',')
                    DiscordAnswer.Now(Reply.modal(DiscordUi.modal("iva:distribution", "Zabeleži objavo epizode", listOf(
                        DiscordUi.input("url", "Povezava do objave", url, max = 2000),
                        DiscordUi.input("episode", "Koda epizode, npr. S05E08", max = 100),
                        DiscordUi.input("note", "Opomba", long = true, required = false, max = MAX_DISTRIBUTION_NOTE_LENGTH),
                    ))))
                }
                else -> DiscordAnswer.Now(Reply.note("Iva tega ukaza ne pozna več."))
            }
        }
    }

    private fun whoami(interaction: Interaction): DiscordAnswer {
        val user = known(interaction)
        return later(interaction, private = true) {
            val me = user.acting { tools.call("whoami", emptyMap()) as CurrentUserDto }
            val who = me.person?.let { "**${DiscordUi.escaped(it.name)}** (${DiscordUi.escaped(me.username.orEmpty())})" }
                ?: "**${DiscordUi.escaped(me.username.orEmpty())}**, še brez osebe v MetaOS"
            val what = when {
                me.staff -> "ekipa Ogrodja: Iva vam odgovori na vse"
                me.member -> "član: Iva vam pove o dogodkih, ekipa vam lahko podeli več"
                else -> "prijavljeni, a še ne član: potrdite svoj e-naslov"
            }
            DiscordUi.message(DiscordUi.container(listOf(DiscordUi.text("V MetaOS ste $who, $what."))), ephemeral = true)
        }
    }

    private fun idea(user: DiscordUser, title: String, summary: String?, private: Boolean): Map<String, Any?> {
        val created = user.acting {
            val episode = tools.call("create_episode", mapOf("title" to title)) as EpisodeDto
            if (summary != null) tools.call("update_episode", mapOf("code" to episode.id.toString(), "tinySummary" to summary))
            episode
        }
        return cards.episode(user, created.id.toString(), private, lead = "Ideja je dodana. Ekipa jo vidi na strani Ideje in v forumu.")
    }

    private fun ideas(user: DiscordUser, private: Boolean): Map<String, Any?> {
        val ranked = user.acting {
            reading.execute {
                val ideas = episodes.findByStatusOrderByAddedDateDescTitleAsc(EpisodeStatus.IDEA)
                votes.onEpisodes(ideas).entries.sortedWith(compareByDescending<Map.Entry<Episode, VotesDto>> { it.value.score }.thenByDescending { it.key.addedDate })
                    .take(10).map { it.key.toDto() to it.value.score }
            }!!
        }
        return cards.ideas(ranked, private)
    }

    private fun sessions(private: Boolean): Map<String, Any?> {
        val today = LocalDate.now(LJUBLJANA)
        val upcoming = reading.execute {
            sessions.findAllByOrderByDateDesc().filter { it.date >= today }.sortedBy { it.date }.take(8)
                .map { it.toDto() to episodes.findBySessionOrderByCodeDesc(it).map { e -> e.toDto() } }
        }!!
        return cards.sessions(upcoming, private)
    }

    private fun events(interaction: Interaction): Map<String, Any?> {
        val today = LocalDate.now(LJUBLJANA)
        val (from, to, heading) = when (interaction.string("when")) {
            "today" -> Triple(today, today, "Danes")
            "next" -> today.with(TemporalAdjusters.next(java.time.DayOfWeek.MONDAY)).let { Triple(it, it.plusDays(6), "Naslednji teden") }
            else -> Triple(today, today.with(TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY)), "Ta teden")
        }
        val region = interaction.string("region")
        val listed = eventsMcp.list(from = from.toString(), to = to.toString(), region = region)
        return cards.events(listed, heading + (region?.let { " · ${Region.parse(it).label}" } ?: ""))
    }

    private fun tool(user: DiscordUser, interaction: Interaction): Map<String, Any?> {
        val tool = tools.find(requireNotNull(interaction.string("name")) { "Katero orodje?" })
        if (tool.destructive && interaction.option("confirm")?.asBoolean(false) != true) {
            return cards.note("**${tool.title}** spreminja ali briše, kar je že tam. Če ste prepričani, ga pokličite znova z `confirm: True`.")
        }
        val arguments = interaction.string("arguments")?.let {
            runCatching { json.readValue(it, Map::class.java) }.getOrElse { throw IllegalArgumentException("Argumenti niso veljaven JSON objekt.") }
        }.orEmpty().mapKeys { it.key.toString() }
        val result = user.acting { tools.call(tool.name, arguments) }
        return cards.toolResult(tool, json.writerWithDefaultPrettyPrinter().writeValueAsString(result))
    }

    // --- Buttons and modals: iva:<what>:<episode ID>[:<more>]

    private fun component(interaction: Interaction): DiscordAnswer {
        val parts = interaction.customId.split(':')
        val user = staff(interaction)
        val episode = parts.getOrNull(2)?.let(UUID::fromString) ?: return DiscordAnswer.Now(Reply.note("Iva tega gumba ne pozna."))
        return when (parts.getOrNull(1)) {
            "vote" -> later(interaction, private = false, update = true) {
                val clicked = Vote.valueOf(parts[3])
                user.acting {
                    val mine = reading.execute { votes.of(episodes.findById(episode).orElseThrow()).mine }
                    tools.call("vote_on_idea", mapOf("code" to episode.toString(), "vote" to if (mine == clicked) Vote.NONE else clicked))
                }
                if (threads.of(episode) == interaction.channelId) threads.starter(episode)
                else DiscordUi.message(cards.episodeCard(episode, forum = false))
            }
            "comment" -> DiscordAnswer.Now(Reply.modal(DiscordUi.modal("iva:comment:$episode", "Komentar", listOf(
                DiscordUi.input("body", "Komentar (Markdown)", long = true, max = MAX_COMMENT_LENGTH),
            ))))
            "thread" -> later(interaction, private = true) {
                val thread = threads.open(episode)
                cards.note("Nit epizode: https://discord.com/channels/${config.guildId}/$thread")
            }
            else -> DiscordAnswer.Now(Reply.note("Iva tega gumba ne pozna."))
        }
    }

    private fun modal(interaction: Interaction): DiscordAnswer {
        val user = staff(interaction)
        val parts = interaction.customId.split(':')
        val private = interaction.channelId !in config.teamChannels
        return when (parts.getOrNull(1)) {
            "idea" -> later(interaction, private) {
                idea(user, requireNotNull(interaction.field("title")) { "Ideja potrebuje naslov." }, interaction.field("summary"), private)
            }
            "comment" -> later(interaction, private = true) {
                val episode = parts[2]
                user.acting { tools.call("comment_on_episode", mapOf("code" to episode, "body" to requireNotNull(interaction.field("body")))) }
                cards.note("Komentar je dodan." + (threads.of(UUID.fromString(episode))?.let { " Tudi v niti: https://discord.com/channels/${config.guildId}/$it" } ?: ""))
            }
            "distribution" -> later(interaction, private = true) {
                val code = requireNotNull(interaction.field("episode")) { "Katera epizoda?" }
                user.acting {
                    tools.call("add_episode_distribution", mapOf(
                        "code" to code, "url" to requireNotNull(interaction.field("url")) { "Kje je objava?" }, "note" to interaction.field("note"),
                    ))
                }
                cards.note("Objava je zabeležena pri $code.")
            }
            else -> DiscordAnswer.Now(Reply.note("Iva tega obrazca ne pozna."))
        }
    }

    // --- Autocomplete

    private fun autocomplete(interaction: Interaction): Map<String, Any?> {
        val (name, typed) = interaction.focused() ?: return Reply.choices(emptyList())
        val user = users.takeIf { it.enabled }?.find(interaction.userId)?.takeIf { it.staff } ?: return Reply.choices(emptyList())
        return when (name) {
            "episode" -> Reply.choices(user.acting {
                val found = if (typed.isBlank()) emptyList()
                else (tools.call("search", mapOf("text" to typed, "limit" to 25)) as SearchResultsDto).let { listOfNotNull(it.episode) + it.episodes.map { hit -> hit.episode } }
                found.distinctBy { it.id }.map { listOfNotNull(it.code, it.title).joinToString(" · ") to (it.code ?: it.id.toString()) }
            })
            "name" -> Reply.choices(tools.tools.values.filter { typed.isBlank() || typed.lowercase() in it.name || typed.lowercase() in it.title.lowercase() }
                .map { "${it.name} · ${it.title}" to it.name })
            else -> Reply.choices(emptyList())
        }
    }

    // --- Who's asking

    private fun known(interaction: Interaction): DiscordUser {
        if (!users.enabled) throw DiscordNotAllowed("Iva še ne ve, kdo je kdo: MetaOS nima dostopa do uporabnikov Keycloaka.")
        return users.find(interaction.userId) ?: throw DiscordNotAllowed(
            "Iva vas še ne pozna. Prijavite se na ${config.siteUrl} z Discordom (ali ga povežite v meniju svojega računa) in poskusite znova.",
        )
    }

    private fun staff(interaction: Interaction): DiscordUser = known(interaction).also {
        if (!it.staff) throw DiscordNotAllowed("To je samo za ekipo Ogrodja.")
    }

    private fun later(interaction: Interaction, private: Boolean, update: Boolean = false, work: () -> Map<String, Any?>) =
        DiscordAnswer.Later(private, update) { work() }

    private fun ideaModal(title: String, summary: String) = DiscordUi.modal("iva:idea", "Nova ideja za epizodo", listOf(
        DiscordUi.input("title", "Naslov", title.take(200), max = 200),
        DiscordUi.input("summary", "Kratek povzetek", summary.take(1000), long = true, required = false, max = 1000),
    ))

    private fun command(name: String, description: String, vararg options: Map<String, Any?>) = mapOf(
        "type" to CHAT_INPUT, "name" to name, "description" to description.take(100), "options" to options.toList(),
        "contexts" to listOf(0), "integration_types" to listOf(0),
    )

    private fun option(
        name: String, description: String, required: Boolean = false, autocomplete: Boolean = false,
        choices: List<Pair<String, String>> = emptyList(),
    ) = mapOf(
        "type" to STRING, "name" to name, "description" to description.take(100), "required" to required,
        "autocomplete" to autocomplete.takeIf { it }, "choices" to choices.takeIf { it.isNotEmpty() }?.map { (n, v) -> mapOf("name" to n, "value" to v) },
    ).filterValues { it != null }
}

/** Declares Iva's commands to Discord once MetaOS is up: the guild's, all at once, so a renamed one doesn't linger */
@Component
class DiscordCommandsRegistration(private val config: DiscordConfig, private val api: DiscordApi, private val commands: DiscordCommands) {
    private val log = LoggerFactory.getLogger(DiscordCommandsRegistration::class.java)

    @EventListener(ApplicationReadyEvent::class)
    fun register() {
        if (!config.enabled || config.applicationId.isBlank() || config.guildId.isBlank()) return
        try {
            api.overwriteGuildCommands(commands.definitions())
        } catch (e: Exception) {
            log.warn("Couldn't declare Iva's commands to Discord: {}", e.message)
        }
    }
}

/**
 * How Iva shows MetaOS in Discord: Components V2 cards, in Slovenian, with links to the pages. Names and titles are
 * escaped, so nothing in them is taken for Markdown, a mention or a link; summaries and comments are the team's Markdown.
 */
@Component
class DiscordCards(
    private val config: DiscordConfig,
    private val tools: LocalTools,
    private val attention: Attention,
    private val episodes: EpisodesRepository,
    private val images: ImagesRepository,
    private val imageUrls: ObjectProvider<Images>,
    private val threads: ObjectProvider<DiscordThreads>,
    transactions: PlatformTransactionManager,
) {
    private val reading = TransactionTemplate(transactions).apply { isReadOnly = true }
    private val site get() = config.siteUrl

    fun note(text: String) = DiscordUi.message(DiscordUi.container(listOf(DiscordUi.text(text)), DiscordUi.QUIET), ephemeral = true)

    fun episodeUrl(code: String?, id: UUID?) = "$site/episodes/${code ?: id}"

    /** An episode as the one asking sees it (their own vote, the team's people), with what they can do about it */
    fun episode(user: DiscordUser, ref: String, private: Boolean, lead: String? = null): Map<String, Any?> = user.acting {
        val episode = reading.execute { requireNotNull(episodes.findByRef(ref)) { "Epizode $ref ni." } }!!
        DiscordUi.message(episodeCard(checkNotNull(episode.id), lead, forum = false), ephemeral = private)
    }

    /**
     * An episode's card: its title, stage and session, its thumbnail, who's on it, its tiny summary, its votes while it's
     * an idea, what needs attention, where to listen, and buttons; [forum] for its post's first message, which everyone
     * in the forum sees, so without anyone's own vote
     */
    fun episodeCard(id: UUID, lead: String? = null, forum: Boolean): Map<String, Any?> = reading.execute {
        val episode = requireNotNull(episodes.findById(id).orElse(null)) { "Te epizode ni več." }
        val ref = id.toString()
        val people = (tools.call("list_episode_people", mapOf("code" to ref)) as List<*>).filterIsInstance<EpisodePersonDto>()
        val ideaVotes = if (episode.status == EpisodeStatus.IDEA) tools.call("list_idea_votes", mapOf("code" to ref)) as VotesOutDto else null
        val concerns = attention.concerns(episodeId = id).flatMap { it.reasons }
        val thumbnail = episode.thumbnailImageId?.let { images.findById(it).orElse(null) }?.let { image ->
            imageUrls.ifAvailable?.toDto(image)?.let { dto -> dto.sizes.firstOrNull { it.width >= 640 }?.url ?: dto.url }
        }
        val url = episodeUrl(episode.code, id)
        val heading = listOfNotNull(episode.code?.let { "`$it`" }, "[${DiscordUi.escaped(episode.title)}]($url)").joinToString(" ")
        val meta = listOfNotNull(
            episode.show?.name?.let(DiscordUi::escaped), episode.status.label(),
            episode.session?.let { s -> "snemanje ${DATE.format(s.date)}" + (s.name ?: s.location)?.let { " · ${DiscordUi.escaped(it)}" }.orEmpty() + if (s.cancelled) " (preklicano)" else "" },
            episode.recordingDate?.takeIf { episode.session == null }?.let { "snemanje ${DATE.format(it)}" },
            episode.airedDate?.let { "objavljena ${DATE.format(it)}" },
            episode.recommendedBy?.let { "predlaga ${DiscordUi.escaped(it.name)}" },
        ).joinToString(" · ")
        val top = listOfNotNull(lead, "### $heading", meta).joinToString("\n")
        val who = people.filter { Role.CANDIDATE !in it.roles || it.roles.size > 1 }.takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { p -> "${DiscordUi.escaped(p.name)} (${p.roles.filter { it != Role.CANDIDATE }.joinToString(", ") { it.label() }})" }
        val candidates = people.filter { Role.CANDIDATE in it.roles }.takeIf { it.isNotEmpty() }?.joinToString(", ") { DiscordUi.escaped(it.name) }
        val voted = ideaVotes?.let { v ->
            "**Glasovi:** ${v.score} (▲ ${v.up} · ▼ ${v.down})" +
                v.voters.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = " · ") { "${if (it.vote == Vote.UP) "▲" else "▼"} ${DiscordUi.escaped(it.name)}" }.orEmpty()
        }
        val listen = listOfNotNull(
            episode.youtubeUrl?.let { DiscordUi.link("YouTube", it) }, episode.spotifyUrl?.let { DiscordUi.link("Spotify", it) },
            episode.applePodcastsUrl?.let { DiscordUi.link("Apple Podcasts", it) }, episode.patreonUrl?.let { DiscordUi.link("Patreon", it) },
        )
        val thread = threads.ifAvailable?.of(id)
        // A button's emoji has to be one Discord knows, or it refuses the whole message: ▲ and ▼ aren't (Invalid emoji)
        val actions = listOfNotNull(
            ideaVotes?.let { DiscordUi.button("Za", "iva:vote:$id:UP", style = 3, emoji = "👍") },
            ideaVotes?.let { DiscordUi.button("Proti", "iva:vote:$id:DOWN", style = 4, emoji = "👎") },
            DiscordUi.button("Komentiraj", "iva:comment:$id", emoji = "💬"),
            if (!forum && config.forumChannel.isNotBlank()) {
                thread?.let { DiscordUi.link("Nit", "https://discord.com/channels/${config.guildId}/$it") }
                    ?: DiscordUi.button("Odpri nit", "iva:thread:$id", emoji = "🧵")
            } else null,
            DiscordUi.link("Odpri v MetaOS", url),
        )
        DiscordUi.container(listOf(
            thumbnail?.let { DiscordUi.section(listOf(top), DiscordUi.thumbnail(it, episode.title)) } ?: DiscordUi.text(top),
            episode.tinySummary?.let { DiscordUi.text(DiscordUi.cut(it, 600)) },
            listOfNotNull(who?.let { "**Ljudje:** $it" }, candidates?.let { "**Kandidati:** $it" }, voted).takeIf { it.isNotEmpty() }
                ?.let { DiscordUi.text(it.joinToString("\n")) },
            concerns.takeIf { it.isNotEmpty() }?.let { DiscordUi.text(it.joinToString("\n") { c -> "⚠️ $c" }) },
            DiscordUi.row(listen),
            DiscordUi.separator(),
            DiscordUi.row(actions),
        ), accent = if (concerns.isNotEmpty()) 0xF59E0B else DiscordUi.ACCENT)
    }!!

    fun search(text: String, found: SearchResultsDto, private: Boolean): Map<String, Any?> {
        val parts = buildList {
            found.episode?.let { add("**Epizoda:** ${episodeLine(it)}") }
            if (found.episodes.isNotEmpty()) add("**Epizode** (${found.episodeCount})\n" + found.episodes.joinToString("\n") { "- " + episodeLine(it.episode) })
            if (found.people.isNotEmpty()) add("**Ljudje** (${found.personCount})\n" + found.people.joinToString("\n") {
                "- [${DiscordUi.escaped(it.person.name)}]($site/people/${it.person.id})"
            })
            if (found.sessions.isNotEmpty()) add("**Snemanja** (${found.sessionCount})\n" + found.sessions.joinToString("\n") {
                "- [${DATE.format(it.session.date)}${(it.session.name ?: it.session.location)?.let { n -> " · ${DiscordUi.escaped(n)}" }.orEmpty()}]($site/sessions/${it.session.id})"
            })
            if (found.organisations.isNotEmpty()) add("**Organizacije** (${found.organisationCount})\n" + found.organisations.joinToString("\n") {
                "- [${DiscordUi.escaped(it.organisation.name)}]($site/organizacije/${it.organisation.id})"
            })
            if (found.events.isNotEmpty()) add("**Dogodki** (${found.eventCount})\n" + found.events.joinToString("\n") { "- " + eventLine(it.event) })
        }
        val link = DiscordUi.link("Vse v MetaOS", DiscordUi.url("$site/search", mapOf("q" to text)))
        return DiscordUi.message(DiscordUi.container(listOf(
            DiscordUi.text("### Iskanje: ${DiscordUi.escaped(text)}"),
            DiscordUi.text(parts.joinToString("\n\n").ifBlank { "Nič ni najdeno." }),
            DiscordUi.row(listOf(link)),
        )), ephemeral = private)
    }

    fun ideas(ranked: List<Pair<EpisodeDto, Int>>, private: Boolean) = DiscordUi.message(DiscordUi.container(listOf(
        DiscordUi.text("### Najbolj želene ideje"),
        DiscordUi.text(ranked.joinToString("\n") { (idea, score) -> "**${"%+d".format(score)}** ${episodeLine(idea)}" }.ifBlank { "Idej še ni." }),
        DiscordUi.row(listOf(DiscordUi.link("Ideje v MetaOS", "$site/ideas?group=votes"))),
    )), ephemeral = private)

    fun sessions(upcoming: List<Pair<SessionDto, List<EpisodeDto>>>, private: Boolean) = DiscordUi.message(DiscordUi.container(listOf(
        DiscordUi.text("### Prihajajoča snemanja"),
        DiscordUi.text(upcoming.joinToString("\n\n") { (s, list) ->
            val name = (s.name ?: s.location)?.let(DiscordUi::escaped) ?: "Snemanje"
            "**[${DAY.format(s.date)}]($site/sessions/${s.id})** · $name" + (if (s.cancelledAt != null) " (preklicano)" else "") +
                list.joinToString("") { "\n- ${episodeLine(it)}" }
        }.ifBlank { "Ni načrtovanih snemanj." }),
    )), ephemeral = private)

    fun events(listed: List<EventDto>, heading: String) = DiscordUi.message(DiscordUi.container(listOf(
        DiscordUi.text("### Dogodki · $heading"),
        DiscordUi.text(listed.take(25).joinToString("\n") { "- " + eventLine(it) }.ifBlank { "Ni dogodkov." } +
            if (listed.size > 25) "\n… in še ${listed.size - 25}" else ""),
        DiscordUi.row(listOf(DiscordUi.link("Vsi dogodki", "$site/dogodki"))),
    )))

    fun attention(concerns: List<Concern>, private: Boolean, heading: String = "Kaj potrebuje pozornost") = DiscordUi.message(DiscordUi.container(listOf(
        DiscordUi.text("### $heading"),
        DiscordUi.text(concerns.joinToString("\n") { c ->
            "- ${listOfNotNull(c.code?.let { "`$it`" }, "[${DiscordUi.escaped(c.title)}](${episodeUrl(c.code, c.episodeId)})").joinToString(" ")}: ${c.reasons.joinToString("; ")}"
        }.ifBlank { "Vse je v redu." }),
        DiscordUi.row(listOf(DiscordUi.link("Domov", site))),
    ), accent = if (concerns.isEmpty()) DiscordUi.QUIET else 0xF59E0B), ephemeral = private)

    fun toolResult(tool: LocalTool, result: String) = DiscordUi.message(DiscordUi.container(listOf(
        DiscordUi.text("**${tool.title}** (`${tool.name}`)"),
        DiscordUi.text("```json\n${DiscordUi.cut(result.replace("```", "ˋˋˋ"), 3600)}\n```"),
    ), DiscordUi.QUIET), ephemeral = true)

    private fun episodeLine(e: EpisodeDto) =
        listOfNotNull(e.code?.let { "`$it`" }, "[${DiscordUi.escaped(e.title)}](${episodeUrl(e.code, e.id)})", "· ${e.status.label()}").joinToString(" ")

    private fun eventLine(e: EventDto): String {
        val start = e.start.atZone(LJUBLJANA)
        val time = if (e.hasStartTime) " ${TIME.format(start)}" else ""
        val where = e.place?.let { listOfNotNull(it.name, it.address).firstOrNull() }?.let { " · ${DiscordUi.escaped(DiscordUi.cut(it, 60))}" }.orEmpty()
        return "**${DAY.format(start)}$time** [${DiscordUi.escaped(DiscordUi.cut(e.title, 120))}]($site/dogodki/${e.id}) · ${DiscordUi.escaped(e.organisation)}$where"
    }
}

/**
 * "Ask Iva": a question about anything in MetaOS, answered by a model (OpenRouter's, as the agents', Agents.kt) with
 * MetaOS's tools that only read, called as whoever asked (LocalTools, DiscordUser.acting): so it sees only what they
 * may, and changes nothing. Off without OPENROUTER_API_KEY.
 */
@Component
class DiscordAsk(
    private val tools: LocalTools,
    private val model: ObjectProvider<org.springframework.ai.chat.model.ChatModel>,
    private val config: DiscordConfig,
    private val json: JsonMapper,
    @Value("\${OPENROUTER_API_KEY:}") private val apiKey: String,
) {
    fun ask(user: DiscordUser, question: String, private: Boolean): Map<String, Any?> {
        val chat = model.ifAvailable?.takeIf { apiKey.isNotBlank() } ?: throw DiscordNotAllowed("Iva brez modela (OPENROUTER_API_KEY) ne odgovarja na vprašanja.")
        val callbacks = tools.tools.values.filter { it.readOnly }.map { LocalToolCallback(it, user, tools, json) }
        val answer = user.acting {
            org.springframework.ai.chat.client.ChatClient.builder(chat).build().prompt()
                .system(system())
                .user(question)
                .toolCallbacks(callbacks)
                .call().content().orEmpty()
        }
        return DiscordUi.message(DiscordUi.container(listOf(
            DiscordUi.text("> ${DiscordUi.escaped(DiscordUi.cut(question, 300))}"),
            DiscordUi.text(DiscordUi.cut(answer.ifBlank { "Na to ne znam odgovoriti." }, 3500)),
        )), ephemeral = private)
    }

    private fun system() = """
        Si Iva, pomočnica ekipe Ogrodja (slovenski podkast in skupnost razvijalcev) v MetaOS, njenem sistemu za epizode,
        ideje, ljudi, snemanja, organizacije in dogodke. Danes je ${LocalDate.now(LJUBLJANA)} (Ljubljana).
        Odgovarjaj v slovenščini, kratko in natančno, v Discordovem Markdownu (brez tabel), največ 3000 znakov.
        Podatke vedno vzemi iz orodij MetaOS; ničesar si ne izmišljuj, in povej, če česa ne najdeš. Orodja samo berejo:
        za spremembe predlagaj ukaze /idea, /episode ali /tool ali stran MetaOS.
        Povezave do strani: epizoda ${config.siteUrl}/episodes/<koda ali ID>, oseba ${config.siteUrl}/people/<ID>,
        snemanje ${config.siteUrl}/sessions/<ID>, dogodek ${config.siteUrl}/dogodki/<ID>.
    """.trimIndent()
}

/** One of MetaOS's tools as a tool of Spring AI's, for [DiscordAsk]: called in MetaOS, as [user] */
class LocalToolCallback(
    private val tool: LocalTool,
    private val user: DiscordUser,
    private val tools: LocalTools,
    private val json: JsonMapper,
) : org.springframework.ai.tool.ToolCallback {

    private val definition = org.springframework.ai.tool.definition.ToolDefinition.builder()
        .name(tool.name)
        .description(tool.description.ifBlank { tool.title })
        .inputSchema(json.writeValueAsString(schema()))
        .build()

    override fun getToolDefinition() = definition

    override fun call(toolInput: String): String = try {
        @Suppress("UNCHECKED_CAST")
        val arguments = (if (toolInput.isBlank()) emptyMap<String, Any?>() else json.readValue(toolInput, Map::class.java) as Map<String, Any?>)
        json.writeValueAsString(user.acting { tools.call(tool.name, arguments) })
    } catch (e: IllegalArgumentException) {
        json.writeValueAsString(mapOf("error" to e.message))
    }

    private fun schema(): Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to tool.params.associate { it.name to (typeOf(it.type) + ("description" to it.description)) },
        "required" to tool.params.filter { it.required }.map { it.name },
    )

    private fun typeOf(type: java.lang.reflect.Type): Map<String, Any?> = when {
        type == String::class.java || type == UUID::class.java -> mapOf("type" to "string")
        type in setOf(Int::class.java, Integer::class.java, Long::class.java, java.lang.Long::class.java) -> mapOf("type" to "integer")
        type in setOf(Boolean::class.java, java.lang.Boolean::class.java) -> mapOf("type" to "boolean")
        type in setOf(Double::class.java, java.lang.Double::class.java) -> mapOf("type" to "number")
        type is Class<*> && type.isEnum -> mapOf("type" to "string", "enum" to type.enumConstants.map { it.toString() })
        type is java.lang.reflect.ParameterizedType && (type.rawType as? Class<*>)?.let { Collection::class.java.isAssignableFrom(it) } == true ->
            mapOf("type" to "array", "items" to typeOf(type.actualTypeArguments.first()))
        else -> mapOf("type" to "string")
    }
}

/** A day, Ljubljana's, as an instant, for comparisons */
internal fun LocalDate.startInstant(): Instant = atStartOfDay(LJUBLJANA).toInstant()
