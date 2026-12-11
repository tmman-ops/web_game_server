CREATE TABLE hero_catalog (
    id INTEGER PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 1,
    definition JSONB NOT NULL
);
CREATE TABLE admin_edit_audit (
    id BIGSERIAL PRIMARY KEY,
    actor BIGINT NOT NULL REFERENCES game_user(id),
    subject TEXT NOT NULL,
    before_value JSONB NOT NULL,
    after_value JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
