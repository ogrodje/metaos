-- Per test-channel and organiser. A thread created from a message shares the message ID.
CREATE TABLE discord_preview_threads (
    channel_id text NOT NULL,
    organisation_id uuid NOT NULL,
    starter_id text NOT NULL,
    last_program_hash text,
    PRIMARY KEY (channel_id, organisation_id)
);
