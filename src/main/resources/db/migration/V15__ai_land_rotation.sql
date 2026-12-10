ALTER TABLE ai_bot ADD COLUMN next_land_index INTEGER NOT NULL DEFAULT 0 CHECK (next_land_index >= 0);
