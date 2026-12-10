-- One transaction / one Flyway application. Never change deployed formations, battle
-- checkpoints, historical losses, leadership, food, or training completion timestamps.
LOCK TABLE balance_state, player_state, army IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE old_balance JSONB; new_balance JSONB; old_revision BIGINT;
BEGIN
    SELECT balance,revision INTO old_balance,old_revision FROM balance_state WHERE id=1;
    IF old_balance IS NOT NULL THEN
        SELECT jsonb_set(old_balance,'{units}',jsonb_object_agg(unit.key,
            jsonb_set(unit.value,'{tiers}',(
                SELECT jsonb_agg((SELECT jsonb_object_agg(price.key,to_jsonb((price.value::text)::numeric/5))
                    FROM jsonb_each(tier.value) price) ORDER BY tier.ordinality)
                FROM jsonb_array_elements(unit.value->'tiers') WITH ORDINALITY tier(value,ordinality)
            )))) INTO new_balance FROM jsonb_each(old_balance->'units') unit;
        UPDATE balance_state SET balance=new_balance,revision=old_revision+1,updated_by=NULL,loaded_at=now() WHERE id=1;
        INSERT INTO balance_audit(old_revision,new_revision,old_balance,new_balance,source,published_at)
            VALUES(old_revision,old_revision+1,old_balance,new_balance,'UPGRADE',now());
    END IF;
END $$;

DO $$
DECLARE p RECORD; a RECORD; player_json JSONB; lands JSONB; land JSONB; stocks JSONB;
        slot JSONB; target_index INTEGER; stack_index INTEGER; bonus BIGINT;
BEGIN
    FOR p IN SELECT user_id,player_state.state FROM player_state ORDER BY user_id LOOP
        player_json:=p.state;
        SELECT coalesce(jsonb_agg(jsonb_set(l.value,'{soldiers}',(
            SELECT coalesce(jsonb_agg(jsonb_set(s.value,'{count}',to_jsonb((s.value->>'count')::bigint*5)) ORDER BY s.ordinality),'[]'::jsonb)
            FROM jsonb_array_elements(coalesce(l.value->'soldiers','[]'::jsonb)) WITH ORDINALITY s(value,ordinality)
        )) ORDER BY l.ordinality),'[]'::jsonb) INTO lands
        FROM jsonb_array_elements(coalesce(player_json->'lands','[]'::jsonb)) WITH ORDINALITY l(value,ordinality);

        FOR a IN SELECT army.city_id,army.state FROM army WHERE user_id=p.user_id ORDER BY id LOOP
            IF jsonb_array_length(lands)=0 THEN
                RAISE EXCEPTION 'Cannot compensate deployed army for player % without an owned land',p.user_id;
            END IF;
            -- Credit the army's city when the player owns land there, otherwise their first land.
            SELECT (l.ordinality-1)::integer INTO target_index FROM jsonb_array_elements(lands) WITH ORDINALITY l(value,ordinality)
                WHERE l.value->>'cityId'=a.city_id ORDER BY l.ordinality LIMIT 1;
            target_index:=coalesce(target_index,0);
            land:=lands->target_index; stocks:=land->'soldiers';
            FOR slot IN SELECT value FROM jsonb_array_elements(a.state->'slots') LOOP
                bonus:=(slot->>'count')::bigint*4;
                IF bonus=0 THEN CONTINUE; END IF;
                SELECT (s.ordinality-1)::integer INTO stack_index FROM jsonb_array_elements(stocks) WITH ORDINALITY s(value,ordinality)
                    WHERE s.value->>'type'=a.state->>'type' AND s.value->>'tier'=slot->>'tier' LIMIT 1;
                IF stack_index IS NULL THEN
                    stocks:=stocks||jsonb_build_array(jsonb_build_object('type',a.state->>'type','tier',(slot->>'tier')::integer,'count',bonus));
                ELSE
                    stocks:=jsonb_set(stocks,ARRAY[stack_index::text,'count'],to_jsonb((stocks->stack_index->>'count')::bigint+bonus));
                END IF;
            END LOOP;
            lands:=jsonb_set(lands,ARRAY[target_index::text],jsonb_set(land,'{soldiers}',stocks));
        END LOOP;
        player_json:=jsonb_set(player_json,'{lands}',lands);
        IF player_json ? 'jobs' THEN
            player_json:=jsonb_set(player_json,'{jobs}',(SELECT coalesce(jsonb_agg(
                CASE WHEN j.value->>'kind'='TRAIN' THEN jsonb_set(j.value,'{count}',to_jsonb((j.value->>'count')::bigint*5)) ELSE j.value END
                ORDER BY j.ordinality),'[]'::jsonb) FROM jsonb_array_elements(player_json->'jobs') WITH ORDINALITY j(value,ordinality)));
        END IF;
        UPDATE player_state SET state=player_json WHERE user_id=p.user_id;
    END LOOP;
END $$;
