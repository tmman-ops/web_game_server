ALTER TABLE ai_bot DROP CONSTRAINT ai_bot_ordinal_check;
ALTER TABLE ai_bot ADD CONSTRAINT ai_bot_ordinal_check CHECK (ordinal BETWEEN 1 AND 32);
