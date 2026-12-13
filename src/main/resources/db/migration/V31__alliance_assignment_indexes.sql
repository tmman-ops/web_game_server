CREATE INDEX IF NOT EXISTS alliance_order_active_ix ON alliance_order(alliance_id) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS alliance_assignment_army_ix ON alliance_assignment(army_id);
CREATE INDEX IF NOT EXISTS alliance_assignment_order_status_ix ON alliance_assignment(order_id, status);
