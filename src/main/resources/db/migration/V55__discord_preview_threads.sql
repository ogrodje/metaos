-- The events digest's daily sample as Iva (DiscordEventsPreview.kt): a thread for each organiser opted in, in the test
-- channel, used again every day, and the programme it last posted there, so an unchanged one isn't posted again. Its own
-- bookkeeping, as Iva's discord_threads: no audit trigger, as nobody changes it. A thread made from a message has the
-- message's ID (starter_id).
CREATE TABLE discord_preview_threads
(
    channel_id        TEXT NOT NULL,
    organisation_id   UUID NOT NULL,
    starter_id        TEXT NOT NULL,
    last_program_hash TEXT,
    PRIMARY KEY (channel_id, organisation_id)
);
