DROP INDEX alliance_one_active_order;
ALTER TABLE alliance_order ADD COLUMN expires_at TIMESTAMPTZ;
UPDATE alliance_order SET expires_at=arrive_at+CASE WHEN kind='ATTACK' THEN interval '30 seconds' ELSE interval '1 hour' END;
ALTER TABLE alliance_order ALTER COLUMN expires_at SET NOT NULL;
