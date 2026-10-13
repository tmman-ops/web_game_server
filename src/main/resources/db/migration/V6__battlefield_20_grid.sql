-- Scale persisted 25×25 deployment coordinates into the new 20×20 grid.
-- This preserves all armies and neutral garrisons instead of resetting player data.

UPDATE army
SET state = jsonb_set(
        jsonb_set(state, '{x}', to_jsonb(round((state->>'x')::numeric * 19 / 24)::int)),
        '{y}', to_jsonb(round((state->>'y')::numeric * 19 / 24)::int))
WHERE state ? 'x' AND state ? 'y';

UPDATE army
SET state = jsonb_set(
        jsonb_set(state, '{targetX}', to_jsonb(round((state->>'targetX')::numeric * 19 / 24)::int)),
        '{targetY}', to_jsonb(round((state->>'targetY')::numeric * 19 / 24)::int))
WHERE state->>'targetX' IS NOT NULL AND state->>'targetY' IS NOT NULL;

UPDATE city_garrison g
SET armies = scaled.value
FROM (
    SELECT city_id,
           jsonb_agg(
               jsonb_set(
                   jsonb_set(a, '{x}', to_jsonb(round((a->>'x')::numeric * 19 / 24)::int)),
                   '{y}', to_jsonb(round((a->>'y')::numeric * 19 / 24)::int))
               ORDER BY ord
           ) AS value
    FROM city_garrison,
         jsonb_array_elements(armies) WITH ORDINALITY AS items(a, ord)
    GROUP BY city_id
) scaled
WHERE scaled.city_id = g.city_id;
