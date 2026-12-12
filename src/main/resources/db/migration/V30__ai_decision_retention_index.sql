-- Support fast periodic cleanup of old AI decision records by decided_at.
CREATE INDEX IF NOT EXISTS ai_decision_decided_at_ix ON ai_decision(decided_at);
