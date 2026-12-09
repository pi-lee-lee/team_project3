-- 실물 Waffle Pi 지도(old_map)의 점검 지점 W1~W3 과 지점별 규칙. 시뮬레이션 지점(P1~P3)은 그대로 둔다.
-- 좌표는 old_map(0.05m, 원점 -3.94, -1.06)에서 잰 벽 위치 기준이다(ros/maps/old_map_display.py 의 칸 값).
-- 로봇은 대상 앞 벽에서 0.3m 넘게 떨어진 자리에 서서 대상을 바라본다(yaw_deg: 로봇이 바라보는 방향, 0 = +x).
--   W1 소화기: 왼쪽 아래 파인 칸(소화기 자리, 중심 약 -2.97, -0.41)에서 오른쪽으로 약 1m. 칸 쪽을 본다
--   W2 압력계: 위쪽 칸막이와 윗벽 사이 통로 끝, 오른쪽 벽(x 1.41)에 붙인 압력계 사진 0.6m 앞. 벽 쪽을 본다
--   W3 비상구: 오른쪽 아래 방(미로 안쪽)의 왼쪽 세로 벽(x -0.34)을 비상구 문으로 본다. 문에서 약 1.2m 앞
-- 실물 카메라로 찍어 보고 위치 · 방향 · 사진 품질 관심 영역을 맞춘다(관심 영역은 비워 둠 = 기본값).
INSERT INTO inspection_point (code, name, description, map, x, y, yaw_deg) VALUES
    ('W1', '소화기 앞', '왼쪽 아래 소화기 칸', 'old_map', -1.95, -0.25, -171),
    ('W2', '압력계 앞', '위쪽 통로 끝 오른쪽 벽의 압력계', 'old_map', 0.80, 1.77, 0),
    ('W3', '비상구 앞', '안쪽 방 왼쪽 벽(비상구 문)', 'old_map', 0.85, -0.12, 180)
ON CONFLICT (code) DO NOTHING;

-- W3 비상구 앞 구역: 문(x -0.34)부터 로봇이 서는 자리 앞까지, 방 위아래 벽 사이. 여기서 막히면 바로 '진입 불가'
UPDATE inspection_point SET exit_zone = '[-0.3, -0.6, 0.6, 0.35]', updated_at = now()
 WHERE code = 'W3' AND map = 'old_map' AND exit_zone IS NULL;

-- 규칙: 소화기 = 직접 학습한 모델, 압력계 = 바늘 읽기(시뮬레이션 압력계와 같은 눈금 — 붙일 사진에 맞춰 고친다),
-- 비상구 앞 = 일반 모델로 아무 물건이나(사람 제외) 있으면 경고
INSERT INTO inspection_rule (point_id, name, kind, params, grading)
SELECT p.point_id, r.name, r.kind, r.params::jsonb, r.grading::jsonb
  FROM (VALUES
    ('W1', '소화기 비치', 'OBJECT',
     '{"label": "소화기", "expect": "PRESENT", "detector": "model", "model": "fire_v1", "className": "fire_extinguisher", "minConfidence": 0.4}',
     '{"type": "map", "map": {"IN_REGION": "NORMAL", "OUT_OF_REGION": "WARNING", "MISSING": "WARNING"}, "default": "UNKNOWN"}'),
    ('W2', '압력계', 'GAUGE',
     '{"unit": "MPa", "style": "zone", "minAngle": 225, "maxAngle": -45, "minValue": 0, "maxValue": 1}',
     '{"type": "ranges", "ranges": [{"min": 0.0, "max": 0.6, "grade": "NORMAL"}], "default": "WARNING"}'),
    ('W3', '비상구 앞 통로 물건', 'OBJECT',
     '{"label": "통로 물건", "expect": "ABSENT", "detector": "model", "model": "coco_v8n", "minConfidence": 0.3, "excludeClasses": "person"}',
     '{"type": "map", "map": {"ABSENT": "NORMAL", "PRESENT": "WARNING"}, "default": "UNKNOWN"}')
  ) AS r(code, name, kind, params, grading)
  JOIN inspection_point p ON p.code = r.code AND p.map = 'old_map'
 WHERE NOT EXISTS (SELECT 1 FROM inspection_rule x WHERE x.point_id = p.point_id AND x.name = r.name AND x.deleted_at IS NULL);
