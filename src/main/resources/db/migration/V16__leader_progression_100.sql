-- Recalculate existing leaders once, applying only the newly earned growth.
UPDATE player_state p SET state=jsonb_set(p.state,'{leaders}',(
    SELECT COALESCE(jsonb_agg(l || jsonb_build_object(
        'level', new_level,
        'attack', (l->>'attack')::int + floor(COALESCE((l->>'attackGrowth')::numeric,0)*(new_level-1)) - floor(COALESCE((l->>'attackGrowth')::numeric,0)*(COALESCE((l->>'level')::int,1)-1)),
        'speed', (l->>'speed')::int + floor(COALESCE((l->>'speedGrowth')::numeric,0)*(new_level-1)) - floor(COALESCE((l->>'speedGrowth')::numeric,0)*(COALESCE((l->>'level')::int,1)-1)),
        'leadership', (l->>'leadership')::int + floor(COALESCE((l->>'leadershipGrowth')::numeric,0)*(new_level-1)) - floor(COALESCE((l->>'leadershipGrowth')::numeric,0)*(COALESCE((l->>'level')::int,1)-1))
    ) ORDER BY ord),'[]'::jsonb)
    FROM jsonb_array_elements(p.state->'leaders') WITH ORDINALITY AS leaders(l,ord)
    CROSS JOIN LATERAL (SELECT 1+count(*)::int AS new_level FROM generate_series(1,60) n
        WHERE COALESCE((l->>'kills')::numeric,0)>=100*(power(2::numeric,n)-1)) levels
));
