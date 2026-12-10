-- WorldService applies the additive expansion once, under its world-seeding lock.
ALTER TABLE world_meta ADD COLUMN map_revision INT NOT NULL DEFAULT 1;
