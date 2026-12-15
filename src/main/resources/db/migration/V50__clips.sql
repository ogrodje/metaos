-- Clipper (Clips.kt, ClipRender.kt): short clips of an episode's video, vertical and square, made from a range of it by
-- its transcript's words, which the clipper worker renders (task queue clipper). Two tables and a new kind of an
-- episode's file, each table with its audit trigger, so it's in the history and the live updates.

-- A video's cameras, once per file (CameraAnalysisWorkflow): its angles, by their share of the video, and each angle's
-- seats, where a face usually is, matched to the transcript's speakers; a seat a person set (manual) stays when it's
-- analysed again. One row a file, analysed again in place: QUEUED (waiting for a turn at the clipper), ANALYSING, then
-- DONE, FAILED, with why, or CANCELLED. The file is linked by ID, as transcriptions' are: it may be removed.
CREATE TABLE clip_analyses
(
    id            UUID PRIMARY KEY,
    episode_id    UUID        NOT NULL REFERENCES episodes (id),
    media_id      UUID        NOT NULL UNIQUE,
    media_name    TEXT        NOT NULL, -- the file's name, e.g. S05E08.mp4
    transcript_id UUID,                 -- the transcript whose speakers it matched seats to
    status        TEXT        NOT NULL CHECK (status IN ('QUEUED', 'ANALYSING', 'DONE', 'FAILED', 'CANCELLED')),
    width         INT,                  -- the video's, as the clipper saw it
    height        INT,
    -- [{"id": "A1", "share": 0.6, "signature": [...], "seats": [{"id": 1, "x": 0.1, "y": 0.2, "w": 0.1, "h": 0.2,
    -- "speaker": "1", "confidence": 0.9, "personId": null, "manual": false}]}], the clipper's CameraAngles
    angles        JSONB       NOT NULL DEFAULT '[]',
    sheet_path    TEXT,                 -- the contact sheet, in the private bucket
    error         TEXT,                 -- why it failed
    workflow_id   TEXT        NOT NULL, -- Temporal's, clip-cameras-<media ID>
    requester_id  TEXT,                 -- Keycloak user ID (sub) of who asked for it, or for the render that did
    requester     TEXT,                 -- their username at the time
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    queued_at     TIMESTAMPTZ NOT NULL DEFAULT now(), -- when it was last asked for
    started_at    TIMESTAMPTZ,          -- when the clipper started on it, the last time
    ended_at      TIMESTAMPTZ,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX clip_analyses_episode_id_idx ON clip_analyses (episode_id);

CREATE TRIGGER clip_analyses_set_updated_at
    BEFORE UPDATE
    ON clip_analyses
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- Into audit_log, and so into the live updates; the episode's history tells only who a person said sits where
-- (AuditLog.history), not how the analysis went
CREATE TRIGGER clip_analyses_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON clip_analyses
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();

-- Clips, from a suggestion (none yet: an agent's, later) to its finals: a range of one of the episode's videos, cut by
-- its transcript's words, in a style and formats (spec, as Clips.kt's ClipSpecData), rendered by its workflow
-- (ClipRenderWorkflow): as previews (half size, under 10 MB, in the private bucket under clips/<ID>/<render ID>/), or
-- as finals, which are the episode's files (episode_media, kind CLIP), one a format. DRAFT until it's rendered,
-- QUEUED (waiting for the cameras or a turn), RENDERING (with how far, by tens), then READY, FAILED, with why, or
-- CANCELLED, keeping the previews it had. Soft-deleted, as comments are; its finals stay the episode's files.
CREATE TABLE clips
(
    id            UUID PRIMARY KEY,
    episode_id    UUID        NOT NULL REFERENCES episodes (id),
    media_id      UUID        NOT NULL, -- the video it's of; not a reference, as it may be removed
    media_name    TEXT        NOT NULL, -- its name, e.g. S05E08.mp4
    transcript_id UUID,                 -- the transcript it's cut by
    title         TEXT        NOT NULL CHECK (btrim(title) <> ''),
    spec          JSONB       NOT NULL,
    status        TEXT        NOT NULL CHECK (status IN ('SUGGESTED', 'DRAFT', 'QUEUED', 'RENDERING', 'READY', 'FAILED', 'CANCELLED')),
    quality       TEXT CHECK (quality IN ('PREVIEW', 'FINAL')), -- what's rendering, or was rendered last
    formats       TEXT[]      NOT NULL DEFAULT '{}', -- which of its formats that is
    percent       INT,                  -- how far a render is, by tens
    error         TEXT,                 -- why its render failed
    render_id     UUID,                 -- its latest render's, under which its previews are kept
    duration      DOUBLE PRECISION,     -- seconds, once rendered
    -- [{"format": "VERTICAL", "renderId": "...", "width": 540, "height": 960, "size": 4200000, "path": "clips/...",
    -- "gridPath": "...", "coverPath": "..."}], the latest preview of each format
    previews      JSONB       NOT NULL DEFAULT '[]',
    -- [{"format": "VERTICAL", "kind": "face", "severity": "ISSUE", "at": 12.5, "message": "..."}], each format's latest
    checks        JSONB       NOT NULL DEFAULT '[]',
    suggestion    JSONB,                -- why an agent picked it, its score and the run it came from (none yet)
    creator_id    TEXT        NOT NULL, -- Keycloak user ID (sub) of who made it
    creator       TEXT,                 -- their username at the time
    requester_id  TEXT,                 -- who asked for its latest render
    requester     TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    queued_at     TIMESTAMPTZ,          -- when its latest render was asked for, in its workflow clip-render-<clip ID>
    rendered_at   TIMESTAMPTZ,          -- when its latest render ended
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at    TIMESTAMPTZ
);

CREATE INDEX clips_episode_id_idx ON clips (episode_id, created_at) WHERE deleted_at IS NULL;
CREATE INDEX clips_created_at_idx ON clips (created_at) WHERE deleted_at IS NULL;
CREATE INDEX clips_media_id_idx ON clips (media_id);

CREATE TRIGGER clips_set_updated_at
    BEFORE UPDATE
    ON clips
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- Into audit_log, and so into the live updates, as renders go; the history tells what people did (a clip made,
-- changed, its finals rendered, removed), not a render's progress (AuditLog.history)
CREATE TRIGGER clips_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON clips
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();

-- A clip's finals are the episode's files, of kind CLIP, one a format, each knowing its clip. Removing one leaves the
-- clip, its other finals and its previews; rendering the finals again replaces them.
ALTER TABLE episode_media
    DROP CONSTRAINT episode_media_kind_check,
    ADD CONSTRAINT episode_media_kind_check CHECK (kind IN ('FULL_VIDEO', 'FULL_AUDIO', 'BONUS_VIDEO', 'BONUS_AUDIO', 'CLIP')),
    ADD COLUMN clip_id     UUID REFERENCES clips (id),
    ADD COLUMN clip_format TEXT CHECK (clip_format IN ('VERTICAL', 'SQUARE')),
    ADD CONSTRAINT episode_media_clip_check CHECK ((kind = 'CLIP') = (clip_id IS NOT NULL) AND (clip_id IS NULL) = (clip_format IS NULL));

CREATE UNIQUE INDEX episode_media_clip_format_idx ON episode_media (clip_id, clip_format) WHERE clip_id IS NOT NULL;
