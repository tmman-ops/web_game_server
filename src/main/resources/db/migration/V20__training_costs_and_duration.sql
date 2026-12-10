-- Existing jobs retain their paid prices, quantities and completion times.
LOCK TABLE balance_state IN ACCESS EXCLUSIVE MODE;
DO $$
DECLARE old_balance JSONB; new_balance JSONB; old_revision BIGINT;
BEGIN
    SELECT balance,revision INTO old_balance,old_revision FROM balance_state WHERE id=1;
    IF old_balance IS NOT NULL THEN
        SELECT jsonb_set(old_balance,'{units}',jsonb_object_agg(unit.key,
            jsonb_set(unit.value,'{tiers}',(
                SELECT jsonb_agg((SELECT jsonb_object_agg(price.key,to_jsonb((price.value::text)::numeric*3))
                    FROM jsonb_each(tier.value) price) ORDER BY tier.ordinality)
                FROM jsonb_array_elements(unit.value->'tiers') WITH ORDINALITY tier(value,ordinality)
            )))) INTO new_balance FROM jsonb_each(old_balance->'units') unit;
        -- Rule-less legacy balances are upgraded by BalanceService with complete defaults.
        IF old_balance ? 'rules' THEN
            new_balance := jsonb_set(new_balance,'{rules,trainingSecondsPerSoldier}',
                to_jsonb((old_balance#>>'{rules,trainingSecondsPerSoldier}')::bigint*5));
        END IF;
        UPDATE balance_state SET balance=new_balance,revision=old_revision+1,updated_by=NULL,loaded_at=now() WHERE id=1;
        INSERT INTO balance_audit(old_revision,new_revision,old_balance,new_balance,source,published_at)
            VALUES(old_revision,old_revision+1,old_balance,new_balance,'UPGRADE',now());
    END IF;
END $$;
