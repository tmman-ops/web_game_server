ALTER TABLE alliance ADD COLUMN last_plan_at TIMESTAMPTZ;
ALTER TABLE alliance ADD COLUMN last_plan_reason VARCHAR(300);
ALTER TABLE ai_bot ADD COLUMN next_alliance_at TIMESTAMPTZ NOT NULL DEFAULT now();
ALTER TABLE ai_bot ADD COLUMN last_alliance_reason VARCHAR(300);
-- Spread existing membership reviews across the first half hour after deployment.
UPDATE ai_bot SET next_alliance_at=now()+(ordinal % 30)*interval '1 minute';
