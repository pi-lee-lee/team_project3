-- 비상구 앞(P2) 판단을 표시등 색에서 '통로에 물건이 있는가'(카메라 · 일반 물체 인식 모델 coco_v8n)로 바꾼다.
-- 실제 비상구 앞에는 비상등이 없다. 시뮬레이션 P2 의 표시등 규칙(시연 · 시험이 만든 것)은 끈다(지우지 않는다 — 지난 판독 결과는 남는다).
-- 서버가 켜질 때(DemoService.seedRules) 켜진 규칙이 없는 시연 지점에 새 시연 규칙 '[시연] 비상구 앞 통로 물건'을 만든다.
UPDATE inspection_rule r SET enabled = false, updated_at = now()
  FROM inspection_point p
 WHERE r.point_id = p.point_id AND p.code = 'P2' AND p.map = 'sim'
   AND r.kind = 'LAMP' AND r.name IN ('[시연] 상태 표시등', '[e2e] 상태 표시등') AND r.enabled;
