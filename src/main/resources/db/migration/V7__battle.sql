CREATE TABLE battle (
    id BIGSERIAL PRIMARY KEY,
    city_id VARCHAR(16) NOT NULL REFERENCES city(id),
    status VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
    current_turn INT NOT NULL DEFAULT 0,
    events JSONB NOT NULL DEFAULT '[]',
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ended_at TIMESTAMPTZ
);
CREATE INDEX battle_city_status ON battle(city_id, status);
