-- Artwork drafts (Artwork.kt): an episode's pictures drafted by an image model (Google's Nano Banana, through
-- OpenRouter) from its guests' photos, in the style of the latest released episodes' pictures, for the team to pick
-- from. A generation is each time some are asked for, from when it's asked for till it's done, failed or cancelled, as
-- its workflow (ArtworkWorkflow.kt) goes: waiting for a turn (QUEUED), drafting (GENERATING), then DONE, with how many
-- it made, FAILED, with why, or CANCELLED; as transcriptions are kept (V33). Its drafts are in MetaOS's private bucket,
-- as nobody outside the team is to see those not picked; one the team picks is set as the episode's picture as any
-- other (ImageUploads), and so published, and in the episode's history.
CREATE TABLE artwork_generations
(
    id           UUID PRIMARY KEY,
    episode_id   UUID        NOT NULL REFERENCES episodes (id),
    kinds        TEXT        NOT NULL, -- what it drafts, EpisodeImage's, comma-separated, e.g. WEB,THUMBNAIL,COVER
    variants     INT         NOT NULL CHECK (variants BETWEEN 1 AND 8), -- how many of each
    model        TEXT        NOT NULL, -- OpenRouter's, e.g. google/gemini-nano-banana-3
    note         TEXT,                 -- what else the model was told, as whoever asked wrote it
    status       TEXT        NOT NULL CHECK (status IN ('QUEUED', 'GENERATING', 'DONE', 'FAILED', 'CANCELLED')),
    total        INT         NOT NULL, -- how many drafts it makes: kinds × variants
    made         INT         NOT NULL DEFAULT 0,
    failed       INT         NOT NULL DEFAULT 0,
    cost         NUMERIC(10, 4),       -- what OpenRouter charged for them, in US dollars
    error        TEXT,                 -- why it, or the last draft that did, failed
    workflow_id  TEXT        NOT NULL, -- Temporal's, artwork-<episode ID>
    requester_id TEXT,                 -- Keycloak user ID (sub) of who asked for it
    requester    TEXT,                 -- their username at the time
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at   TIMESTAMPTZ,          -- when it had its turn
    finished_at  TIMESTAMPTZ,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX artwork_generations_episode_id_idx ON artwork_generations (episode_id, created_at);
CREATE INDEX artwork_generations_created_at_idx ON artwork_generations (created_at);
-- An episode's pictures are drafted once at a time, as its workflow's ID says too
CREATE UNIQUE INDEX artwork_generations_on_idx ON artwork_generations (episode_id)
    WHERE status IN ('QUEUED', 'GENERATING');

CREATE TRIGGER artwork_generations_set_updated_at
    BEFORE UPDATE
    ON artwork_generations
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- A draft: one picture, exactly the size of the episode's picture it's for, in the private bucket at path
CREATE TABLE artwork_drafts
(
    id            UUID PRIMARY KEY,
    generation_id UUID        NOT NULL REFERENCES artwork_generations (id),
    episode_id    UUID        NOT NULL REFERENCES episodes (id),
    kind          TEXT        NOT NULL CHECK (kind IN ('THUMBNAIL', 'THUMBNAIL_B', 'THUMBNAIL_C', 'WEB', 'COVER')),
    variant       INT         NOT NULL, -- 1, 2, ...: which of the generation's variants, whose pictures go together
    text          TEXT,                 -- the words on it, e.g. a thumbnail's title
    path          TEXT        NOT NULL,
    preview_path  TEXT        NOT NULL, -- a JPEG of it 640 px wide, beside it, for pages to show many at once
    content_type  TEXT        NOT NULL,
    width         INT         NOT NULL,
    height        INT         NOT NULL,
    size          BIGINT      NOT NULL,
    model         TEXT        NOT NULL,
    cost          NUMERIC(10, 4),
    prompt        TEXT        NOT NULL, -- what the model was asked
    used_as       TEXT,                 -- the episode's picture it was last set as, e.g. THUMBNAIL
    used_at       TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Once each, as an activity tried again finds the one it made
    UNIQUE (generation_id, kind, variant)
);

CREATE INDEX artwork_drafts_episode_id_idx ON artwork_drafts (episode_id, created_at);

CREATE TRIGGER artwork_drafts_set_updated_at
    BEFORE UPDATE
    ON artwork_drafts
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- Into audit_log, and so into the front-end's live updates (V22__change_notifications.sql); an episode's history
-- leaves them out (AuditLog.history), as it tells the picture once one is set
CREATE TRIGGER artwork_generations_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON artwork_generations
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();

CREATE TRIGGER artwork_drafts_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON artwork_drafts
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();
