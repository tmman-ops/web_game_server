-- Live balance administration and timed jobs. Additive only: no existing data is removed or
-- rewritten here. Existing player_state JSONB stays valid (a missing "jobs" array means none);
-- a stored balance without "rules" is upgraded by the application at startup after every
-- player has been settled with the legacy single production rate.

-- Admin flag; nobody is an admin by default. Promote explicitly with SQL:
--   UPDATE game_user SET is_admin = TRUE WHERE lower(username) = lower('<name>');
ALTER TABLE game_user ADD COLUMN is_admin BOOLEAN NOT NULL DEFAULT FALSE;

-- Optimistic-concurrency revision of the effective balance, who/what published it, and the
-- canonical SHA-256 of the last GAME_BALANCE_PATH file applied (so an unchanged file never
-- overrides admin-published values on restart).
ALTER TABLE balance_state ADD COLUMN revision BIGINT NOT NULL DEFAULT 1 CHECK (revision >= 1);
ALTER TABLE balance_state ADD COLUMN updated_by BIGINT REFERENCES game_user (id);
ALTER TABLE balance_state ADD COLUMN source_file_sha256 VARCHAR(64);

-- Append-only audit of every balance publication.
CREATE TABLE balance_audit (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    old_revision BIGINT,
    new_revision BIGINT      NOT NULL,
    old_balance  JSONB,
    new_balance  JSONB       NOT NULL,
    editor_id    BIGINT REFERENCES game_user (id),
    source       VARCHAR(16) NOT NULL CHECK (source IN ('SEED', 'UPGRADE', 'FILE', 'ADMIN')),
    published_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX balance_audit_published_ix ON balance_audit (published_at);
