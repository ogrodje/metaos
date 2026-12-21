# Members

Who gets what in MetaOS, and why (OG-109). There are three kinds of people:

- **Anyone**, not signed in: what's public. The released episodes and the people on them, the events, the supporters.
- **Members**: anyone who signs in with Discord or Google, once Keycloak has verified their email (realm role
  `metaos-member`, every user's). They take part: they see what's in the works and vote on what's next, and keep their
  own profile.
- **Staff**: the team, members an admin gives `metaos-user` (CLAUDE.md, Authentication). Everything.

A member the team turns writing on for is also a **writer** (OG-143, Writers below): they write and publish posts under
their own page, `ogrodje.si/people/<handle>`.

Members change nothing but their own votes and their own profile, and see nothing that's the team's own: its
discussions and history, its files, who might be a guest, who suggested what, the titles it's still testing, people's
emails and finance details, Patreon's members. Ogrodje's vision says it's by professionals, for professionals and with
them: members are the "with them".

The rules are in [`Members.kt`](src/main/kotlin/si/ogrodje/metaos/Members.kt) (`MEMBER_TOOLS`, `teamView`) and
[`Profiles.kt`](src/main/kotlin/si/ogrodje/metaos/Profiles.kt); [`MembersTest`](src/test/kotlin/si/ogrodje/metaos/MembersTest.kt)
checks them.

## MCP tools

A member's MCP client signs in as any other (Keycloak's `mcp:tools` scope maps `metaos-member` too). MetaOS lists a
member only these tools, refuses them any other before it does anything, and has each leave out what's the team's when
a member asks. The Usage page marks them (`member` in `fe/src/tools.ts`).

| Tool | What a member gets | Why |
|---|---|---|
| `whoami` | Who they are, their account and the person they are | To know they're signed in, and as whom |
| `my_episodes` | The episodes they're on, without those they're only a candidate for | Their own; a candidacy is the team's until it's confirmed |
| `list_episodes` | Every episode, ideas and those in the works too, without who recommended them | To follow what's in the works |
| `get_episode` | An episode with its summaries, without the B and C titles, who recommended it, or the AI's summary | The titles are A/B tested until one wins; the AI's summary is a draft |
| `list_shows`, `get_show` | The shows | Public already, to find episodes by them |
| `list_idea_votes` | An idea's score, ups and downs, and their own vote; not who voted | Who voted how stays the team's |
| `vote_on_idea`, `upvote_idea`, `downvote_idea` | Vote, as themselves, on an idea | Members say what's recorded next |
| `list_events` | The Events page's events; not the hidden ones | Public already, as the Events page |
| `list_posts`, `get_post` | Writers' published posts, and their own drafts | Public already, on the writers' pages |
| `list_post_votes` | A post's score, ups and downs, and their own vote; not who voted | As ideas' |
| `vote_on_post`, `upvote_post`, `downvote_post` | Vote, as themselves, on a published post that isn't theirs nor archived | Readers say what's worth reading |

### What members don't get, and why

| Tools | Why not |
|---|---|
| Every tool that creates, changes or deletes (episodes, people, sessions, shows, organisations, events, links, pictures, Patreon, YouTube, transcripts, distribution) | The team curates MetaOS. A member's own changes are their vote and their profile (below) |
| `search` | It finds sessions with their addresses, organisations with their finance details, hidden events and people's emails |
| `list_people`, `list_person_episodes`, `list_episode_people` | People's emails, and who's a candidate |
| Comments, `get_history`, `list_recent_changes` | The team's discussions and its history, who did what |
| Sessions | Where recordings are, addresses included |
| Drive, Koofr, Dropbox, video and audio, transcripts | The team's files and work in progress |
| Organisations | Finance details, contacts and the partnerships being made |
| Patreon | Patreon's members, their pledges and emails |
| YouTube | Private and scheduled videos |
| Distribution | Where the team posts, and its notes |
| Accounts | Who signs in as whom; only one user links accounts |

Profiles aren't kept over MCP yet: on MetaOS's pages only (below). A tool for it would be `update_my_profile`, then a
member tool.

## GraphQL and the pages

