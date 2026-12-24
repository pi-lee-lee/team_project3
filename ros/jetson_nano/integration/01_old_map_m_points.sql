-- 통합 웹(inspectiondb)에 실물 old_map 점검 지점 OLD-M26~M30 을 넣는다. 이미 있는 코드는 건너뛴다.
-- 내 웹(노트북)에서 12-24 TurtleBot·Nano 동시 점검에 쓴 좌표 그대로다(old_map 좌표, m · 도).
-- 실행: docker exec -i <db 컨테이너> psql -U postgres -d inspectiondb -v ON_ERROR_STOP=1 < 01_old_map_m_points.sql
BEGIN;
INSERT INTO inspection_point (code, name, description, x, y, yaw_deg, active, map)
SELECT v.code, v.name, v.description, v.x, v.y, v.yaw_deg, true, 'old_map'
FROM (VALUES
    ('OLD-M26', '마커 26 앞', '서쪽 벽 ArUco 26 을 0.8 m 앞에서 정면으로 봄', 0.124, -0.966, -180.0),
    ('OLD-M27', '마커 27 앞', '북쪽 벽 ArUco 27 을 0.8 m 앞에서 정면으로 봄', 2.429, 1.032, 90.0),
    ('OLD-M28', '마커 28 앞', '동쪽 벽 ArUco 28 을 0.8 m 앞에서 정면으로 봄', 3.424, 0.055, 0.0),
    ('OLD-M29', '마커 29 앞', '남동쪽 구역 밖 벽 ArUco 29 을 0.8 m 앞에서 정면으로 봄', 3.0, -0.72, -90.0),
    ('OLD-M30', '마커 30 앞', '남쪽 벽 ArUco 30 을 0.8 m 앞에서 정면으로 봄', 0.533, -1.38, -91.0)
) AS v(code, name, description, x, y, yaw_deg)
WHERE NOT EXISTS (SELECT 1 FROM inspection_point p WHERE p.code = v.code);
SELECT code, x, y, yaw_deg, active FROM inspection_point WHERE code LIKE 'OLD-M%' ORDER BY code;
COMMIT;
