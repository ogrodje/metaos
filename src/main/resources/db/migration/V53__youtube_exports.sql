-- Google's exports of the channel's videos (YouTubeExports.kt), through its Data Portability API: the original files of
-- Ogrodje's public and unlisted uploads, which YouTube's own API never hands out, as ZIP parts Google makes and signs
-- links to. MetaOS reads each part's central directory by range requests, never a part whole, and keeps where each
-- video file is in it and which of the channel's videos it is, so an episode's full video can be fetched from it
-- (VideoSources.kt, MediaImports.kt). The team asks for one, at most one a day, as Google allows.

-- Each export, from when it's asked for till it's read: STARTING (Google's being asked), PREPARING (Google's making it,
-- minutes to hours), INDEXING (MetaOS reading its parts, with how many it has), then READY, with how many video files
-- it has and how many are known to be the channel's videos, or FAILED, with why. Its links stop working some time
-- after it's made (expires_at, where they say so), or once a fetch finds them refused (expired_at); with them, it's as
-- good as gone. Never its links: those are in youtube_export_parts, which isn't in the audit log.
CREATE TABLE youtube_exports
(
    id             UUID PRIMARY KEY,
    status         TEXT        NOT NULL CHECK (status IN ('STARTING', 'PREPARING', 'INDEXING', 'READY', 'FAILED')),
    resources      TEXT[]      NOT NULL,  -- Google's resource groups, e.g. youtube.public_videos, youtube.unlisted_videos
    archive_job_id TEXT,                  -- Google's, once it started it
    access_type    TEXT,                  -- Google's: ACCESS_TYPE_ONE_TIME or ACCESS_TYPE_TIME_BASED
    parts          INT,                   -- how many files Google made of it
    parts_indexed  INT,                   -- how many of them MetaOS has read
    videos         INT,                   -- the video files in it
    matched        INT,                   -- those known to be one of the channel's videos
    error          TEXT,                  -- why it failed
    note           TEXT,                  -- what MetaOS couldn't read of it, e.g. a part that isn't a ZIP
    workflow_id    TEXT        NOT NULL,  -- Temporal's, youtube-export
    requester_id   TEXT,                  -- Keycloak user ID (sub) of who asked for it
    requester      TEXT,                  -- their username at the time
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    initiated_at   TIMESTAMPTZ,           -- when Google started it, from which the next may be asked for a day later
    exported_at    TIMESTAMPTZ,           -- Google's exportTime: the channel as it was then
    finished_at    TIMESTAMPTZ,
    expires_at     TIMESTAMPTZ,           -- when its links stop working, as they say
    expired_at     TIMESTAMPTZ,           -- when a fetch found them refused
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX youtube_exports_created_at_idx ON youtube_exports (created_at);
-- One at a time, as its workflow's ID says too
CREATE UNIQUE INDEX youtube_exports_on_idx ON youtube_exports ((true)) WHERE status IN ('STARTING', 'PREPARING', 'INDEXING');

CREATE TRIGGER youtube_exports_set_updated_at
    BEFORE UPDATE
    ON youtube_exports
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- Into audit_log, and so into the live updates, so pages see it go; no history tells it, as it's no episode's
CREATE TRIGGER youtube_exports_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON youtube_exports
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();

-- The files Google made of an export, each a ZIP
CREATE TABLE youtube_export_parts
(
    id        UUID PRIMARY KEY,
    export_id UUID   NOT NULL REFERENCES youtube_exports (id) ON DELETE CASCADE,
    part      INT    NOT NULL,            -- from 0, in the order Google lists them
    -- Google's signed link to the part: anyone with it gets every video in it, so it's only here, without an audit
    -- trigger, and never in an answer or a log
    url       TEXT   NOT NULL,
    size      BIGINT,                     -- bytes, once MetaOS has read it
    UNIQUE (export_id, part)
);

-- The video files in an export, as its parts' central directories list them: where each one's bytes are, how they're
-- kept (method: 0 stored, 8 deflated), and which of the channel's videos it is (video_id), how that's known
-- (matched_by: its ID in its name, its title, or the size or name YouTube has of its original upload), or why it isn't
-- (unmatched). Read again in whole for each export; without an audit trigger, as it's MetaOS's own index of Google's.
CREATE TABLE youtube_export_entries
(
    id              UUID PRIMARY KEY,
    export_id       UUID   NOT NULL REFERENCES youtube_exports (id) ON DELETE CASCADE,
    part            INT    NOT NULL,
    name            TEXT   NOT NULL,      -- its path in the part
    method          INT    NOT NULL,      -- ZIP's: 0 stored, 8 deflated
    crc             BIGINT NOT NULL,
    compressed_size BIGINT NOT NULL,
    size            BIGINT NOT NULL,
    data_offset     BIGINT NOT NULL,      -- where its bytes start in the part, past its local header
    video_id        TEXT,                 -- YouTube's, once matched
    matched_by      TEXT CHECK (matched_by IN ('ID', 'TITLE', 'FILE_SIZE', 'FILE_NAME')),
    unmatched       TEXT,                 -- why it couldn't be matched for sure
    title           TEXT                  -- the title the export's metadata or the channel gives it
);

CREATE INDEX youtube_export_entries_export_id_idx ON youtube_export_entries (export_id, video_id);

-- Fetching from an export is a source of an episode's video like the others (V52__media_imports.sql)
ALTER TABLE media_imports
    DROP CONSTRAINT media_imports_source_kind_check,
    ADD CONSTRAINT media_imports_source_kind_check CHECK (source_kind IN ('DROPBOX', 'KOOFR', 'YOUTUBE_EXPORT', 'PATREON'));

ALTER TABLE episode_media
    DROP CONSTRAINT episode_media_fetched_from_check,
    ADD CONSTRAINT episode_media_fetched_from_check CHECK (fetched_from IN ('DROPBOX', 'KOOFR', 'YOUTUBE_EXPORT', 'PATREON'));
