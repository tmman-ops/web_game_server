-- Multi-action decisions use the existing JSON plan column so V4 single-action history remains readable.
ALTER TABLE ai_decision DROP CONSTRAINT ai_decision_status_check;
ALTER TABLE ai_decision ADD CONSTRAINT ai_decision_status_check
    CHECK (status IN ('DRY_RUN', 'RUNNING', 'EXECUTED', 'PARTIAL', 'FAILED'));
