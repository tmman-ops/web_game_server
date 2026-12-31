CREATE TABLE country_relation (
    country_a  VARCHAR(32) NOT NULL REFERENCES country(id),
    country_b  VARCHAR(32) NOT NULL REFERENCES country(id),
    score      INT         NOT NULL DEFAULT 0 CHECK (score BETWEEN -100 AND 100),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (country_a, country_b),
    CHECK (country_a < country_b)
);

-- Reduce idle neutral 300% (square) city garrisons from 15,000 to 12,000
-- (10 normal armies of 1,000 + 1 elite command army of 2,000).
UPDATE city c SET neutral_soldiers = 12000
WHERE country_id IS NULL
  AND multiplier >= 3
  AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id = c.id AND b.status = 'RUNNING');

DELETE FROM city_garrison g USING city c
WHERE g.city_id = c.id
  AND c.country_id IS NULL
  AND c.multiplier >= 3
  AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id = c.id AND b.status = 'RUNNING');
