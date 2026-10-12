-- Stationed armies and their persisted movement deadlines; private resources remain in player_state.
CREATE TABLE army (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES game_user(id),
    leader_id VARCHAR(64) NOT NULL,
    city_id VARCHAR(16) NOT NULL REFERENCES city(id),
    state JSONB NOT NULL,
    UNIQUE (user_id, leader_id)
);
CREATE INDEX army_city_ix ON army(city_id);
CREATE INDEX army_user_ix ON army(user_id);

-- Generated once per neutral city, never shuffled on refresh or restart.
CREATE TABLE city_garrison (
    city_id VARCHAR(16) PRIMARY KEY REFERENCES city(id),
    armies JSONB NOT NULL
);
