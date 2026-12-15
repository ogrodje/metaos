-- Fetching an episode's full video into MetaOS's bucket (MediaImports.kt), from where it already is: a file in its own
-- or its session's Dropbox or Koofr folders, or its post on Patreon (VideoSources.kt), for those that have only their
-- audio in MetaOS, e.g. to make clips of. Each time it's asked for, from when till it's done, failed or cancelled, as its
-- workflow goes: waiting for its turn (QUEUED), sending the file to the bucket in chunks (FETCHING, with how much is
-- there, by tens), ffprobe reading it (PROBING), then DONE, with the file it made, FAILED, with why, or CANCELLED. Temporal
-- runs it; this is how far it is, for MetaOS's pages and tools, which see it change (live updates, the audit trigger).
CREATE TABLE media_imports
(
    id           UUID PRIMARY KEY,
    episode_id   UUID        NOT NULL REFERENCES episodes (id),
    source_kind  TEXT        NOT NULL CHECK (source_kind IN ('DROPBOX', 'KOOFR', 'PATREON')),
    source_name  TEXT        NOT NULL, -- the file's name, e.g. S05E09.mp4
    source_ref   TEXT        NOT NULL, -- which file, as VideoSources has it: dropbox:<place>:<id>, koofr:<place>:<path>, patreon:<post>
    source_where TEXT,                 -- its folder, by its place's name, or the post's URL
    replace      BOOLEAN     NOT NULL DEFAULT false,
    status       TEXT        NOT NULL CHECK (status IN ('QUEUED', 'FETCHING', 'PROBING', 'DONE', 'FAILED', 'CANCELLED')),
    size         BIGINT,               -- how big the file is, once it's known
    bytes        BIGINT,               -- how much of it is in the bucket
    percent      INT,                  -- the same, by tens
    error        TEXT,                 -- why it failed
    media_id     UUID,                 -- the file it made; not a reference, as it may be removed
    workflow_id  TEXT        NOT NULL, -- Temporal's, import-video-<episode ID>
    requester_id TEXT,                 -- Keycloak user ID (sub) of who asked for it
    requester    TEXT,                 -- their username at the time
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at   TIMESTAMPTZ,          -- when its turn came
    finished_at  TIMESTAMPTZ,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX media_imports_episode_id_idx ON media_imports (episode_id, created_at);
CREATE INDEX media_imports_created_at_idx ON media_imports (created_at);
-- An episode's video is fetched once at a time, as its workflow's ID says too
CREATE UNIQUE INDEX media_imports_on_idx ON media_imports (episode_id) WHERE status IN ('QUEUED', 'FETCHING', 'PROBING');

CREATE TRIGGER media_imports_set_updated_at
    BEFORE UPDATE
    ON media_imports
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- Into audit_log, and so into the front-end's live updates (V22__change_notifications.sql); an episode's history
-- leaves them out, as its files say what was fetched (episode_media's fetched_from)
CREATE TRIGGER media_imports_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON media_imports
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();

-- Where a file was fetched from, when MetaOS fetched it rather than someone uploading it, so its history says so
ALTER TABLE episode_media
    ADD COLUMN fetched_from TEXT CHECK (fetched_from IN ('DROPBOX', 'KOOFR', 'PATREON'));
