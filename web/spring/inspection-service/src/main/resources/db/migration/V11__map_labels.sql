ALTER TABLE inspection_point ADD COLUMN map varchar(64);
UPDATE inspection_point SET map = 'sim';
ALTER TABLE inspection_point ALTER COLUMN map SET NOT NULL;
ALTER TABLE inspection_point ADD CHECK (map = btrim(map) AND map <> '');
ALTER TABLE incident ADD COLUMN map varchar(64);
UPDATE incident SET map = 'sim';
ALTER TABLE alert ADD COLUMN map varchar(64);
UPDATE alert a SET map = coalesce(
    (SELECT p.map FROM inspection_point p WHERE p.point_id = a.point_id),
    (SELECT i.map FROM incident i WHERE a.ref_kind = 'incident' AND i.incident_id = a.ref_id), 'sim');
ALTER TABLE alert ALTER COLUMN dedup_key TYPE text;
UPDATE alert SET dedup_key = 'heat:' || map || ':' || substr(dedup_key, 6)
WHERE type = 'HEAT_WARNING' AND state <> 'RESOLVED' AND dedup_key LIKE 'heat:%';
ALTER TABLE incident DROP CONSTRAINT incident_det_id_key;
CREATE UNIQUE INDEX uq_incident_map_detection ON incident(map, detected_by, det_id);
