ALTER TABLE city ADD COLUMN defense_donations BIGINT NOT NULL DEFAULT 0 CHECK (defense_donations BETWEEN 0 AND 200000);
ALTER TABLE city ADD COLUMN garrison_ready_at TIMESTAMPTZ;
ALTER TABLE alliance_order DROP CONSTRAINT alliance_order_kind_check;
ALTER TABLE alliance_order ADD CONSTRAINT alliance_order_kind_check CHECK (kind IN ('ASSEMBLE','ATTACK','DEFEND','DONATE'));
