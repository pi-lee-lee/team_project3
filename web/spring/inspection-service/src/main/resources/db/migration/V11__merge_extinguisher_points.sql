-- 소화기 지점 하나로 합치고 번호를 당긴다.
--   옛 P2(랙 1 남쪽 면 '받침만 있음' 비교용 사진 판)는 빼고, P1(소화기 앞) 하나만 둔다. 시뮬레이션은 로봇이 P1 로 갈 때마다
--   사진을 '있음' · '없음' 가운데 무작위로 바꿔 정상 · 경고가 섞여 나오게 한다(ros/sim/src/tools/sim_control.py).
--   옛 P3(비상구 앞) → P2, 옛 P4(분전반 · 압력계 앞) → P3.
-- 좌표는 ros/sim/src/worlds/world_spec.py 의 POINTS 와 같다. 규칙 · 관측 · 예약은 지점(point_id)에 붙어 있어 번호를 바꿔도 따라간다.
-- 옛 P2 는 지우지 않고 이름을 바꿔 비활성으로 둔다(관측 이력은 남긴다).

UPDATE inspection_point SET code = 'OLD-P2', active = false, updated_at = now() WHERE code = 'P2';
UPDATE inspection_rule r SET enabled = false, updated_at = now()
  FROM inspection_point p WHERE r.point_id = p.point_id AND p.code = 'OLD-P2' AND r.enabled;

UPDATE inspection_point SET code = 'P2', updated_at = now() WHERE code = 'P3';
UPDATE inspection_point SET code = 'P3', updated_at = now() WHERE code = 'P4';
