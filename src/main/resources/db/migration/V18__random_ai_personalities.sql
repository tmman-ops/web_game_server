-- Roll independently for each player, once. Future inserts use the same rule.
ALTER TABLE ai_bot ALTER COLUMN personality SET DEFAULT
    (ARRAY['BALANCED','VANGUARD','GUARDIAN','BUILDER','MERCHANT','EXPANDER','LOYALIST','TACTICIAN','RIDER','ARCHER'])[floor(random()*10)::integer+1];
UPDATE ai_bot SET personality=DEFAULT;
