-- Keep player-led alliance names and all memberships unchanged.
UPDATE alliance a SET name=c.name_zh || '·' || left(a.name,47-length(c.name_zh))
FROM country c, game_user u
WHERE a.country_id=c.id AND a.leader_id=u.id AND u.is_bot
  AND a.name NOT LIKE c.name_zh || '·%';

-- Existing running battles keep their progress; subsequent calculated turns use double HP.
UPDATE battle SET checkpoint=jsonb_set(checkpoint,'{state,settings,tierHp}',
    (SELECT jsonb_agg((value::numeric)*2 ORDER BY ord)
     FROM jsonb_array_elements_text(checkpoint#>'{state,settings,tierHp}') WITH ORDINALITY AS hp(value,ord)))
WHERE status='RUNNING' AND checkpoint#>'{state,settings,tierHp}' IS NOT NULL;
