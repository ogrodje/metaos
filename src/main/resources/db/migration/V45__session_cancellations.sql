-- A recording session that won't happen is cancelled rather than deleted (Sessions.kt): it stays where it was, with its
-- episodes, docs, folders and discussion, known to be off, since when and why. Cancelling it cancels its episodes that
-- weren't recorded yet; reinstating it clears both columns and brings those episodes back as they were, from the audit
-- log. The table's audit trigger, sessions_audit, records both.
ALTER TABLE sessions
    ADD COLUMN cancelled_at  TIMESTAMPTZ,
    ADD COLUMN cancel_reason TEXT;
