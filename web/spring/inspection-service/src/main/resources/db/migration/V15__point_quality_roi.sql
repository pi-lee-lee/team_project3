-- 지점별 관심 영역(사진 품질을 잴 부분): [왼쪽, 위, 오른쪽, 아래](사진 비율 0~1). 비워 두면(NULL) '분석 기준'의 기본 관심 영역을 쓴다.
-- 판독(소화기 · 통로 물건 · 압력계)과는 상관없고, 밝기 · 선명도로 '재촬영 후보'를 가릴 때만 쓴다.
ALTER TABLE inspection_point ADD COLUMN quality_roi jsonb;

-- 시뮬레이션 값: 지점마다 최근 사진(12-08 까지 P1 60 · P2 62 · P3 95장)에서 대상이 찍힌 자리를 재서 정했다.
-- 사진 아래 1/3 은 무늬 없는 바닥이라 기본 영역(가운데 20~80%)에 들어가면 선명도가 낮게 나온다.
--   P1 소화기: 소화기 모델 상자 x 0.30~0.88 · y 0.00~0.39 → [0.25, 0.0, 0.95, 0.5]
--   P2 비상구 앞: 문 · 문 앞 바닥 선 y 0.37~0.65, 로봇 방향 차이로 좌우 이동 → [0.1, 0.33, 0.9, 0.67]
--      기본 영역 + 선명도 80 이면 62장 중 24장이 '흐림'(71~79), 이 영역이면 0장(최소 118)
--   P3 압력계: 압력계 판독기 상자 x 0.27~0.73 · y 0.13~0.51 → [0.2, 0.05, 0.8, 0.6]
-- 실물 지점(다른 지도)은 비워 둔다 — 실물 카메라로 찍어 보고 맞춘다.
UPDATE inspection_point SET quality_roi = '[0.25, 0.0, 0.95, 0.5]', updated_at = now()
 WHERE map = 'sim' AND code = 'P1' AND active AND quality_roi IS NULL;
UPDATE inspection_point SET quality_roi = '[0.1, 0.33, 0.9, 0.67]', updated_at = now()
 WHERE map = 'sim' AND code = 'P2' AND active AND quality_roi IS NULL;
UPDATE inspection_point SET quality_roi = '[0.2, 0.05, 0.8, 0.6]', updated_at = now()
 WHERE map = 'sim' AND code = 'P3' AND active AND quality_roi IS NULL;

-- P2 는 대상을 제대로 보게 됐으므로 V13 에서 낮춰 둔 선명도 최소(50)를 빼고 기본값(80)으로 되돌린다
UPDATE inspection_point SET min_sharpness = NULL, updated_at = now()
 WHERE map = 'sim' AND code = 'P2' AND min_sharpness = 50;
