-- Corrections to what a transcript says (TranscriptEdits.kt): each time a stretch's text or speaker is changed, one row,
-- with what it was and what it became, and the stretch as it was, with its timed words, to put back. The provider's
-- text is kept besides, in the stretch itself (transcript_contents) once it's corrected, and its answer is in the
-- bucket as it was. The edits of one call (change_id) are made and undone together. The transcript isn't a reference:
-- one that's transcribed again is another transcript, and these stay, as what happened.
--
-- Into audit_log, and so into the episode's history, by whom and through which tool.
CREATE TABLE transcript_edits
(
    id            UUID PRIMARY KEY,
    change_id     UUID             NOT NULL, -- the call that made it
    transcript_id UUID             NOT NULL,
    episode_id    UUID             NOT NULL REFERENCES episodes (id),
    media_name    TEXT             NOT NULL, -- the transcript's file, e.g. S05E13.mp3
    segment       INT              NOT NULL, -- the stretch's place in the transcript, from 0
    segment_start DOUBLE PRECISION NOT NULL, -- where it starts, in seconds
    revision      INT              NOT NULL, -- the stretch's after this edit
    old_text      TEXT             NOT NULL,
    new_text      TEXT             NOT NULL,
    old_speaker   TEXT,                      -- the provider's label, e.g. 1
    new_speaker   TEXT,
    old_segment   JSONB            NOT NULL, -- the stretch as it was (TranscriptSegment), to put back
    editor_id     TEXT,                      -- Keycloak user ID (sub) of who made it
    editor        TEXT,                      -- their username at the time
    created_at    TIMESTAMPTZ      NOT NULL DEFAULT now(),
    undone_at     TIMESTAMPTZ,
    updated_at    TIMESTAMPTZ      NOT NULL DEFAULT now()
);

CREATE INDEX transcript_edits_transcript_id_idx ON transcript_edits (transcript_id, created_at);
CREATE INDEX transcript_edits_change_id_idx ON transcript_edits (change_id);
CREATE INDEX transcript_edits_episode_id_idx ON transcript_edits (episode_id);

CREATE TRIGGER transcript_edits_set_updated_at
    BEFORE UPDATE
    ON transcript_edits
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

CREATE TRIGGER transcript_edits_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON transcript_edits
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();
