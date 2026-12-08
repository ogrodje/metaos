-- Iva, MetaOS's bot in Ogrodje's Discord (DiscordFeed.kt, CLAUDE.md's Discord): what it keeps of its own to tell
-- MetaOS and Discord to each other. Its own bookkeeping, as event_scrapes is: no audit trigger, as nobody changes it.

-- An episode's post in the team's forum, a thread: every idea's, and any other episode's the team opened. card_id is
-- the message with its card, which Iva keeps up to date: the post's first, where Iva made the post (its ID is the
-- thread's), or Iva's reply in it, where someone on the team made the post, which made the idea.
CREATE TABLE discord_threads
(
    episode_id UUID PRIMARY KEY REFERENCES episodes (id),
    thread_id  TEXT        NOT NULL UNIQUE,
    card_id    TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- A comment and its message in its episode's thread, either way: written in MetaOS and told in the thread by Iva, or
-- written in the thread and made a comment by whoever wrote it (from_discord, with their Discord user ID), so neither is
-- told twice, and an edit or a delete follows it.
CREATE TABLE discord_messages
(
    comment_id      UUID PRIMARY KEY,
    message_id      TEXT        NOT NULL UNIQUE,
    thread_id       TEXT        NOT NULL,
    from_discord    BOOLEAN     NOT NULL,
    discord_user_id TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- How far Iva has told: the audit log's last row it told (feed), or the day it last said what needs attention
CREATE TABLE discord_cursors
(
    name       TEXT PRIMARY KEY,
    position   BIGINT      NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
