-- Blogs (OG-143, Posts.kt): writers' posts at ogrodje.si/people/<handle>/<slug>, in Markdown, kept as drafts until
-- they're published, and voted on by members as ideas are.

-- A person's handle, their address at /people/<handle> (their ID's leads there), and whether they write: staff turn it
-- on for a member (staff write anyway). Lower case, 3 to 30 letters, digits and dashes, not starting or ending with a
-- dash. Everyone has one, made from their name (handle_for, below), which they and staff may change.
ALTER TABLE people
    ADD COLUMN handle TEXT,
    ADD COLUMN writer BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT people_handle_format CHECK (handle ~ '^[a-z0-9][a-z0-9-]{1,28}[a-z0-9]$');

CREATE UNIQUE INDEX people_handle ON people (handle) WHERE deleted_at IS NULL;

-- Handles someone had, so their old addresses lead to them, and nobody else takes them. Without an audit trigger:
-- people's has the change.
CREATE TABLE person_handles
(
    handle     TEXT PRIMARY KEY,
    person_id  UUID        NOT NULL REFERENCES people (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- A handle for someone from their name: lower case, without diacritics (č as c), its words between dashes, at most 26
-- long (addressOf in Posts.kt), the first that's free: ana-novak, else ana-novak-2, ... Free is nobody else's, now or
-- before, a deleted person's too (so restoring them takes theirs back), nor one of the site's own words
-- (RESERVED_HANDLES in Posts.kt, which PostsTest holds this to). Handles.suggest asks it, so there's one way to make one.
CREATE FUNCTION handle_for(name TEXT, person UUID) RETURNS TEXT
    LANGUAGE plpgsql AS
$$
DECLARE
    plain     TEXT := regexp_replace(normalize(replace(replace(replace(name, 'đ', 'd'), 'Đ', 'D'), 'ß', 'ss'), NFD),
                                     '[\u0300-\u036f]', '', 'g');
    base      TEXT := btrim(left(btrim(regexp_replace(lower(plain), '[^a-z0-9]+', '-', 'g'), '-'), 26), '-');
    candidate TEXT;
    n         INT  := 1;
BEGIN
    IF length(base) < 3 THEN
        base := btrim(base || '-oseba', '-');
    END IF;
    LOOP
        candidate := CASE WHEN n = 1 THEN base ELSE base || '-' || n END;
        EXIT WHEN candidate NOT IN ('about', 'admin', 'administrator', 'api', 'auth', 'blog', 'blogs', 'dev', 'edit', 'en',
                                    'feed', 'help', 'iva', 'login', 'logout', 'me', 'metaos', 'new', 'null', 'ogrodje',
                                    'official', 'post', 'posts', 'root', 'rss', 'settings', 'staff', 'support',
                                    'system', 'team', 'undefined', 'user', 'users', 'write', 'www')
            AND NOT EXISTS (SELECT 1 FROM people WHERE handle = candidate AND id IS DISTINCT FROM person)
            AND NOT EXISTS (SELECT 1 FROM person_handles WHERE handle = candidate AND person_id IS DISTINCT FROM person);
        n := n + 1;
    END LOOP;
    RETURN candidate;
END
$$;

-- Someone new gets theirs as they're added, however they are (MetaOS, a seed, psql); Hibernate reads it back
-- (Person.handle)
CREATE FUNCTION people_handle_from_name() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    NEW.handle := handle_for(NEW.name, NEW.id);
    RETURN NEW;
END
$$;

CREATE TRIGGER people_handle_from_name
    BEFORE INSERT
    ON people
    FOR EACH ROW
    WHEN (NEW.handle IS NULL)
EXECUTE FUNCTION people_handle_from_name();

-- Those there already get theirs, one at a time, so each sees those given before it: the living first, then the
-- earliest added. Not in the audit log, as nobody changed them: it would tell everyone as changed, on their histories
-- and the home page.
ALTER TABLE people DISABLE TRIGGER USER;
DO
$$
    DECLARE
        person RECORD;
    BEGIN
        FOR person IN SELECT id, name FROM people WHERE handle IS NULL ORDER BY deleted_at IS NOT NULL, created_at, id
            LOOP
                UPDATE people SET handle = handle_for(person.name, person.id) WHERE id = person.id;
            END LOOP;
    END
$$;
ALTER TABLE people ENABLE TRIGGER USER;

ALTER TABLE people ALTER COLUMN handle SET NOT NULL;

-- A post, as it's published: its title, summary and body are null until it's first published, when its draft's are
-- copied here; so the audit log has each version that was published, and none of the saves in between. Its slug, its
-- address under its author's, is set then too.
CREATE TABLE posts
(
    id                 UUID PRIMARY KEY,
    person_id          UUID        NOT NULL REFERENCES people (id),
    slug               TEXT CHECK (slug ~ '^[a-z0-9][a-z0-9-]{0,78}[a-z0-9]$|^[a-z0-9]$'),
    title              TEXT,
    summary            TEXT,
    body               TEXT,
    cover_image_id     UUID REFERENCES images (id),
    language           TEXT        NOT NULL DEFAULT 'sl' CHECK (language IN ('sl', 'en')),
    -- Live while it's set: null before it's published, and once its author unpublishes it
    published_at       TIMESTAMPTZ,
    first_published_at TIMESTAMPTZ,
    -- When what's published last changed, once it was published
    edited_at          TIMESTAMPTZ,
    -- Its author archives one that's no longer current: still at its address, said to be archived, listed apart, out
    -- of the feed, its votes as they were; unpublishing it takes it out of the archive too
    archived_at        TIMESTAMPTZ,
    -- Staff hide one, saying why, which its author sees; hidden, it's nobody else's
    hidden_at          TIMESTAMPTZ,
    hidden_reason      TEXT,
    hidden_by          TEXT,
    -- Keycloak user ID (sub) of whoever started it
    created_by         TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at         TIMESTAMPTZ
);

CREATE UNIQUE INDEX posts_slug ON posts (person_id, slug) WHERE deleted_at IS NULL AND slug IS NOT NULL;
CREATE INDEX posts_published ON posts (published_at DESC) WHERE deleted_at IS NULL AND published_at IS NOT NULL;
CREATE INDEX posts_person ON posts (person_id) WHERE deleted_at IS NULL;

CREATE TRIGGER posts_set_updated_at
    BEFORE UPDATE
    ON posts
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

-- Into audit_log, and so into the history and the front-end's live updates (V22__change_notifications.sql)
CREATE TRIGGER posts_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON posts
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();

-- Slugs a post had, so their addresses lead to it
CREATE TABLE post_slugs
(
    person_id  UUID        NOT NULL REFERENCES people (id),
    slug       TEXT        NOT NULL,
    post_id    UUID        NOT NULL REFERENCES posts (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (person_id, slug)
);

-- What its author is writing, saved as they write: there while there's something not published yet. Without an audit
-- trigger, as a draft is saved every few seconds; the post's row has each version that was published. Its version goes
-- up with each save, so a save from a page that didn't have the latest is refused rather than undo it.
CREATE TABLE post_drafts
(
    post_id        UUID PRIMARY KEY REFERENCES posts (id),
    title          TEXT        NOT NULL DEFAULT '',
    summary        TEXT,
    body           TEXT        NOT NULL DEFAULT '',
    cover_image_id UUID REFERENCES images (id),
    language       TEXT        NOT NULL DEFAULT 'sl' CHECK (language IN ('sl', 'en')),
    version        INT         NOT NULL DEFAULT 1,
    saved_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Members' votes on published posts, up or down, one per user and post, as on ideas (V44__idea_votes.sql)
CREATE TABLE post_votes
(
    id         UUID PRIMARY KEY,
    post_id    UUID        NOT NULL REFERENCES posts (id),
    voter_id   TEXT        NOT NULL, -- Keycloak user ID (sub)
    voter      TEXT,                 -- username at the time
    value      SMALLINT    NOT NULL CHECK (value IN (-1, 1)),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT post_votes_one_each UNIQUE (post_id, voter_id)
);

CREATE TRIGGER post_votes_set_updated_at
    BEFORE UPDATE
    ON post_votes
    FOR EACH ROW
EXECUTE FUNCTION set_updated_at();

CREATE TRIGGER post_votes_audit
    AFTER INSERT OR UPDATE OR DELETE
    ON post_votes
    FOR EACH ROW
EXECUTE FUNCTION audit_row_change();
