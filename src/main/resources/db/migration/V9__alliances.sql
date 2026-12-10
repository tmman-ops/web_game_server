CREATE TABLE alliance (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name VARCHAR(48) NOT NULL,
    country_id VARCHAR(32) NOT NULL REFERENCES country(id),
    leader_id BIGINT NOT NULL REFERENCES game_user(id),
    kills BIGINT NOT NULL DEFAULT 0,
    next_plan_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE alliance_member (
    user_id BIGINT PRIMARY KEY REFERENCES game_user(id) ON DELETE CASCADE,
    alliance_id BIGINT NOT NULL REFERENCES alliance(id) ON DELETE CASCADE
);
CREATE INDEX alliance_member_group ON alliance_member(alliance_id);
CREATE TABLE alliance_order (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    alliance_id BIGINT NOT NULL REFERENCES alliance(id) ON DELETE CASCADE,
    kind VARCHAR(16) NOT NULL CHECK(kind IN ('ASSEMBLE','ATTACK','DEFEND')),
    city_id VARCHAR(16) NOT NULL REFERENCES city(id),
    arrive_at TIMESTAMPTZ NOT NULL,
    priority INT NOT NULL CHECK(priority BETWEEN 1 AND 5),
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    reason VARCHAR(300) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    next_review_at TIMESTAMPTZ NOT NULL
);
CREATE UNIQUE INDEX alliance_one_active_order ON alliance_order(alliance_id) WHERE status='ACTIVE';
CREATE TABLE alliance_response (
    order_id BIGINT NOT NULL REFERENCES alliance_order(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES game_user(id) ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(300) NOT NULL,
    committed INT NOT NULL,
    available INT NOT NULL,
    score DOUBLE PRECISION NOT NULL,
    PRIMARY KEY(order_id,user_id)
);
CREATE TABLE alliance_assignment (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES alliance_order(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES game_user(id) ON DELETE CASCADE,
    army_id UUID NOT NULL,
    route JSONB NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PLANNED',
    reason VARCHAR(300) NOT NULL DEFAULT '',
    UNIQUE(order_id,army_id)
);
