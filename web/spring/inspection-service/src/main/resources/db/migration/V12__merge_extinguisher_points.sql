-- 소화기 지점 하나로 합치고 번호를 당긴다(시뮬레이션 지도 'sim' 의 지점만).
--   옛 P2(랙 1 남쪽 면 '받침만 있음' 비교용 사진 판)는 빼고, P1(소화기 앞) 하나만 둔다. 시뮬레이션은 로봇이 P1 로 갈 때마다
--   사진을 '있음' · '없음' 가운데 무작위로 바꿔 정상 · 경고가 섞여 나오게 한다(ros/sim/src/tools/sim_control.py).
--   옛 P3(비상구 앞) → P2, 옛 P4(분전반 · 압력계 앞) → P3.
-- 좌표는 ros/sim/src/worlds/world_spec.py 의 POINTS 와 같다. 규칙 · 관측 · 예약은 지점(point_id)에 붙어 있어 번호를 바꿔도 따라간다.
-- 옛 P2 는 지우지 않고 이름을 바꿔 비활성으로 둔다(관측 이력은 남긴다).
--
-- 처음에는 V11 로 만들었으나 같은 번호(V11__map_labels)와 겹쳐 V12 로 옮겼다. 그때 이미 번호를 당긴 DB 가 있어
-- 옛 번호(P4)가 남아 있을 때만 바꾼다 — 두 번 돌면 지금의 P2(비상구)까지 꺼진다.

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM inspection_point WHERE code = 'P4' AND map = 'sim') THEN
        UPDATE inspection_point SET code = 'OLD-P2', active = false, updated_at = now() WHERE code = 'P2' AND map = 'sim';
        UPDATE inspection_rule r SET enabled = false, updated_at = now()
          FROM inspection_point p WHERE r.point_id = p.point_id AND p.code = 'OLD-P2' AND r.enabled;
        UPDATE inspection_point SET code = 'P2', updated_at = now() WHERE code = 'P3' AND map = 'sim';
        UPDATE inspection_point SET code = 'P3', updated_at = now() WHERE code = 'P4' AND map = 'sim';
    END IF;
END $$;
