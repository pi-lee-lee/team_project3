-- 실물 지도(old_map)를 2026-12-14 에 새로 땄다(148×131, 원점 -1.311, -3.978). 원점이 바뀌고 안쪽 칸막이가 없어져
-- 옛 좌표는 모두 쓸 수 없다. 소화기(W1)만 새 좌표로 옮기고, 나머지 실물 지점은 뺀다(시뮬레이션 지점은 그대로).
-- 점검 이력이 지점을 가리키므로 지우지 않고 이름을 바꿔 비활성으로 둔다. 나중에 W2 · W3 번호를 다시 쓸 수 있다.

-- 뺄 지점이 들어 있는 예약은 실행되면 실패하므로 끈다
UPDATE inspection_schedule s SET enabled = false, next_run_at = NULL, updated_at = now()
 WHERE s.enabled AND EXISTS (SELECT 1 FROM inspection_point p
                              WHERE p.map = 'old_map' AND p.code <> 'W1' AND p.point_id = ANY (s.point_ids));

UPDATE inspection_rule r SET enabled = false, updated_at = now()
  FROM inspection_point p
 WHERE r.point_id = p.point_id AND p.map = 'old_map' AND p.code <> 'W1' AND r.enabled;

UPDATE inspection_point SET code = left('OLD-' || code, 20), active = false, updated_at = now()
 WHERE map = 'old_map' AND code <> 'W1' AND code NOT LIKE 'OLD-%';

-- W1 소화기 앞: 옛 지도와 새 지도의 왼쪽 벽 · 상자 · 윗벽을 겹쳐 V17 자리(-1.62, -0.28)를 옮긴 값.
-- 소화기는 새 지도에 (-0.55, -0.63) 근처 작은 점으로 찍혀 있다. 거기서 1.35m 앞에서 바라본다.
UPDATE inspection_point SET x = 0.80, y = -0.50, yaw_deg = -173, updated_at = now()
 WHERE code = 'W1' AND map = 'old_map';
