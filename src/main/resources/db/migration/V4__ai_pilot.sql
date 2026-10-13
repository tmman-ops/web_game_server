-- Explicitly initialized, server-controlled AI pilot. No inference provider or paid worker exists.
ALTER TABLE game_user ADD COLUMN is_bot BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE ai_bot (
    user_id BIGINT PRIMARY KEY REFERENCES game_user(id) ON DELETE CASCADE,
    ordinal SMALLINT NOT NULL UNIQUE CHECK (ordinal BETWEEN 1 AND 10),
    next_decision_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE ai_decision (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bot_user_id BIGINT NOT NULL REFERENCES ai_bot(user_id) ON DELETE CASCADE,
    due_at TIMESTAMPTZ NOT NULL,
    decided_at TIMESTAMPTZ NOT NULL,
    snapshot JSONB NOT NULL,
    plan JSONB NOT NULL,
    status VARCHAR(24) NOT NULL CHECK (status IN ('DRY_RUN', 'EXECUTED')),
    UNIQUE (bot_user_id, due_at)
);
CREATE INDEX ai_bot_due_ix ON ai_bot(next_decision_at);
CREATE INDEX ai_decision_bot_ix ON ai_decision(bot_user_id, decided_at DESC);
