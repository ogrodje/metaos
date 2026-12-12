-- Picture uploads as they're started (ImageUploads.kt, OG-127): by whom, so a member starts only so many an hour,
-- whichever pod they ask, and how big each said it was, which the file has to keep to when it's set. Bookkeeping, as
-- event_scrapes is, so without an audit trigger; kept two days, as the bucket deletes an upload nobody set after one.
CREATE TABLE image_uploads
(
    id         UUID PRIMARY KEY,
    user_id    TEXT,                 -- Keycloak user ID (sub)
    size       BIGINT      NOT NULL, -- in bytes, as declared
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX image_uploads_by_user ON image_uploads (user_id, created_at);
CREATE INDEX image_uploads_by_age ON image_uploads (created_at);
