-- Rebuild only idle neutral garrisons using the new tier-specific formations on next visit.
-- Player armies, conquered cities, and battles already in progress are left untouched.
UPDATE city c SET neutral_soldiers = CASE WHEN multiplier >= 3 THEN 15000 WHEN multiplier >= 1.5 THEN 6000 ELSE 2000 END
WHERE country_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id=c.id AND b.status='RUNNING');

DELETE FROM city_garrison g USING city c
WHERE g.city_id=c.id AND c.country_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id=c.id AND b.status='RUNNING');
