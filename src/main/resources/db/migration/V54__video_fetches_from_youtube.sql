-- Fetching an episode's video waits for Google's export of the YouTube channel, where its video there isn't in one yet
-- (MediaImports.kt, EXPORTING): MetaOS asks Google for it, at most one a day, and goes on once it's read. Before its
-- turn, it holds nothing, but it's on, so an episode's video is still fetched once at a time. Patreon's videos are no
-- longer fetched (VideoSources.kt); fetches of them before stay as they were, PATREON.
ALTER TABLE media_imports
    DROP CONSTRAINT media_imports_status_check,
    ADD CONSTRAINT media_imports_status_check
        CHECK (status IN ('EXPORTING', 'QUEUED', 'FETCHING', 'PROBING', 'DONE', 'FAILED', 'CANCELLED'));

DROP INDEX media_imports_on_idx;
CREATE UNIQUE INDEX media_imports_on_idx ON media_imports (episode_id) WHERE status IN ('EXPORTING', 'QUEUED', 'FETCHING', 'PROBING');
