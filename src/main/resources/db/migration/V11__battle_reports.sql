CREATE TABLE battle_report (
    battle_id BIGINT NOT NULL REFERENCES battle(id),
    user_id BIGINT NOT NULL REFERENCES game_user(id) ON DELETE CASCADE,
    city_id VARCHAR(16) NOT NULL REFERENCES city(id),
    created_at TIMESTAMPTZ NOT NULL,
    read_at TIMESTAMPTZ,
    report JSONB NOT NULL,
    PRIMARY KEY(battle_id,user_id)
);
CREATE INDEX battle_report_inbox ON battle_report(user_id,created_at DESC,battle_id DESC);
