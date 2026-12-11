CREATE TABLE season_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    revision BIGINT NOT NULL DEFAULT 1,
    circles INTEGER NOT NULL DEFAULT 104,
    triangles INTEGER NOT NULL DEFAULT 32,
    squares INTEGER NOT NULL DEFAULT 16,
    spacing INTEGER NOT NULL DEFAULT 60,
    duration_days INTEGER NOT NULL DEFAULT 30
);
INSERT INTO season_settings(id) VALUES(1);
CREATE TABLE season_archive (
    id TEXT PRIMARY KEY,
    ended_at TIMESTAMPTZ NOT NULL,
    rankings JSONB NOT NULL
);
CREATE TABLE archived_battle_report (
    season_id TEXT NOT NULL REFERENCES season_archive(id),
    battle_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL REFERENCES game_user(id),
    city_id TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    read_at TIMESTAMPTZ,
    report JSONB NOT NULL,
    PRIMARY KEY(battle_id,user_id)
);
CREATE TABLE season_enrollment (
    user_id BIGINT PRIMARY KEY REFERENCES game_user(id)
);
