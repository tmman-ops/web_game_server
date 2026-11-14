-- Preserve army data and history. Old workers had no recoverable checkpoints.
ALTER TABLE battle ADD COLUMN checkpoint JSONB;
ALTER TABLE battle ADD COLUMN next_action_at TIMESTAMPTZ;
UPDATE battle SET status = 'INTERRUPTED', ended_at = now() WHERE status = 'RUNNING';
CREATE UNIQUE INDEX battle_one_running_city ON battle(city_id) WHERE status = 'RUNNING';
