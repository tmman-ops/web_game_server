CREATE INDEX IF NOT EXISTS army_moving_ix ON army(id) WHERE state->>'arrivesAt' IS NOT NULL;
CREATE INDEX IF NOT EXISTS ai_decision_running_ix ON ai_decision(id) WHERE status = 'RUNNING';
CREATE INDEX IF NOT EXISTS battle_running_next_action_ix ON battle(next_action_at, id) WHERE status = 'RUNNING';
CREATE INDEX IF NOT EXISTS ai_bot_next_alliance_ix ON ai_bot(next_alliance_at, ordinal);
CREATE INDEX IF NOT EXISTS alliance_next_plan_ix ON alliance(next_plan_at, id);
