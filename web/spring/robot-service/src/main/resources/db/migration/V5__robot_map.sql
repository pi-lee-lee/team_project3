UPDATE robot SET config = jsonb_set(config, '{map}',
    to_jsonb((CASE code WHEN 'tb3-sim' THEN 'sim' ELSE 'old_map' END)::text))
WHERE code IN ('tb3-sim', 'waffle-pi') AND coalesce(btrim(config->>'map'), '') = '';
UPDATE robot SET config = jsonb_set(config, '{physical}', to_jsonb(code = 'waffle-pi'))
WHERE code IN ('tb3-sim', 'waffle-pi') AND config->>'physical' IS NULL;

-- 로봇을 다시 스캔한 뒤 예전 금지구역이 새 지도에 발행되지 않도록 한다.
ALTER TABLE keepout_zone ADD COLUMN map varchar(64);
UPDATE keepout_zone z SET map = nullif(r.config->>'map', '')
FROM robot r WHERE r.robot_id = z.robot_id;
