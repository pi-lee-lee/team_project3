-- 실물 점검 지점 W1~W3 를 실물 사진(12-09)에 맞춰 고친다. 화면에서 이미 고친 값은 건드리지 않는다(V16 값 그대로일 때만).
--
-- W1 소화기 앞: V16 자리(-1.95, -0.25, -171°)에서는 소화기가 사진 왼쪽 끝에 붙어 반쯤 잘렸다.
--   팀원이 같은 소화기를 찍던 지점(-1.62, -0.28, -173°)에서 찍은 사진은 소화기가 가운데 꽉 찼다
--   (인식 신뢰도 0.76 · 선명도 140). 지도 그림으로 잰 거리보다 실제로는 0.3m 더 떨어져야 한다.
UPDATE inspection_point SET x = -1.62, y = -0.28, yaw_deg = -173, updated_at = now()
 WHERE code = 'W1' AND map = 'old_map' AND x = -1.95 AND y = -0.25 AND yaw_deg = -171;

-- W2 압력계 앞: 계기판이 사진 아래쪽에 찍히고 위는 민무늬 벽 · 종이라 기본 관심 영역(가운데)의 선명도가 69 로 '흐림'.
--   계기판 쪽(가로 20~80%, 세로 40~100%)으로 재면 117. 바늘은 바르게 읽었다(0.36MPa).
UPDATE inspection_point SET quality_roi = '[0.2, 0.4, 0.8, 1.0]', updated_at = now()
 WHERE code = 'W2' AND map = 'old_map' AND quality_roi IS NULL;

-- W3 비상구 앞: 문 쪽은 민무늬 벽 · 판이라 물건이 없을 때 76, 가방이 있을 때 80 으로 기준(80)에 걸쳤다 → 60.
UPDATE inspection_point SET min_sharpness = 60, updated_at = now()
 WHERE code = 'W3' AND map = 'old_map' AND min_sharpness IS NULL;