| What | Anyone | Members | Staff |
|---|---|---|---|
| Released episodes, their people and pictures | ✓ | ✓ | ✓ |
| Episodes in the works (`episodes`, `episode`), on the Episodes page by stage | | ✓, without the team's fields | ✓ |
| Ideas (`ideas`), the Ideas page and its tab | | ✓, without who recommended them | ✓ |
| An episode's people | released only, no candidates | no candidates | ✓ |
| People's pages | on a released episode | also on one in the works, and their own | ✓ |
| Votes (`Episode.votes`) | | score, ups, downs, their own | and who voted |
| `voteOnIdea` | | ✓ | ✓ |
| Posts (`posts`, `post`, `postAt`, `Person.posts`), writers' pages (`personByHandle`) | published, not hidden | and their own drafts | and the hidden ones (`hiddenPosts`) |
| `voteOnPost` | | ✓ | ✓ |
| Writing (`myPosts`, `createPost`, `savePostDraft`, `addPostImage`, `publishPost`, `unpublishPost`, `archivePost`, `unarchivePost`, `discardPostDraft`, `deletePost`, `setMyHandle`) | | writers, their own | their own |
| `setPersonWriter`, `setPersonHandle`, `hidePost`, `unhidePost` | | | ✓ |
| Their own profile (`updateProfile`, `setPersonAvatar`, `removePersonAvatar`, `imageUpload`) | | their own | anyone's |
| Comments, history, docs, Koofr and Dropbox folders, media, transcripts, distribution, YouTube, sessions, organisations, recent changes, upcoming recordings, search | | | ✓ |

The team's fields on an episode stay empty for members, as for anyone not signed in: `titleB`, `titleC`,
`machineSummary`, `recommendedBy`, `history`, `comments`, `documents`, the folders, `media`, `transcripts`,
`distributions`, `youtubeVideos`, a session's address and episodes.

## Their profile

A member's profile is the person they are (`Accounts.signedInPerson`): their account's, which MetaOS links when they
sign in with the email the team gave their person (Accounts, in CLAUDE.md), verified by Keycloak, so nobody claims
another's. There's nothing to claim by hand: once the team gives their person their email, the next sign-in links them,
and their page says "This is your profile". Until then, Home tells them their email isn't anyone's yet.

They change, on their page:

- their bio (up to 1,000 characters) and where they're online (website, LinkedIn, X, Instagram, Facebook, GitHub, as
  `set_person_link` checks them), with Edit profile (`ProfileEdit.vue`, `updateProfile`);
- their picture, with Upload and Remove (`PictureEdit.vue`), as the team does: `imageUpload` signs an upload to the
  private bucket, deleted in a day unless `setPersonAvatar` makes it theirs; at most 20 an hour, as uploads cost storage
  (staff, any number).

Their name and email stay the team's: the episodes credit them by their name, and their email is what links their
account. Every change is in the person's history, as whoever made it.

## Writers

Staff write, and turn writing on for a member, one by one (`set_person_writer`, `setPersonWriter`, Writing in their
person's panel, `WriterSwitch.vue`), which gives their person a handle from their name if it has none. A writer
publishes at once: nobody reviews a post first, and staff hide one that shouldn't be there (`hide_post`, with why, which
its author sees). Writing is a person's, so a member needs one (Their profile, above) before the team can turn it on.

Their tools (`WRITER_TOOLS` in `Members.kt`), listed only to writers, as the Usage page marks them (`writer` in
`fe/src/tools.ts`; `UsageToolsTest` compares them):

| Tool | What it does |
|---|---|
| `list_my_posts` | Their posts, drafts too |
| `create_post`, `update_post_draft`, `discard_post_draft` | A draft, in Markdown, saved with its version, so an assistant doesn't overwrite what was saved elsewhere |
| `add_post_image` | A picture for a post, published as any is (Pictures, CLAUDE.md), as its Markdown or its cover |
| `publish_post`, `unpublish_post` | On their page at once, or off it, staying theirs |
| `archive_post`, `unarchive_post` | Still at its address, marked as no longer current, folded on their page, out of the feed and the sitemap, and taking no new votes |
| `delete_post` | Gone, soft-deleted as everything is |
| `set_my_handle` | Their address; the old one still leads to them |

On the pages: Write in their menu (`/write`, `WriteView.vue`): their address, a new post by its title, and their posts
by what they are; and the editor (`/write/<id>`, `PostEditView.vue`), which saves as they type.

## Home

Anyone not signed in gets "Join the professionals" (`JoinOgrodje.vue`) under the latest releases, in place of "On
Ogrodje's team?": two doors, as signing in here and joining Ogrodje's Discord server are two things, neither of which
does the other, built the same: the place's mark, its name and a sentence, four things to do there, and its way in.
Membership on ogrodje.si: what a member does (what's in the works, the ideas to vote on, their profile, and Ogrodje in
their AI assistant over MCP), and Sign in with Discord or Google; and the chat on Discord: what it's for, its channels
by their names (#build-n-hack, #news-n-tools, #ai, #jobs), and Open Ogrodje's Discord server. Then Ogrodje's vision. A
member gets the same doors, the first with its four as links (the Episodes, Ideas and Usage pages, and their own) and
You're signed in at its foot.

## Trying it

Development and previews have `member` / `member` beside `dev` / `dev` (`infra/keycloak/realm/realm.tf`), a member who
isn't staff, with `member@metaos.local`, which `preview/seed.sql` gives Jan Oblak: a guest on S01E04 (in production)
and a candidate for an idea, which as a member he doesn't see.
