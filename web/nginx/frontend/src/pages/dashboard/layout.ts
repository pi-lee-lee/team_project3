// 관제 대시보드 배치표.
// 화면은 1920×1080 고정이고, 머리줄 아래를 24칸 × 12줄 격자로 나눈다.
// 패널을 옮기거나 크기를 바꿀 때는 이 표의 숫자만 고친다. 새 패널은 panels.tsx 의 PANELS 에 등록한 뒤 여기에 한 줄을 더한다.
//
//   col · row = 왼쪽 위 칸(1부터), w · h = 차지하는 칸 수
//
//    1       8      12            19       24
//  1 ┌──────────────── 요약 타일 ────────────────┐   경고 · 재확인 · 로봇·서버 칸이 맨 왼쪽
//  3 ├───────┬──────┬─────────────┬────────┤
//    │       │ 카메라 │             │ 로봇    │
//    │ 경고   ├──────┤    지도      │        │
//  6 │       │ 점검   │             ├────────┤
//  8 ├───────┤ 지점   │             │ 진행    │
//  9 │ 최근   ├──────┴──┬──────────┤ 대기    │
//    │ 이벤트 │ 사건(화재) │ 예정된 점검 │ 작업    │
// 12 └───────┴─────────┴──────────┴────────┘
export interface Slot { panel: string; col: number; row: number; w: number; h: number }

export const COLS = 24;
export const ROWS = 12;

export const LAYOUT: Slot[] = [
  { panel: 'kpi', col: 1, row: 1, w: 24, h: 2 },
  { panel: 'alerts', col: 1, row: 3, w: 7, h: 5 },
  { panel: 'events', col: 1, row: 8, w: 7, h: 5 },
  { panel: 'camera', col: 8, row: 3, w: 4, h: 3 },
  { panel: 'points', col: 8, row: 6, w: 4, h: 4 },
  { panel: 'map', col: 12, row: 3, w: 7, h: 7 },
  { panel: 'incidents', col: 8, row: 10, w: 6, h: 3 },
  { panel: 'schedules', col: 14, row: 10, w: 5, h: 3 },
  { panel: 'robots', col: 19, row: 3, w: 6, h: 3 },
  { panel: 'queue', col: 19, row: 6, w: 6, h: 7 },
];
