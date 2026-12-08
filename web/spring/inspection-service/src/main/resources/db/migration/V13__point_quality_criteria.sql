-- 지점별 사진 품질 기준: 비워 두면(NULL) 분석 서비스의 기본 기준(관리자 '분석 기준' 화면)을 쓰고, 값이 있으면 그 지점만 이 값으로 판정한다.
-- 무늬가 적은 장면(민무늬 벽 앞 표시등 등)은 제대로 찍혀도 선명도가 낮게 나와 '재촬영 후보'로 잘못 뜬다 → 그 지점만 기준을 낮춘다.
-- 지점은 지도(map)마다 따로 있으므로 시뮬레이션 지점과 실물 지점의 기준이 섞이지 않는다.
ALTER TABLE inspection_point
    ADD COLUMN min_brightness double precision,
    ADD COLUMN max_brightness double precision,
    ADD COLUMN min_sharpness  double precision;

-- 시뮬레이션 P2(비상구 앞): 민무늬 C2 복도 끝 벽이라 선명도가 늘 74~79(기본 기준 80 바로 아래) → 50
UPDATE inspection_point SET min_sharpness = 50, updated_at = now() WHERE code = 'P2' AND map = 'sim' AND min_sharpness IS NULL;
