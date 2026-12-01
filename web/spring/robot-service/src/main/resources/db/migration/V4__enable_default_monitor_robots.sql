-- 기존 DB에서도 관제에 실기와 시뮬레이터를 함께 표시한다.
UPDATE robot
SET enabled = true
WHERE code IN ('waffle-pi', 'tb3-sim') AND enabled = false;
