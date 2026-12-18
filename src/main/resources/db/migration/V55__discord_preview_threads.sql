-- The events digest's daily sample as Iva (DiscordEventsPreview.kt): a thread for each organiser opted in, in the test
-- channel, used again every day and week, and the week whose programme is in it: its messages there, in order (their
-- IDs, comma-separated), which a change to that week's programme edits, and their content's hash, so an unchanged one
-- isn't touched, null while they're being written. Its own bookkeeping, as Iva's discord_threads: no audit trigger, as
-- nobody changes it. A thread made from a message has the message's ID (starter_id).
CREATE TABLE discord_preview_threads
(
    channel_id         TEXT NOT NULL,
    organisation_id    UUID NOT NULL,
    starter_id         TEXT NOT NULL,
    programme_week     DATE,
    programme_messages TEXT NOT NULL DEFAULT '',
    programme_hash     TEXT,
    PRIMARY KEY (channel_id, organisation_id)
);
