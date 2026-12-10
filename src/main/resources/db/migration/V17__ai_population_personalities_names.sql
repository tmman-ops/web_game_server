ALTER TABLE ai_bot DROP CONSTRAINT ai_bot_ordinal_check;
ALTER TABLE ai_bot ADD CONSTRAINT ai_bot_ordinal_check CHECK (ordinal BETWEEN 1 AND 1000);
ALTER TABLE ai_bot ADD COLUMN personality TEXT NOT NULL DEFAULT 'BALANCED'
    CHECK (personality IN ('BALANCED','VANGUARD','GUARDIAN','BUILDER','MERCHANT','EXPANDER','LOYALIST','TACTICIAN','RIDER','ARCHER'));
UPDATE ai_bot SET personality=(ARRAY['BALANCED','VANGUARD','GUARDIAN','BUILDER','MERCHANT','EXPANDER','LOYALIST','TACTICIAN','RIDER','ARCHER'])[(ordinal-1)%10+1];

-- Shared by the one-time rename and subsequent creation. Ordinals remain globally unique.
CREATE FUNCTION ai_chinese_name(country TEXT, n INTEGER) RETURNS TEXT LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE digits TEXT := '零一二三四五六七八九'; number TEXT := ''; rest INTEGER := n;
BEGIN
    IF n = 1000 THEN number := '一千'; rest := 0; END IF;
    IF rest >= 100 THEN
        number := substr(digits,rest/100+1,1) || '百'; rest := rest%100;
        IF rest>0 AND rest<10 THEN number := number || '零'; END IF;
    END IF;
    IF rest >= 10 THEN
        IF rest/10>1 OR number<>'' THEN number := number || substr(digits,rest/10+1,1); END IF;
        number := number || '十'; rest := rest%10;
    END IF;
    IF rest>0 THEN number := number || substr(digits,rest+1,1); END IF;
    RETURN (CASE country WHEN 'azure' THEN '青龍' WHEN 'vermilion' THEN '朱雀' WHEN 'white' THEN '白虎' WHEN 'black' THEN '玄武' ELSE '流浪' END) || 'AI' || number || '號';
END $$;
UPDATE game_user u SET username=ai_chinese_name(p.country_id,b.ordinal)
FROM ai_bot b JOIN player_state p ON p.user_id=b.user_id WHERE u.id=b.user_id;
