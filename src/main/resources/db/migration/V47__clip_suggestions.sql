-- Finding moments (ClipSuggestions.kt): each time an agent is asked to read one of an episode's videos' transcript and
-- suggest moments to clip, from when it's asked for till it's done, failed or cancelled, as its workflow goes: waiting
-- for its turn (QUEUED), getting the episode's video and transcript first where it has neither (PREPARING, a workflow of
-- its own, ClipSourceWorkflow), the agent reading it (RUNNING), then DONE, with how many moments it kept (found), as
-- clips with their suggestion (clips.suggestion), FAILED, with why, or CANCELLED. Temporal runs it; this is how far it
-- is, for MetaOS's pages and tools, which see it change as it happens (live updates, through the audit trigger).
CREATE TABLE clip_suggestion_runs
(
    id            UUID PRIMARY KEY,
    episode_id    UUID        NOT NULL REFERENCES episodes (id),
    media_id      UUID,                 -- the video it reads, once it's known: none while the episode has no video yet
    media_name    TEXT,
    transcript_id UUID,                 -- the transcript the agent reads, and the moments are cut by
    status        TEXT        NOT NULL CHECK (status IN ('QUEUED', 'PREPARING', 'RUNNING', 'DONE', 'FAILED', 'CANCELLED')),
    count         INT         NOT NULL CHECK (count BETWEEN 1 AND 10), -- how many moments to keep
    notes         TEXT,                 -- what the person asked the agent to look for, in their words
    model         TEXT,                 -- the model that read it, as OpenRouter names it
    found         INT,                  -- how many moments it kept, once it's done
    error         TEXT,                 -- why it failed
    workflow_id   TEXT        NOT NULL, -- Temporal's, clip-suggest-<media ID>, or clip-suggest-<episode ID> without one
    requester_id  TEXT,                 -- Keycloak user ID (sub) of who asked for it
    requester     TEXT,                 -- their username at the time
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at    TIMESTAMPTZ,          -- when the agent started reading
    finished_at   TIMESTAMPTZ,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX clip_suggestion_runs_episode_id_idx ON clip_suggestion_runs (episode_id, created_at);
CREATE INDEX clip_suggestion_runs_created_at_idx ON clip_suggestion_runs (created_at);
-- A video is read once at a time, as its workflow's ID says too; an episode without one, once at a time
CREATE UNIQUE INDEX clip_suggestion_runs_on_idx ON clip_suggestion_runs ((coalesce(media_id, episode_id)))
    WHERE status IN ('QUEUED', 'PREPARING', 'RUNNING');

CREATE TRIGGER clip_suggestion_runs_set_updated_at
    BEFORE UPDATE
    ON clip_suggestion_runs
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- Into audit_log, and so into the live updates; the history tells a run once it's done ("Found 5 moments in ...")
CREATE TRIGGER clip_suggestion_runs_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON clip_suggestion_runs
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();

-- A clip's suggestion is {"runId", "rank" (1 the best), "reason", "score" (0-100)}, null for one a person made. One a
-- person took (accept_clip) is a draft like any other then, which keeps its suggestion, to say where it came from; one
-- they dismissed is removed (deleted_at), and the next run leaves its moment be
ALTER TABLE clips
    ADD COLUMN accepted_at TIMESTAMPTZ;
