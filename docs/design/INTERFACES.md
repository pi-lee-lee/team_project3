# 상세 설계: 인터페이스

[SCENARIOS.md](SCENARIOS.md)(무엇을 왜 하는가)의 다음 단계다. 구현에 들어가기 전에 **서로 주고받는 모양**을 모두 정한다.
이 문서가 정한 인터페이스가 구현 범위이고, 이 문서가 채워진 것이 계획 단계의 완료다.

## 0. 범위와 원칙

### 구현 범위

**실물 디바이스 두 대를 뺀 전부를 구현한다.**

| 구분 | 내용 | 맡는 쪽 |
| --- | --- | --- |
| 실물 디바이스 | 터틀봇(주행 · 센서 · **투척 기구** 포함), 젯봇(ROS 2 구동 · 스테레오 카메라 · 모터) | 디바이스 담당 |
| 그 밖의 전부 | 서버(Spring · Python) · 화면 · DB · 시뮬레이션 · 로봇 쪽 브리지 노드(`ros/robot`, `ros/patrol`) · 모의 장치 · 시험 | 이 계획 |

- 디바이스와의 경계는 **2장의 토픽 계약**이다. 디바이스는 "넘겨받는 것"(2.5)만 내면 되고, 그것을 계약 토픽으로 바꾸는 브리지 노드는 이 저장소에서 만든다(지금 `nav2_goal_bridge.py` 가 그렇게 되어 있다).
- **판단은 서버가 한다.** 투척할지 말지, 어느 등급인지, 누구를 보낼지는 서버가 정하고 디바이스는 명령을 실행하고 결과를 알린다.

### 설계 원칙

1. **정해지지 않은 것은 설정으로 둔다.** 값 · 대상 · 규격이 미정인 항목은 코드에 넣지 않고 설정 자리를 만들어 둔다(8장에 목록).
2. **카메라로 하는 판독은 인터페이스 하나로 받는다.** 계기판 · 표시등 · 소화기 · 열화상 · 마커 모두 analysis-service 의 판독 인터페이스(3장)를 거친다. 판독 종류를 더해도 다른 서비스는 바뀌지 않는다.
3. **로봇이 달라도 계약은 같다.** 터틀봇과 젯봇은 같은 목표 계약을 지킨다. 로봇마다 다른 것(토픽 이름 · 허용 오차 · 제공 기능)은 로봇 설정(`robot.config`)에 둔다.
4. **ROS 2 는 Jazzy 로 한다**(실제 터틀봇과 같은 판, Humble 에서 옮김 — SCENARIOS.md 3.4). 판이 바뀌어도 노드 · 토픽 구성은 같고, 서비스(Spring · Python · 화면 · DB)에는 변경이 없다. 계약 메시지는 표준 메시지(`std_msgs/String` 의 JSON, `geometry_msgs`, `nav_msgs`)만 쓴다.
5. **지금 있는 규칙을 그대로 따른다.** 명령에는 ID 를 붙여 한 번만 실행(멱등), 로봇 보고는 outbox 에 담아 재전송, 사건 기록은 추가만, 시각은 timestamptz.

---

## 1. 인터페이스 목록

| 번호 | 인터페이스 | 사이 | 상태 | 절 |
| --- | --- | --- | --- | --- |
| R1 | 목표 이동 `/inspection/goal` · `goal_cancel` · `goal_status` | 서버 ↔ 로봇 | 있음 + 확장 | 2.1 |
| R2 | 로봇 상태 `/inspection/bridge_status` · `map_pose` · `map` · `scan_map` · 영상 | 로봇 → 서버 | 있음 + 확장 | 2.1 |
| R3 | 투척 `/inspection/actuator` · `actuator_status` · `actuator_state` | 서버 ↔ 터틀봇 | 새로 | 2.2 |
| R4 | 정렬 `/patrol/align` · `align_status` | 서버 ↔ 젯봇 | 새로 | 2.3 |
| R5 | 실시간 감지 `/patrol/detection`, 설정 `/patrol/config` | 젯봇 ↔ 서버 | 새로 | 2.3 |
| R6 | 로봇 설정 `robot.config` | robot-service | 있음 + 확장 | 2.4 |
| J1 | 디바이스에서 넘겨받는 것 | 디바이스 → 브리지 | 새로 | 2.5 |
| C1 | 판독 작업(비동기) `POST /jobs` | inspection → analysis | 있음 + 확장 | 3.2 |
| C2 | 즉시 판독 `POST /check` | inspection → analysis | 새로 | 3.2 |
| C3 | 판독기 목록 `GET /checkers` | inspection → analysis | 새로 | 3.2 |
| C4 | 규칙 · 결과 모양 | 공통 | 새로 | 3.3 · 3.4 |
| C5 | 판독기 코드 인터페이스 | analysis · 젯봇 | 새로 | 3.5 |
| S1 | 미션 `POST /internal/missions` | inspection → robot | 있음 + 확장 | 4.1 |
| S2 | 투척 명령 · 사진 · 투척 위치 후보 | inspection → robot | 새로 | 4.1 |
| S3 | 로봇 보고(사건 기록 · 관측 · 감지) | robot → inspection | 있음 + 확장 | 4.2 |
| S4 | 판독 결과 `POST /internal/observations/{id}/analysis` | analysis → inspection | 있음 + 확장 | 4.3 |
| A1~A6 | 화면이 부르는 API(경고 · 규칙 · 사건 · 설정 · 기준 좌표 · 대시보드) | 화면 ↔ gateway | 새로 | 5 |
| D1~D7 | DB 표 | 서비스별 DB | 새로 | 6 |
| F1~F4 | 상태 흐름(사건 · 경고 · 젯봇 작업) · 두 로봇의 조정 | 서버 | 새로 | 7 |

---

## 2. 디바이스 계약 (ROS 2 토픽)

서버(robot-service)는 rosbridge(9090)로 연결한다. 특별히 적지 않으면 `std_msgs/String` 에 JSON 을 담는다. 토픽 이름은 기본값이고 로봇 설정에서 바꿀 수 있다(2.4).

### 2.1 공통: 목표 이동과 상태 (터틀봇 · 젯봇)

| 토픽 | 방향 | 내용 |
| --- | --- | --- |
| `/inspection/goal` | 서버 → 로봇 | `{"goalId", "x", "y", "yaw", "refs"?}` — 지도 좌표(m, rad) |
| `/inspection/goal_cancel` | 서버 → 로봇 | `{"goalId"}` (`"*"` = 전부) |
| `/inspection/goal_status` | 로봇 → 서버 | `{"goalId", "state", "code", "reason", "detoured", "recoveries", "plannedLength", "traveled", "arrivalError"?}` |
| `/inspection/bridge_status` | 로봇 → 서버, 1Hz | `{"navReady", "localized", "poseQuality"?, "docked"?}` |
| `/inspection/map_pose` | 로봇 → 서버, 5Hz | `geometry_msgs/PoseStamped` (frame `map`) |
| `/inspection/map` | 터틀봇 → 서버, 5초 | `nav_msgs/OccupancyGrid` — 공용 지도는 터틀봇만 낸다 |
| `/inspection/scan_map` | 터틀봇 → 서버 | `{"pts": [[x, y], ...]}` |
| `/inspection/drive_plan` | 터틀봇 → 서버 | `{"v": 0.22, "w": 0.1, "traj": [[x, y], ...]}` — 제어기가 지금 내는 속도 명령과 그 명령으로 3초간 갈 호(지도 좌표). 주행 명령이 있을 때만 5Hz. 관제 지도의 "제어기 방향"(브랜치 `feat/drive-controller` 에서만) |
| `/inspection/virtual_map` | 로봇 안(브리지 → Nav2 전역 비용 지도) | `nav_msgs/OccupancyGrid`, 지도와 같은 크기. 계획에만 쓰는 가상 장애물: 새 장애물의 몸통, 두 번 막힌 자리. 서버는 쓰지 않는다 |
| `/inspection/keepout` | 서버 → 로봇, 바뀔 때 + 5초 | `{"zones": [{"id", "x1", "y1", "x2", "y2"}]}` — 금지구역 목록 전체(지도 좌표, m). 브리지가 계획 맵(`virtual_map` 에 합침)과 제어 맵에 막힌 칸으로 넣는다 |
| `/inspection/keepout_map` | 로봇 안(브리지 → Nav2 지역 비용 지도 `keepout_layer`) | `nav_msgs/OccupancyGrid`, 지도와 같은 크기. 금지구역 칸만 100 |
| 영상 | 로봇 → 서버 | web_video_server(MJPEG) · 스냅샷 — 지금과 같음 |
| `cmd_vel` | 서버 → 로봇 | `geometry_msgs/Twist`, 워치독 경유 — 지금과 같음 |

- `state`: `ACTIVE` · `SUCCEEDED` · `ABORTED` · `CANCELED` (지금과 같음)
- `code`: `BLOCKED_NO_PATH` · `NAV_FAILED` · `NO_PROGRESS` · `NAV_UNAVAILABLE` (지금과 같음) + **`POSE_UNCERTAIN`**(위치를 믿을 수 없어 중단 — 젯봇)

**확장 항목** (없으면 지금 동작 그대로)

| 항목 | 뜻 | 쓰는 로봇 |
| --- | --- | --- |
| `goal.refs` | 이 목표 근처의 위치 기준 대상 목록 `[{"ruleId", "kind", "x", "y", "yaw", "params"}]`. 로봇이 대상을 보면 위치를 바로잡는다 | 젯봇 |
| `goal_status.arrivalError` | 도착 시 로봇이 추정한 오차 `{"xy": m, "yaw": rad}` | 젯봇 |
| `bridge_status.poseQuality` | 위치 신뢰도 0~1. 정렬 직후 1, 이동할수록 내려간다 | 젯봇 |
| `bridge_status.docked` | 대기 구역에 정렬되어 서 있는지 | 젯봇 |

터틀봇은 이 계약을 Nav2 로 옮기고(`ros/robot/src/nav2_goal_bridge.py`, 있음), 젯봇은 자체 주행으로 옮긴다(`ros/patrol/src/goal_bridge.py`, 새로).

### 2.2 투척 (터틀봇)

판단은 서버가 하고, 터틀봇은 명령을 실행하고 결과를 알린다.

| 토픽 | 방향 | 내용 |
| --- | --- | --- |
| `/inspection/actuator` | 서버 → 로봇 | `{"commandId", "kind": "LAUNCH", "count": 1, "params": {}}` |
| `/inspection/actuator_status` | 로봇 → 서버 | `{"commandId", "state": "ACCEPTED" \| "DONE" \| "FAILED", "code", "reason", "launched": 1}` |
| `/inspection/actuator_state` | 로봇 → 서버, 1Hz | `{"ready": true, "remaining": 5 \| null, "fault": "" }` |

- `commandId`: 서버가 만든다(`inc-{사건ID}-{순번}`). **같은 ID 가 다시 오면 실행하지 않고 지난 결과를 다시 보낸다.**
- 출동과 투척 보정 모두 첫 전송 오류가 나면 재전송하지 않고 즉시 `FAILED`로 기록한다. 코드는 `NOT_READY`, 전송 중 비상 정지가 걸렸으면 `ESTOP`이다. 이미 던졌을 수 있으므로 현장을 확인한다. 실패 확정 전에 기구가 `ACCEPTED` · `DONE` · `FAILED`로 응답했다면 그 응답을 따르고 호출자에게는 보낸 것으로 답한다.
- 첫 전송에 성공한 뒤 `ACCEPTED` 전에는 2초마다 최초 어댑터로만 재전송한다. 어댑터가 바뀌거나 없어졌거나, 원래 출동 미션이 끝났거나 종료·취소 요청을 받았으면 서버는 재전송을 멈추고 `FAILED`(`NOT_READY`)로 기록한다. 미션 없는 투척 보정은 미션 검사를 생략한다. 전체 시간 제한은 20초다.
- `params`: 기구가 받는 추가 값의 자리(세기 · 각도 등). 지금은 비워 보낸다. 기구가 정해지면 설정 `launch.params` 값이 그대로 실려 간다.
- `code`(실패): `NOT_READY` · `EMPTY`(탄 없음) · `JAMMED` · `TIMEOUT` · `ESTOP` · `UNSUPPORTED`
- ROSBRIDGE 로봇이 최근 3초 동안 유효한 `actuator_state`를 보내지 않으면 새 투척 명령은 `UNSUPPORTED`로 거절된다. 기구의 현재 상태(`launcher`)가 없어도 구성 여부(`hasLauncher`)는 바뀌지 않는다.
- 첫 전송 전에 비상 정지를 받으면 명령을 보내지 않는다. 이미 보낸 명령(투척 보정 포함)은 재전송을 멈춘다. 서버가 `FAILED`(`ESTOP`)를 확정하기 전에 기구가 응답하면 그 응답을 따른다. `ACCEPTED`를 받으면 재전송 없이 결과나 시간 초과를 기다린다.
- `ESTOP`은 서버의 재전송 중단 기록이다. 비상 정지와 동시에 전송된 명령이나 기구가 이미 받은 명령은 멈출 수 없다. 재전송이 중단돼도 이미 던졌을 수 있으므로 현장을 확인한다.

**브리지와 기구 사이(시리얼)** — `ros/robot/src/launcher_bridge.py` 가 위 토픽을 기구의 시리얼로 바꾼다. 기본 형식은 한 줄 명령이다.

| 방향 | 줄 | 뜻 |
| --- | --- | --- |
| 브리지 → 기구 | `L <id> <count>` | 발사 |
| 기구 → 브리지 | `OK <id> <launched>` / `ERR <id> <code>` | 결과 |
| 브리지 → 기구 | `S` | 상태 묻기(1초마다) |
| 기구 → 브리지 | `ST <ready 0\|1> <remaining\|-1>` | 상태 |

포트 · 속도 · 줄 형식은 브리지 파라미터로 둔다. 기구 쪽 형식이 다르게 정해지면 **이 파일만** 바꾼다(토픽 계약과 서버는 그대로). 시뮬레이션에는 같은 토픽에 답하는 `mock_launcher.py` 를 둔다.
실물 Waffle Pi 의 투척 기구는 아두이노(9600, `FIRE` / `FIRE 160` → `FIRED`, `SET FIRE|IDLE|HOLD|RETURN 값` · `GET` → `CONF ...`, 켜지면 `READY`)이고 명령의 `params.angle`(0~180)이 있으면 그 각도로 던진다. 각도 · 시간 설정은 `kind: "CONFIG"`, `params.set` 으로 바꾼다(`ros/robot/tools/fire.py` 용). `ros/robot/src/arduino_launcher.py` 가 위 토픽 계약을 그대로 따른다(실기 런치 기본값 `launcher:=arduino`). 로봇 연결 설정의 `"launcher": "arduino"`는 기구 명령을 기본 토픽으로, 화재 출동 목표를 출동 전용 토픽(`/inspection/mock/response_goal`, 이름은 예전 그대로)으로 보낸다. `"launcher": "mock"`은 모의 출동 목표와 모의 기구 메시지를 `/inspection/mock/` 아래로 보낸다(예전 실기 모의 시험용). 이 설정들은 개별 토픽 설정보다 우선한다. 실물(`physical=true`)은 기구 설정이 필수다. 그 외에는 설정이 없어도 유효한 기구 상태를 받은 뒤 명령을 보낼 수 있다. 관리자 "투척 보정" 탭의 시험 발사도 같은 계약(명령 번호 `test-…`)으로 간다.

### 2.3 젯봇 전용: 정렬과 실시간 감지

| 토픽 | 방향 | 내용 |
| --- | --- | --- |
| `/patrol/align` | 서버 → 젯봇 | `{"cmdId", "kind": "START" \| "END" \| "ZONE", "markerId"}` |
| `/patrol/align_status` | 젯봇 → 서버 | `{"cmdId", "state": "ACTIVE" \| "SUCCEEDED" \| "ABORTED", "code", "reason", "error": {"xy", "yaw"}}` |
| `/patrol/correction` | 젯봇 → 서버 | `{"ruleId", "applied": true, "delta": {"xy", "yaw"}, "confidence"}` — 대상 기준 보정을 했거나 버렸을 때 |
| `/patrol/detection` | 젯봇 → 서버 | `{"detId", "kind": "THERMAL", "grade", "value", "confidence", "x", "y", "poseQuality", "stamp", "image": "<jpeg base64>"}` |
| `/patrol/config` | 서버 → 젯봇 (연결 시 · 바뀔 때) | `{"markers": [...], "detectors": [{"kind": "THERMAL", "params", "grading"}], "reportFrames": 5, "maxCorrectionM": 0.5}` |

- `align`
  - `START`: 마커를 보고 지도 위 위치를 맞춘다. `error` = 맞추기 전 추정과의 차이(첫 정렬이면 없음).
  - `END`: 대기 구역으로 돌아와 마커를 찾고 정해진 자리에 선다. `error` = **복귀 오차**(이번 작업에서 쌓인 오차).
  - `ZONE`: 작업 중간 정렬 구역에서의 정렬(정렬 구역을 둘 때만).
  - `code`: `MARKER_NOT_FOUND` · `DOCK_FAILED` · `POSE_UNCERTAIN`
- `detection`
  - `x` · `y`: 화재의 지도 좌표(젯봇 위치 + 스테레오로 잰 방향 · 거리).
  - `detId`: 젯봇이 만든다. 같은 것을 계속 보는 동안 같은 ID 로 다시 보낸다(서버가 하나로 합친다).
  - 연속 `reportFrames` 프레임에서 같은 등급일 때만 보낸다. `NORMAL` 은 보내지 않는다.
- `config`: 젯봇은 판독 기준을 스스로 갖지 않고 서버가 준 것을 쓴다. 마커 좌표 · 열화상 기준을 화면에서 바꾸면 여기로 내려간다.

### 2.4 로봇 설정 (`robot.config`, robot-service)

로봇마다 다른 것은 여기에 둔다. 지금 있는 항목(`rosbridgeUrl`, `videoUrl`, `imageTransport`, `topics`)에 더한다.

```json
{
  "kind": "INSPECTOR",
  "topics": { "goal": "/inspection/goal", "actuator": "/inspection/actuator", "align": "/patrol/align" },
  "arrival": { "xyTolerance": 0.12, "yawTolerance": 0.15 },
  "camera": { "frame": "RGB", "hfovDeg": 62.2, "heightM": 0.11 },
  "dockMarkerId": null
}
```

| 항목 | 값 | 뜻 |
| --- | --- | --- |
| `kind` | `INSPECTOR`(터틀봇) · `PATROL`(젯봇) | 미션 앞뒤에 정렬을 넣을지(F3), 규칙 영역을 어느 것으로 쓸지(3.3) |
| `topics` | 토픽 이름 | 디바이스 쪽 이름이 달라지면 여기만 고친다 |
| `arrival` | 허용 오차 | 젯봇은 실측 뒤 정한다 |
| `camera.frame` | `RGB` · `THERMAL` | 현업용 열화상 카메라가 달리면 `THERMAL` — 판독기가 인쇄물 찾기 단계를 건너뛴다(3.5) |
| `dockMarkerId` | 마커 번호 | 젯봇의 대기 구역 마커 |

제공 기능(`capabilities`)에 `launcher` · `align` · `detection` 을 더한다. 토픽이 없으면 "미지원"으로 나오고, 서버는 그 기능이 필요한 단계를 건너뛰거나 실패로 기록한다.

### 2.5 디바이스에서 넘겨받는 것 (J1)

브리지 노드가 계약 토픽을 만들려면 디바이스가 아래를 내야 한다. 이름은 디바이스 쪽에서 정하고, 브리지 파라미터로 맞춘다.

| 디바이스 | 넘겨받는 것 | 쓰는 곳 |
| --- | --- | --- |
| 터틀봇 | 지금과 같음: `/odom`, `/scan`, 카메라, `cmd_vel`, Nav2 | `nav2_goal_bridge.py` |
| 터틀봇 투척 기구 | 시리얼 포트(2.2 의 줄 형식 또는 정해지는 형식) | `launcher_bridge.py` |
| 젯봇 | 좌 · 우 영상(시각이 맞춰진 한 쌍) + `camera_info`, 스테레오 보정값 | 정렬 · 오도메트리 · 감지 |
| 젯봇 | `cmd_vel` 받기(m/s · rad/s) | 자체 주행 · 웹 조종 |
| 젯봇 | TF `base_link` → 카메라 | 카메라 위치 → 로봇 위치 |

---

## 3. 카메라 판독 인터페이스 (analysis-service)

카메라 사진을 보고 내리는 판단은 모두 여기를 거친다: 점검 사진의 등급, 도착 후 화재 재판독, 규칙 시험, 마커 · 대상의 위치 재기.

### 3.1 구성

```
사진 + 규칙 목록 ──▶ [품질 검사] ──▶ 규칙마다: [대상 찾기 locate] ─▶ [읽기 read] ─▶ [등급 매기기 grade] ──▶ 결과 목록
                      (지금 있음)      └───────── 판독기(종류별 코드) ─────────┘   └─ 공통 코드(설정) ─┘
```

- **판독기**는 "찾기"와 "읽기"만 한다. 읽은 값(숫자 또는 이름)을 **등급으로 바꾸는 것은 공통 코드**이고 기준은 설정이다. 그래서 등급 기준이 미정이어도 판독기는 만들 수 있다.
- 사진이 너무 어둡거나 밝으면 판독하지 않고 모든 규칙을 `UNKNOWN` 으로 낸다. "흐림"만으로는 건너뛰지 않는다 — 대상이 사라져 빈 벽만 찍힌 사진도 선명도가 낮게 나오는데, 그것이 "없음"으로 판독해야 하는 경우다(시뮬레이션 시험에서 확인).

### 3.2 API

| | 요청 | 응답 | 쓰는 곳 |
| --- | --- | --- | --- |
| C1 `POST /jobs` (있음) | `{"observationId"}` | 202. 워커가 사진과 규칙을 inspection-service 에서 받아 판독하고 결과를 보낸다(S4) | 점검 사진 |
| C2 `POST /check` (새로) | multipart: `image`(JPEG), `request` = `{"rules": [규칙…], "robotKind", "cameraFrame", "camera": {…}}` | `{"quality": {…}, "results": [결과…]}` (즉시) | 도착 후 재판독, 규칙 시험, 마커 · 대상 위치 재기 |
| 관측 규칙 `GET /internal/observations/{id}/rules` | — | `{"robotKind", "cameraFrame", "camera", "rules": [규칙…], "quality": {"minBrightness"?, "maxBrightness"?, "minSharpness"?, "roi"?}}` | 분석 서비스가 사진마다 받아 간다. `quality` 는 그 지점의 품질 기준(값이 있는 것만, `inspection_point.min_brightness` 등, `roi` = 관심 영역 `quality_roi` [x0, y0, x1, y1] 사진 비율) — 기본 기준(`analysis_criteria`) 위에 덮어써서 재촬영 후보를 가린다 |
| C3 `GET /checkers` (새로) | — | `[{"kind", "version", "valueType": "number" \| "label", "paramsSchema": {JSON Schema}, "labels": […]}]` | 관리자 화면이 규칙 입력 폼을 이것으로 만든다 |

- C1 의 워커는 `GET {inspection}/internal/observations/{id}/rules` 로 그 관측의 지점 · 로봇 종류에 맞는 규칙 목록을 받는다(4.3).
- C3 덕분에 판독 종류를 더해도 화면 코드를 고치지 않는다(폼이 `paramsSchema` 로 그려진다).

### 3.3 규칙 모양 (C4)

```json
{
  "ruleId": 12,
  "pointId": 1,
  "name": "소화기 비치",
  "kind": "OBJECT",
  "enabled": true,
  "params": { "label": "fire_extinguisher", "expect": "PRESENT", "minConfidence": 0.5 },
  "regions": { "INSPECTOR": [0.30, 0.35, 0.70, 0.95], "PATROL": [0.20, 0.30, 0.80, 0.95] },
  "grading": { "type": "map", "map": { "IN_REGION": "NORMAL", "OUT_OF_REGION": "WARNING", "MISSING": "WARNING" }, "default": "UNKNOWN" },
  "target": { "x": 2.2, "y": 0.0, "yaw": 3.14, "sizeM": 0.5, "useAsReference": false }
}
```

| 항목 | 뜻 |
| --- | --- |
| `kind` | 판독기 종류. `GET /checkers` 에 있는 값 |
| `params` | 판독기별 설정(아래 표). 모양은 `paramsSchema` 가 정한다 |
| `regions` | 로봇 종류별 기대 영역 `[x0, y0, x1, y1]`(사진 크기에 대한 비율). 없으면 사진 전체 |
| `grading` | 읽은 값 → 등급. `map`(이름 → 등급) 또는 `ranges`(숫자 구간 → 등급), `default`(어디에도 안 맞을 때) |
| `target` | 대상의 지도 좌표 · 실제 크기. `useAsReference` 가 켜져 있으면 젯봇의 위치 기준으로 쓴다(`goal.refs`) |

**판독기 종류와 읽는 값**

| `kind` | `params` | 읽는 값(`value`) | `grading` 예 |
| --- | --- | --- | --- |
| `OBJECT` | `label`, `expect`(`PRESENT`/`ABSENT`), `minConfidence`, `model` | `IN_REGION` · `OUT_OF_REGION` · `MISSING` (ABSENT 규칙: `ABSENT` · `PRESENT`) | 위 예 |
| `GAUGE` | `minAngle`, `maxAngle`, `minValue`, `maxValue`, `unit`, `needle`(색 · 굵기 힌트) | 숫자(눈금 값) | `{"type": "ranges", "ranges": [{"min": 0.7, "max": 0.98, "grade": "NORMAL"}, {"min": 0.5, "max": 0.7, "grade": "WARNING"}], "default": "EMERGENCY"}` |
| `LAMP` | `colors`: 이름 → 색 범위(HSV), `offBelow`(밝기) | `green` · `yellow` · `red` · `off` 등 이름 | `{"type": "map", "map": {"green": "NORMAL", "yellow": "WARNING", "red": "WARNING", "off": "WARNING"}}` (규칙 판독은 경고까지 — 비상은 화재 사건만. 기준에 비상을 넣어도 서버가 경고로 낮춘다) |
| `THERMAL` | `palette`(`iron` 등), `hotThreshold`(상대 온도 0~1), `minAreaRatio` | 숫자(뜨거운 영역이 프레임에서 차지하는 비율 0~1) | `{"type": "ranges", "ranges": [{"max": 0.01, "grade": "NORMAL"}, {"min": 0.01, "max": 0.08, "grade": "WARNING"}], "default": "EMERGENCY"}` |
| `MARKER` | `dictionary`, `markerId`, `sizeM` | 숫자(마커까지 거리 m) — 등급 없이 위치 재기에 쓴다 | — |

값은 예시다. 실제 대상과 기준이 정해지면 **설정만 바꾼다**. 새 종류(예: 문 열림, 누수)는 판독기 파일 하나를 더하면 `GET /checkers` 에 나타난다.

### 3.4 결과 모양 (C4)

```json
{
  "ruleId": 12,
  "kind": "OBJECT",
  "grade": "WARNING",
  "value": "OUT_OF_REGION",
  "unit": null,
  "confidence": 0.83,
  "located": { "bbox": [0.72, 0.40, 0.90, 0.92], "relative": { "bearing": 0.21, "distance": 1.4 } },
  "evidence": { "expectedRegion": [0.30, 0.35, 0.70, 0.95] },
  "reason": "기대 영역 밖에서 발견",
  "checkerVersion": "object-1"
}
```

| 항목 | 뜻 |
| --- | --- |
| `grade` | `NORMAL` · `WARNING` · `EMERGENCY` · `UNKNOWN`(못 찾음 · 사진 불량 · 판독기 오류) |
| `value` · `unit` | 읽은 값. 숫자 또는 이름 |
| `located.bbox` | 대상을 찾은 사각형(비율). 못 찾으면 `located` 가 없다 |
| `located.relative` | 카메라 기준 방향(rad) · 거리(m). 대상의 실제 크기(`target.sizeM`)와 카메라 정보가 있을 때만 — 위치 재기(5장 A5)와 젯봇 보정에 쓴다 |
| `evidence` | 화면에 겹쳐 그릴 근거(판독기별: 기대 영역, 바늘 각도, 열원 윤곽 등) |

### 3.5 판독기 코드 인터페이스 (C5)

`web/python/analysis-service/src/checkers/` 에 종류마다 파일 하나. 서비스에 의존하지 않는 순수 함수라서(입력: 사진 배열과 설정) **젯봇 안에서도 같은 파일을 쓴다**(`ros/patrol` 이 같은 폴더를 가져다 쓴다).

```python
class Checker(Protocol):
    kind: str                 # 'GAUGE'
    version: str              # 'gauge-1'
    value_type: str           # 'number' | 'label'
    params_schema: dict       # JSON Schema — 화면의 입력 폼과 저장 전 검사에 쓴다

    def locate(self, frame: Frame, params: dict, region: Region | None) -> Located | None:
        """대상을 찾는다. 못 찾으면 None → UNKNOWN."""

    def read(self, frame: Frame, located: Located, params: dict) -> Reading:
        """찾은 대상에서 값을 읽는다: Reading(value, unit, confidence, evidence, reason)."""
```

- `Frame`: 사진 배열 + `camera_frame`(`RGB`/`THERMAL`) + 카메라 정보. `THERMAL` 판독기는 `RGB` 면 인쇄물을 찾아 펴고(`locate`), `THERMAL` 이면 프레임 전체를 그대로 쓴다. **`read` 는 두 경우가 같다** — 시연(인쇄물)과 현업(열화상 카메라)이 갈리는 곳은 `locate` 하나다.
- 등급 매기기는 판독기 밖의 공통 함수 `grade(reading, grading) -> grade` 다.
- 젯봇에 올리는 것: `THERMAL` 전체(실시간 감지), `GAUGE` · `LAMP` · `MARKER` 의 `locate`(위치 보정 · 정렬).

---

## 4. 서비스 사이 내부 API

모두 내부망 전용(`/internal/**`, 게이트웨이가 막는다 — 지금과 같음).

### 4.1 inspection-service → robot-service

**S1 미션 (확장)** `POST /internal/missions`

```json
{
  "missionId": 68, "robotId": 1, "kind": "INSPECTION",
  "waypoints": [
    { "pointId": 1, "code": "P1", "x": 1.0, "y": 0.0, "yaw": 0.0, "action": "CAPTURE",
      "refs": [ { "ruleId": 14, "kind": "GAUGE", "x": 2.2, "y": 0.1, "yaw": 3.14, "params": {} } ] }
  ]
}
```

| 항목 | 값 | 뜻 |
| --- | --- | --- |
| `kind` | `INSPECTION`(기본) · `RESPONSE` | `RESPONSE` 는 화재 출동. 도착하면 미션을 끝내지 않고 `HOLDING` 으로 기다린다 |
| `waypoints[].action` | `CAPTURE`(기본) · `HOLD` | `HOLD`: 촬영하지 않고 도착만 보고 |
| `waypoints[].refs` | 위치 기준 대상 | 젯봇에만 전달(`goal.refs`) |

- 로봇 종류가 `PATROL` 이면 robot-service 가 미션 앞에 `align START`, 뒤에 `align END` 를 넣는다(F3). inspection-service 는 로봇 종류를 몰라도 된다.
- 응답 · 멱등 · 취소(`POST /internal/missions/{id}/cancel`)는 지금과 같다.

**S2 새 호출**

| 호출 | 요청 → 응답 | 뜻 |
| --- | --- | --- |
| `POST /internal/robots/{id}/actuate` | `{"missionId", "commandId", "kind": "LAUNCH", "count", "params"}` → `{"accepted": true}` | `missionId`는 사건의 `task_id`(누락 시 400). 해당 로봇에서 취소·종료 요청 없이 `HOLDING` 중인 출동만 허용(불일치 시 409 `NOT_READY`). 투척 보정은 별도로 미션 없이 실행한다 |
| `GET /internal/robots/{id}/snapshot` | → JPEG + 헤더 `X-Pose`(x, y, yaw), `X-Camera`(카메라 정보 JSON) | 지금 사진과 그 순간의 위치 |
| `POST /internal/robots/{id}/standoff` | `{"targetX", "targetY", "rangeM", "toleranceM", "max": 8}` → `{"candidates": [{"x", "y", "yaw", "distanceFromRobot"}]}` | 투척 위치 후보. 지도를 가진 robot-service 가 계산한다: 대상에서 사거리만큼 떨어지고, 빈 칸이며, 대상과의 사이에 벽이 없는 자세들. 가까운 순 |
| `POST /internal/missions/{id}/finish` | `{"result": "COMPLETED" \| "FAILED", "reason"}` | `HOLDING` 중인 출동 미션을 끝낸다(제어권 반납) |
| `GET /internal/robots` | → 로봇 목록(지도 · 연결 · 임무 · 비상 정지 · `hasLauncher` 포함) | 화재 출동과 열원 확인에 보낼 로봇 고르기 |

### 4.2 robot-service → inspection-service (S3)

지금처럼 outbox 에 담아 `X-Report-Id` 로 중복 없이 보낸다.

**사건 기록** `POST /internal/tasks/{id}/events` — 종류 추가

| `type` | `detail` | 언제 |
| --- | --- | --- |
| `ALIGNED` / `ALIGN_FAILED` | `{"kind": "START"\|"END"\|"ZONE", "errorXy", "errorYaw", "code"}` | 젯봇 정렬 결과. `END` 의 오차가 복귀 오차 |
| `POSE_CORRECTED` / `POSE_CORRECTION_REJECTED` | `{"ruleId", "deltaXy", "deltaYaw"}` | 대상 기준 보정 |
| `HOLDING` | `{"x", "y", "yaw"}` | 출동 미션이 투척 위치에 도착해 대기 |
| `ACTUATED` / `ACTUATE_FAILED` | `{"commandId", "launched", "code", "reason"}` | 투척 결과 |

**관측** `POST /internal/tasks/{id}/observations` — `meta` 에 `robotKind`, `cameraFrame`, `arrivalErrorXy` 추가(규칙 영역 선택과 근거 기록에 쓴다).

**실시간 감지 (새로)** `POST /internal/detections` — multipart: `meta` + `image`

```json
{ "robotId": 2, "detId": "jb-0192", "kind": "THERMAL", "grade": "EMERGENCY", "value": 0.14, "confidence": 0.9,
  "x": 3.1, "y": 1.8, "poseQuality": 0.7, "missionId": 71, "capturedAt": "2026-11-18T09:12:26Z" }
```

응답 `{"alertId", "incidentId" | null, "duplicate": bool}`. 같은 `detId` 는 하나로 합친다.

### 4.3 analysis-service ↔ inspection-service (S4)

| 호출 | 내용 |
| --- | --- |
| `GET /internal/observations/{id}/image` (있음) | 사진 |
| `GET /internal/observations/{id}/rules` (새로) | `{"robotKind", "cameraFrame", "camera", "rules": [규칙…]}` — 그 관측의 지점에 걸린, 켜져 있는 규칙 |
| `POST /internal/observations/{id}/analysis` (확장) | 지금 내용(`brightness`, `sharpness`, `verdict`, `reasons`, `criteria`)에 `"results": [결과…]` 추가. 없으면 지금과 같게 동작 |

inspection-service 는 결과를 저장하고(D2), 등급에 따라 경고를 만들거나 푼다(F2).

---

## 5. 화면이 부르는 API (gateway)

역할: `A` = ADMIN, `S` = 1 관리자, `M` = 2 매니저, `U` = 3 사용자, `D` = 대시보드(조회만). `GET` 은 지금 규칙대로 모든 역할이 본다(관리자 경로 제외).

### A1 경고

| 메서드 · 경로 | 역할 | 내용 |
| --- | --- | --- |
| `GET /api/alerts?state=OPEN,ACKED&limit=` | 모두 | 경고 목록(등급 · 최근 순) |
| `GET /api/alerts/{id}` | 모두 | 한 건 + 근거 |
| `POST /api/alerts/{id}/ack` | S·M·U | 확인함 `{"comment"}` |
| `POST /api/alerts/{id}/resolve` | S·M | 해제 `{"comment"}` |

### A2 점검 규칙

| 메서드 · 경로 | 역할 | 내용 |
| --- | --- | --- |
| `GET /api/points/{id}/rules` | 모두 | 지점의 규칙과 최근 등급 |
| `GET /api/admin/checkers` | A | 판독기 목록(C3 그대로) |
| `POST /api/admin/points/{id}/rules` · `PUT /api/admin/rules/{id}` · `DELETE /api/admin/rules/{id}` | A | 규칙 만들기 · 고치기 · 지우기. `params` 는 `paramsSchema` 로 검사 |
| `POST /api/admin/rules/test` | A | multipart `image` + `rule` → 결과 한 건(C2). 저장 전에 기준 사진으로 시험한다 |
| `GET /api/observations/{id}/results` | 모두 | 관측의 규칙별 결과(근거 포함) |

### A3 사건 (화재 대응)

| 메서드 · 경로 | 역할 | 내용 |
| --- | --- | --- |
| `GET /api/incidents?state=open` · `GET /api/incidents/{id}` | 모두 | 목록 · 상세(사건 기록, 사진, 대응 로봇, 재판독 결과) |
| `GET /api/incidents/{id}/image?kind=detection\|recheck\|after` | 모두 | 근거 사진 |
| `POST /api/incidents/{id}/approve` | S·M·U·D | 투척 승인(`AWAITING_APPROVAL` 일 때만). 대시보드 계정도 할 수 있다 — 조회 전용의 유일한 예외(상황실 화면의 투척 승인 팝업) |
| `POST /api/incidents/{id}/launch` | S·M | 수동 투척(도착해 있을 때, 모드와 무관) |
| `POST /api/incidents/{id}/dismiss` | S·M·U | 오탐으로 닫기 `{"comment"}` |
| `POST /api/incidents/{id}/resolve` | S·M | 조치 완료로 닫기 |

### A3-1 금지구역 (robot-service)

관리자가 지도에 그려 두는 직사각형이다(공사 중인 구역 등). 실제 장애물이 없어도 로봇은 그 안으로 계획하지도, 들어가지도 않는다.
달리는 도중에 설정해도 1 ~ 2초 안에 경로 검사가 막힘을 보고 다시 계획한다.

| 메서드 · 경로 | 역할 | 내용 |
| --- | --- | --- |
| `GET /api/robots/{id}/zones` | 모두 | `[{"zoneId", "name", "xMin", "yMin", "xMax", "yMax", "createdBy", "createdAt"}]` |
| `POST /api/robots/{id}/zones` | A·S | `{"name"?, "x1", "y1", "x2", "y2"}` — 끌기 시작한 점과 놓은 점(지도 좌표). 한 변 0.2m 미만이면 400, 로봇이 그 안(둘레 0.35m 포함)에 있으면 409 |
| `DELETE /api/robots/{id}/zones/{zoneId}` | A·S | 삭제. 남은 목록을 돌려준다 |

저장은 robot-service DB 의 `keepout_zone`(robot_id, name, x_min, y_min, x_max, y_max, created_by, created_at). 목록은 바뀔 때마다,
그리고 5초마다 `/inspection/keepout` 으로 다시 보낸다(로봇이 다시 떠도 따로 할 일이 없다).
구역이 목적지를 덮으면 그 지점은 `BLOCKED_NO_PATH`(진입 불가)로 끝난다.

### A4 설정

| 메서드 · 경로 | 역할 | 내용 |
| --- | --- | --- |
| `GET /api/settings` | 모두 | `{"launch.mode": "APPROVAL", …}` |
| `PUT /api/settings/{key}` | A·S | 값 바꾸기 `{"value"}`. 감사 로그에 남는다 |

설정 목록은 8장.

### A5 기준 좌표 (마커 · 대상)

| 메서드 · 경로 | 역할 | 내용 |
| --- | --- | --- |
| `GET /api/markers` | 모두 | 마커 목록(번호 · 좌표 · 용도) |
| `POST /api/admin/markers` · `PUT` · `DELETE /api/admin/markers/{id}` | A | 마커 등록. 좌표는 지도에서 찍거나 아래 "재기"로 채운다 |
| `POST /api/admin/references/measure` | A | `{"robotId", "kind": "MARKER" \| "RULE", "id"}` → `{"x", "y", "yaw", "samples", "spread"}` — 터틀봇의 지금 사진과 위치로 대상의 지도 좌표를 잰다(S2 snapshot + C2). 여러 번 불러 평균한다 |

### A6 대시보드 · 로봇

| 메서드 · 경로 | 변경 |
| --- | --- |
| `GET /api/dashboard/overview` | `alerts` 를 경고 표에서 읽는다(모양은 지금 그대로). `incidents`(열린 사건), `launchMode`, 지점별 `grade` 추가 |
| `GET /api/robots` · `/status` | `kind`, `poseQuality`, `docked`, `launcher`(`ready` · `remaining`), `lastClosureError` 추가 |
| `GET /api/robots` · `/api/robots/{id}/status` · 내부 로봇 목록과 상세 | `estop`은 정지를 누른 사람·시각·전송 여부 `{"by", "at", "sent"}` 또는 `null`. `sent`는 마지막 `stop()` 전송이 성공했으면 `true`이고, 처음과 재시작 직후, 전송 실패(연결 끊김 등) 때는 `false`다. 실제 정지 여부를 뜻하지 않는다 |
| `POST /api/robots/{id}/estop` | 즉시 정지 표시 후 재전송 중단과 정지 명령을 시도한다. 전송 실패 시 오류로 답해도 정지를 유지한다. 첫 전송 뒤에는 성공 여부와 관계없이 해제할 때까지 1초마다 다시 보낸다(다시 연결된 직후 등 로봇이 못 받는 경우 대비). 정지 상태로 재시작해도 같다 |
| `POST /api/robots/{id}/estop/release` | 조종 가능 역할만 해제(대시보드 제외). 이미 해제됐어도 성공. `sent`가 `false`면 409, DB 삭제 실패 시 503으로 정지를 유지한다. 동시에 들어온 새 정지가 우선한다 |
| `POST · PUT /api/admin/robots` | `config` 에 2.4 의 항목 |

정지 중에는 새 점검·주행·회전·제어권 획득·투척을 거절한다(HTTP 409). 방향키 조종도 막는다. 취소·종료·제어권 반납·촬영·조회는 가능하다. 예약 점검은 대기열에 남고, 순찰 이어 가기는 기존 30분 이내에 해제되면 다시 시도한다.

**게이트웨이 규칙에 더할 줄** (`application.yml`, 위에서부터 맞는 규칙)

```yaml
- pattern: /api/settings/**
  methods: [PUT]
  roles: [ADMIN, SUPERVISOR]
- pattern: /api/incidents/*/launch
  roles: [SUPERVISOR, MANAGER]
- pattern: /api/incidents/*/resolve
  roles: [SUPERVISOR, MANAGER]
- pattern: /api/alerts/*/resolve
  roles: [SUPERVISOR, MANAGER]
```

나머지는 지금 규칙으로 맞는다(`/api/admin/**` = ADMIN, `GET` = 모두, 변경 = 사용자 역할, 대시보드 계정은 `GET` 만).
라우팅: `/api/alerts/**` · `/api/incidents/**` · `/api/settings/**` · `/api/markers/**` · `/api/admin/rules/**` · `/api/admin/markers/**` · `/api/admin/references/**` · `/api/admin/checkers` → inspection-service.

---

## 6. DB 표

### inspection-service (Flyway V7~)

```sql
-- D1 점검 규칙
CREATE TABLE inspection_rule (
    rule_id     bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    point_id    bigint       NOT NULL REFERENCES inspection_point (point_id),
    name        varchar(100) NOT NULL,
    kind        varchar(30)  NOT NULL,              -- 판독기 종류. 값의 검사는 GET /checkers 로 한다(표에 CHECK 를 두지 않는다)
    params      jsonb        NOT NULL DEFAULT '{}',
    regions     jsonb        NOT NULL DEFAULT '{}', -- {"INSPECTOR":[x0,y0,x1,y1], "PATROL":[...]}
    grading     jsonb        NOT NULL,
    target_x    double precision,                   -- 대상의 지도 좌표(없어도 된다)
    target_y    double precision,
    target_yaw  double precision,
    target_size_m double precision,
    use_as_reference boolean NOT NULL DEFAULT false,
    enabled     boolean      NOT NULL DEFAULT true,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    deleted_at  timestamptz
);
CREATE INDEX idx_rule_point ON inspection_rule (point_id) WHERE deleted_at IS NULL;

-- D2 규칙별 판독 결과. 다시 판독하면 행이 추가된다(가장 최근 행이 현재 값)
CREATE TABLE rule_result (
    result_id       bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    observation_id  bigint       NOT NULL REFERENCES observation (observation_id),
    rule_id         bigint       NOT NULL REFERENCES inspection_rule (rule_id),
    grade           varchar(10)  NOT NULL CHECK (grade IN ('NORMAL', 'WARNING', 'EMERGENCY', 'UNKNOWN')),
    value_num       double precision,
    value_label     varchar(50),
    unit            varchar(20),
    confidence      double precision,
    located         jsonb,
    evidence        jsonb,
    reason          text,
    checker_version varchar(40),
    rule_snapshot   jsonb        NOT NULL,          -- 판독 당시의 규칙(나중에 규칙을 고쳐도 근거가 남는다)
    analyzed_at     timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX idx_result_obs ON rule_result (observation_id, result_id DESC);
CREATE INDEX idx_result_rule ON rule_result (rule_id, result_id DESC);

ALTER TABLE observation ADD COLUMN robot_kind varchar(20), ADD COLUMN camera_frame varchar(10), ADD COLUMN arrival_error_xy double precision;

-- D3 경고
CREATE TABLE alert (
    alert_id    bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type        varchar(40)  NOT NULL,              -- RULE_VIOLATION, FIRE_DETECTED, OBS_UNABLE, TASK_FAILED, ...
    grade       varchar(10)  NOT NULL CHECK (grade IN ('WARNING', 'EMERGENCY')),
    state       varchar(10)  NOT NULL DEFAULT 'OPEN' CHECK (state IN ('OPEN', 'ACKED', 'RESOLVED')),
    dedup_key   varchar(100) NOT NULL,              -- 같은 대상 · 같은 종류를 하나로: 'rule:12', 'incident:5', 'task:68'
    title       varchar(200) NOT NULL,
    detail      text,
    point_id    bigint       REFERENCES inspection_point (point_id),
    x           double precision,
    y           double precision,
    ref_kind    varchar(20)  NOT NULL,              -- observation | task | incident | rule
    ref_id      bigint       NOT NULL,
    task_id     bigint,
    evidence    jsonb        NOT NULL DEFAULT '{}',
    opened_at   timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    acked_by    varchar(50), acked_at timestamptz,
    resolved_by varchar(50), resolved_at timestamptz, -- 자동 해제면 resolved_by = 'SYSTEM'
    comment     text
);
CREATE UNIQUE INDEX uq_alert_open ON alert (dedup_key) WHERE state <> 'RESOLVED';
CREATE INDEX idx_alert_state ON alert (state, grade, opened_at DESC);

-- D4 사건(화재 대응)
CREATE TABLE incident (
    incident_id     bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type            varchar(20)  NOT NULL DEFAULT 'FIRE',
    state           varchar(20)  NOT NULL,          -- F1
    grade           varchar(10)  NOT NULL,
    x               double precision NOT NULL,
    y               double precision NOT NULL,
    pose_quality    double precision,               -- 감지 때 젯봇 위치 신뢰도
    detected_by     bigint       NOT NULL,          -- 로봇 ID
    det_id          varchar(60)  UNIQUE,            -- 감지 중복 판별
    launch_mode     varchar(10)  NOT NULL CHECK (launch_mode IN ('APPROVAL', 'AUTO')),  -- 만들어질 때의 설정
    responder_id    bigint,
    task_id         bigint       REFERENCES inspection_task (task_id),                   -- 출동 작업
    standoff        jsonb,                          -- 고른 투척 위치와 남은 후보
    detection_image text,
    recheck_image   text,
    after_image     text,
    recheck         jsonb,                          -- 도착 후 재판독 결과
    after_check     jsonb,                          -- 투척 후 재판독 결과
    approved_by     varchar(50), approved_at timestamptz,
    closed_by       varchar(50), closed_at timestamptz, close_reason text,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX idx_incident_open ON incident (created_at DESC) WHERE closed_at IS NULL;

CREATE TABLE incident_event (                       -- 추가만 한다
    event_id    bigint       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    incident_id bigint       NOT NULL REFERENCES incident (incident_id),
    source      varchar(10)  NOT NULL CHECK (source IN ('USER', 'ROBOT', 'SYSTEM')),
    type        varchar(40)  NOT NULL,
    detail      jsonb        NOT NULL DEFAULT '{}',
    actor       varchar(50),
    occurred_at timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX idx_incident_event ON incident_event (incident_id, event_id);

ALTER TABLE inspection_task ADD COLUMN kind varchar(20) NOT NULL DEFAULT 'INSPECTION', ADD COLUMN incident_id bigint REFERENCES incident (incident_id);

-- D5 마커
CREATE TABLE reference_marker (
    marker_id   integer      PRIMARY KEY,           -- ArUco 번호
    purpose     varchar(10)  NOT NULL CHECK (purpose IN ('DOCK', 'ZONE')),
    dictionary  varchar(30)  NOT NULL DEFAULT 'DICT_4X4_50',
    size_m      double precision NOT NULL,
    x           double precision NOT NULL,
    y           double precision NOT NULL,
    z           double precision NOT NULL DEFAULT 0,
    yaw         double precision NOT NULL,          -- 마커가 바라보는 방향
    dock_x      double precision, dock_y double precision, dock_yaw double precision,  -- 로봇이 설 자리(DOCK)
    updated_at  timestamptz  NOT NULL DEFAULT now()
);

-- D6 설정
CREATE TABLE app_setting (
    key         varchar(60)  PRIMARY KEY,
    value       jsonb        NOT NULL,
    updated_by  varchar(50),
    updated_at  timestamptz  NOT NULL DEFAULT now()
);
```

### robot-service (Flyway V2)

```sql
-- D7
ALTER TABLE mission ADD COLUMN kind varchar(20) NOT NULL DEFAULT 'INSPECTION';
-- state 에 HOLDING 추가(표에 CHECK 가 없어 표 변경은 없다)
CREATE TABLE actuator_command (                     -- 투척 명령: 한 번만 실행
    command_id  varchar(60)  PRIMARY KEY,
    robot_id    bigint       NOT NULL REFERENCES robot (robot_id),
    mission_id  bigint,
    kind        varchar(20)  NOT NULL,
    request     jsonb        NOT NULL,
    state       varchar(10)  NOT NULL,              -- SENT ACCEPTED DONE FAILED
    result      jsonb,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now()
);
```

### robot-service (Flyway V7)

`robot_estop`은 로봇별 마지막 정지 한 건(`robot_id` 기본 키, `stopped_by`, `stopped_at`)을 해제할 때까지 보관한다. 시작할 때 읽지 못하면 서비스를 시작하지 않는다. 저장 실패 시 메모리 정지를 유지하고 저장을 다시 시도한다.

로봇 종류(`kind`)는 `robot.config` 에 둔다(표 변경 없음). analysis-service 는 표 변경이 없다(규칙은 inspection-service 가 갖는다).

---

## 7. 상태 흐름

### F1 사건

```
            ┌──────────────────────────── DISMISSED (오탐: 사람이 닫음 · 재판독이 정상)
            │
DETECTED ─▶ DISPATCHED ─▶ ARRIVED ─▶ [재판독] ─┬─ AUTO, 자동 투척 조건 충족 ───▶ LAUNCHING ─▶ LAUNCHED ─▶ RESOLVED
                │                              ├─ 승인 필요 ▶ AWAITING_APPROVAL ─ 승인 ─▶ ┘            │
                └─ 갈 수 없음 · 로봇 없음 ─▶ FAILED ◀── 투척 실패 ───────────────────────────────────────┘
```

| 전이 | 누가 | 조건 · 하는 일 |
| --- | --- | --- |
| → `DETECTED` | 감지 보고(S3) | 등급이 비상일 때만 사건을 만든다. 열린 사건이 `incident.merge_radius_m` 안에 있으면 새로 만들지 않고 그 사건에 붙인다. 경고 `FIRE_DETECTED` 를 연다 |
| `DETECTED` → `DISPATCHED` | 서버(자동) | 같은 지도에서 활성화·연결된 ROSBRIDGE 로봇 중 `hasLauncher=true`인 대응 로봇 고르기 → 정지 중이면 `ESTOP_HELD`를 한 번 기록하고 같은 로봇의 해제(`ESTOP_RELEASED`)까지 대기(출동 제한 120초에서 제외) → 점검 중이면 그 작업 취소 요청 → 투척 위치 후보 받기(S2 standoff) → 출동 미션(`RESPONSE`) |
| `DISPATCHED` → `ARRIVED` | 로봇 보고 `HOLDING` | `BLOCKED_NO_PATH` 면 다음 후보로 다시 보낸다. 후보가 없으면 `FAILED` |
| `ARRIVED` · `AWAITING_APPROVAL` → `FAILED` | 서버 | 출동 작업이 끝났으면 재판독·오탐 처리·승인 알림보다 먼저 실패 처리한다. 끝난 작업의 승인은 409로 거절한다 |
| `ARRIVED` → 재판독 | 서버 | 사진 받기(S2 snapshot) → 즉시 판독(C2, `THERMAL`). 안 보이면 `launch.search_steps` 번까지 다시 본다. **열원은 보이는데 조준 범위 밖이면**(로봇의 도착 방향 허용 오차 8.6° 가 조준 범위보다 크다) 그 각도만큼 제자리에서 돌리고(`POST /internal/missions/{id}/aim`, 오도메트리로 확인하며 회전) 다시 본다 — 최대 3번 |
| 재판독 → `LAUNCHING` | 서버 | **모드 `AUTO`**: 재판독이 비상이고, 사진으로 확인한 조준 오차가 `launch.aim_tolerance_deg` 안이면 투척 명령(S2 actuate). 실물 · 모의 · 시뮬레이션 모두 같은 조건이다. 정상은 오탐으로 닫고, 그 밖에 조건을 못 채우면 `AWAITING_APPROVAL` 로 넘긴다 |
| 재판독 → `AWAITING_APPROVAL` | 서버 | `APPROVAL` 모드이거나 `AUTO`에서 승인이 필요하면 재판독 결과와 사진을 붙여 승인 요청. `launch.approval_remind_sec` 마다 다시 알린다 |
| `AWAITING_APPROVAL` → `LAUNCHING` | 사용자(A3 approve) | 투척 명령 |
| 재판독 → `DISMISSED` | 서버 | `launch.search_steps` 번을 다 봐도 정상(열원 없음)이면 오탐으로 닫는다 |
| `LAUNCHING` → 투척 후 판독 | 로봇 보고 `ACTUATED` | 투척 후 한 번 더 판독해 `after_check` 에 남긴다. 정상이면 `RESOLVED` |
| → `MONITORING` | 서버 | **투척 후에도 열원이 보이면 대응 로봇(터틀봇)이 그 자리에 머물며 계속 감시한다.** `incident.monitor_interval_sec` 마다 다시 찍어 판독하고 가장 최근 사진 · 결과를 남긴다(등급이 바뀌면 사건 기록). 로봇은 풀어 주지 않는다. 다시 쏘려면 수동 투척 |
| `MONITORING` → `RESOLVED` | 서버 또는 사용자 | 연속 `incident.monitor_clear_count` 회 정상이면 열원이 사라진 것으로 보고 자동으로 닫는다. 그 밖에는 사람이 닫을 때까지 감시를 계속한다 |
| `MONITORING` → `LAUNCHED` | 서버 | 대응 로봇이 자리를 떠나면(비상 정지 등) 감시가 끊겼음을 알리고 사람의 확인을 기다린다 |
| → `FAILED` | 서버 | 갈 수 없음 · 로봇 없음 · 투척 실패(`ACTUATE_FAILED`). 경고는 열린 채로 둔다 |
| 닫힌 뒤 → 새 사건 | 감지 보고(S3) | **닫는 것은 기록을 닫는 것이지 실제 상황의 종료가 아니다.** 사건을 닫은 뒤 `incident.reopen_grace_sec` 가 지나도 같은 감지(`detId`)가 계속 오면 새 사건으로 다시 연다(`REOPENED`, 이전 사건 번호를 남긴다). 그래서 robot-service 는 같은 감지도 15초마다 다시 넘긴다 |
| 닫힐 때 | 서버 | 출동 미션 끝내기(S2 finish) → 그 로봇의 밀린 예약이 이어진다 |
| 닫힌 뒤 → 순찰 이어 가기 | 서버 | 출동 때문에 멈춘 점검 작업(`PREEMPTED`)이 있으면, 로봇이 한가해진 뒤 그 작업의 남은 지점(관측이 없는 지점)으로 새 점검 작업을 만든다(`PATROL_RESUMED`, 설정 `patrol.resume`) |

**열원 확인(사건 종류 `HEAT`):** 감지 보고의 등급이 경고(과열)면 같은 흐름을 투척 없이 탄다. 그 자리(`incident.merge_radius_m` 안)에 열린 열원 경고(`HEAT_WARNING`)가 있으면 이미 확인한 열원이라 사건을 만들지 않는다.

| 전이 | 누가 | 조건 · 하는 일 |
| --- | --- | --- |
| → `DETECTED` | 감지 보고(S3) · 순찰 감시 | 사건 종류 `HEAT`, 경고는 아직 열지 않는다 |
| `DETECTED` → `DISPATCHED` → `ARRIVED` | 서버 · 로봇 | 화재와 같다. 다만 서는 거리는 `heat.check_distance_m` |
| `ARRIVED` → 확인 | 서버 | 2초 간격으로 `heat.check_looks` 번 찍어 판독(`HEAT_CHECKED`). 가장 많이 나온 등급(같으면 높은 쪽), 비상이 두 번이면 바로 비상 |
| 확인 → `RESOLVED` | 서버 | 과열(경고): 사진과 함께 열원 경고 `HEAT_WARNING`(사건으로 이어짐)을 연다 |
| 확인 → `DISMISSED` | 서버 | 정상 · 판을 못 찾음: 경고 없이 기록만 남긴다 |
| 확인 → 화재 | 서버 | 비상: 사건 종류를 `FIRE` 로 바꾸고(`ESCALATED`) 비상 경고를 연 뒤 `ARRIVED` 재판독부터 화재 흐름을 이어 간다 |
| 열원 경고 해제 | 순찰 감시 | 다음 순찰에서 그 자리가 연속으로 정상으로 보이면 푼다 |

**순찰 감시(시뮬레이션 · 젯봇이 붙기 전):** 점검 작업이 `RUNNING` 인 동안 inspection-service `PatrolWatchService` 가 1.5초마다 로봇 사진(S2 snapshot, 헤더 `X-Pose`)을 `detect.thermal` 로 판독한다. 판이 사진 가로의 `patrol.watch_min_width` 보다 작으면 넘기고, 같은 등급이 `patrol.watch_confirm` 번 연속이면 판의 방향(`camera.hfov_deg`) · 로봇 위치로 지도에서 그 방향의 벽을 찾아(`POST /internal/robots/{id}/raycast`, 벽에서 로봇 쪽으로 0.1m 당긴 자리) 감지 보고와 같은 길로 넣는다(`detId` = `watch-{로봇}-{등급}-{0.5m 격자}`).
직전 사진보다 약 6° 넘게 돈 사진은 쓰지 않는다(사진이 위치보다 늦게 와서 방향이 어긋난다).

**화재 위치 다시 재기(출동 전):** 감지한 로봇이 순찰을 멈추면, 출동 위치를 계산하기 전에 inspection-service `IncidentService.locate` 가 멈춘 채로 다시 본다. 판이 사진 가운데(`launch.aim_tolerance_deg` 안)에 오도록 제자리에서 돌고(`POST /internal/robots/{id}/turn` `{deltaDeg}`, 미션이 없을 때만 · 판이 안 보이면 감지 자리 쪽 → 왼쪽 20° → 오른쪽 20°), 그 방향의 지도 벽으로 열원 자리를 고친다. 같은 방향의 라이다 거리(`GET /internal/robots/{id}/range?angleDeg=`, ±1.5° 중앙값)와 지도 벽까지 거리의 차이를 사거리 보정(`LOCATED.rangeAdjustM`, ±0.4m 안일 때만)으로 남겨 투척 위치 후보의 사거리에 더한다 — 지도 · 위치 추정 오차와 상관없이 실제 벽에서 `launch.range_m` + 0.1m 에 선다. 사건 기록: `LOCATE_TURNED` · `LOCATED` · `LOCATE_SKIPPED`.

**투척 위치 후보의 정면:** robot-service `Standoff` 가 대상 둘레 0.4m 안의 지도 벽 칸으로 벽의 방향(주성분)을 구해 그 수직을 정면으로 본다(벽 칸이 모자라면 설 수 있는 방향들의 평균). 순서는 사거리가 정확한 것 → 정면에서 벗어난 각도(10° 단위) → 로봇에 가까운 것.

**도착 후 조준:** ① 판을 사진 가운데(`launch.aim_tolerance_deg` 안)에 맞추고(`AIM_CORRECTED`) ② 판 방향 라이다 거리를 재서 `launch.range_m` + 0.1m 와 3cm 넘게 다르면 앞뒤로 곧게 움직인다(`POST /internal/missions/{id}/advance` `{deltaM}`, 최대 2번, `DISTANCE_CORRECTED` — 주행의 도착 허용 오차 0.12m 때문) ③ 투척 기구가 카메라 옆에 달린 만큼(atan(`launch.offset_lateral_m` / `launch.range_m`)) 정해진 각도로 돈 뒤(`AIM_OFFSET`) ④ 사진으로 확인한다: 판이 사진 끝에 잘렸으면 잘리지 않은 쪽 끝과 ①에서 잰 판 폭으로 가운데를 계산하고, 기구 방향에서 1° 넘게 벗어나면 다시 돈다(최대 2번, `AIM_OFFSET_CORRECTED`). 제자리 회전 · 직진은 멈춘 뒤 0.4초 기다려 관성으로 더 움직인 만큼까지 재서 돌려준다. 마지막 투척 방향 오차와 조준 판정을 `incident.recheck`에 저장하며, 승인 화면은 이 값을 표시하고 사진에서 오차를 확인하지 못했을 때는 ‘사진으로 확인 못 함’으로 표시한다.

**도착 후 판이 안 보일 때:** 두 번 본 뒤 왼쪽 15° → 오른쪽 15° 로 돌려 찾는다(`SEARCH_TURNED`). 그래도 못 찾거나 조준 범위 밖이면 승인 요청 사유에 "주의: … 승인하면 지금 방향으로 던짐"을 붙인다(자동 모드는 던지지 않는다).

화재와 열원 확인 모두 투척 기구가 필요하다. 자동 선택은 비상 정지 중에도 `hasLauncher=true`인 로봇만 후보로 삼는다. 설정이나 사건에 지정됐거나 이미 해제를 기다리던 로봇은 미확인(`null`)이어도 비상 정지 해제를 기다린다. 대기 중이나 해제 뒤에 기구가 없다고 확인되면(`false`) 임시 선택만 풀고 설정·사건 지정은 유지한다. 출동 가능한 로봇이 없으면 일반 대기(`DISPATCH_HELD`)로 두고 제한 시간을 넘기면 실패로 끝낸다. 출동 목표를 보내기 직전에도 해당 어댑터의 기구 확인 여부를 검사한다.

사건이 열려 있는 동안 대응 로봇의 예약 회차는 실행 버퍼에서 기다린다.

**두 로봇의 역할:** 터틀봇은 투척 로봇이다 — 열원 지역에 가서 투척하고, 열원이 남아 있으면 그 지역을 계속 감시한다. 젯봇은 그동안 다른 지역의 순찰을 계속한다(사건에 묶이는 것은 대응 로봇뿐이다). 젯봇은 지금 시뮬레이션에 없다.

### F2 경고

| 사건 | 처리 |
| --- | --- |
| 규칙 결과가 `WARNING` · `EMERGENCY` | `dedup_key = rule:{ruleId}` 로 열거나, 이미 열려 있으면 등급 · 근거를 고친다 |
| 같은 규칙의 다음 결과가 `NORMAL` | 자동 해제(`resolved_by = SYSTEM`) |
| 결과가 `UNKNOWN` | 열린 경고는 그대로 둔다(정상 확인이 아니다). 새 경고는 만들지 않고 지점이 "확인 필요"로 보인다 |
| 사람이 관측을 "정상"으로 판정 | 그 관측에서 나온 경고를 해제한다. "이상"이면 `EMERGENCY` 로 올린다 |
| 확인 불가 관측 · 재촬영 후보 · 실패한 작업 | 경고 표에 넣지 않고 그때그때 계산한다(`DashboardController`). 재촬영 후보 · 확인 불가는 '재확인'(지점마다 가장 최근 관측이 문제일 때 한 줄, 비상구 막힘은 `EXIT_BLOCKED` 가 맡음), 작업 실패 · 중단은 '로봇·서버'로 묶어 보인다(실행 안내 RUNNING.md '경고 세 묶음') |
| 사건 | `FIRE_DETECTED`(`EMERGENCY`). 사건이 닫히면 같이 해제 |

지점의 등급 = 그 지점 규칙들의 가장 최근 결과 가운데 가장 나쁜 것. 사람 판정이 있으면 그것이 우선한다.

### F3 젯봇 작업 한 번 (robot-service 가 미션에 끼워 넣는다)

| 순서 | 명령 | 실패하면 |
| --- | --- | --- |
| 1 | `align START` | 미션 실패(`PREFLIGHT_FAILED`, 사유 `MARKER_NOT_FOUND`) — 출발하지 않는다 |
| 2 | 지점마다 `goal`(+ `refs`) → 촬영 → 보고 | 지점 하나의 실패는 지금처럼 "확인 불가"로 기록하고 다음 지점으로. `POSE_UNCERTAIN` 이면 남은 지점을 건너뛰고 3으로 |
| 3 | `align END` | 사건 기록 `ALIGN_FAILED` + 경고(`WARNING`, "젯봇 복귀 실패 — 위치 확인 필요") |
| 4 | 복귀 오차 기록 | `ALIGNED(kind=END)` 의 오차를 작업에 남긴다. `patrol.closure_warn_m` 을 넘으면 경고 |

순찰 중 감지(`/patrol/detection`)는 이 순서와 무관하게 언제든 온다.

### F4 두 로봇의 조정 (서버)

두 로봇이 한 지도에서 움직일 때 일을 나누는 방식이다.

| 층 | 하는 일 | 어디서 |
| --- | --- | --- |
| 임무 계획 | 누가 · 언제 · 어디로, 순서와 우선순위, **두 로봇 사이의 조정** | 서버 |
| 경로 계획 | 목적지까지의 길, 장애물 우회(터틀봇: Nav2 가 비용 지도로 경로를 다시 짠다) | 로봇 |
| 제어 | 속도 명령, 정지, 워치독 | 로봇 |

서버는 목적지만 보내고(목표 계약), 길과 조종은 로봇이 맡는다. 실시간 장애물은 로봇 센서만 알고, 반응이 통신 지연을 기다릴 수 없기 때문이다.
로봇은 서로의 계획을 모르고, 젯봇은 라이다가 없어 터틀봇을 피하기 어렵다. 그래서 두 로봇 사이의 조정은 서버가 한다.

| 조정 | 방식 |
| --- | --- |
| 자리 예약 | 점검 지점 · 투척 위치 · 대기 구역 · 좁은 통로(구역으로 등록)를 한 번에 한 로봇만 차지한다. 목표를 보내기 전에 예약하고, 못 하면 그 로봇의 대기열에서 기다린다(지금의 예약 실행 버퍼와 같은 방식, 대기 사유 "다른 로봇이 사용 중") |
| 우선순위 | 화재 출동(`RESPONSE`) > 점검 · 순찰. 출동 경로의 구역을 먼저 예약하고, 그 구역에 있는 다른 로봇은 비켜 설 자리(구역마다 등록)로 보낸다 |
| 간격 유지 | 서버는 두 로봇의 지도 위 위치를 받고 있다. 거리가 `fleet.min_separation_m` 아래로 가까워지면 우선순위가 낮은 쪽의 목표를 멈추고(`goal_cancel`), 멀어지면 같은 목표를 다시 보낸다 |

- 표: `zone`(이름 · 다각형 · 비켜 설 자리), `zone_lease`(구역 · 로봇 · 작업 · 시각). 설정: `fleet.min_separation_m`.
- 터틀봇 한 대만 쓰는 지금의 시뮬레이션 구현에는 넣지 않았다. 젯봇이 붙을 때(구현 묶음 9) 함께 만든다.

---

## 8. 설정으로 열어 둔 것

정해지지 않은 항목은 모두 여기의 설정 자리로 받는다. 값이 정해지면 화면에서 넣는다(코드 변경 없음).

| 미정 항목 | 받는 자리 | 기본값(임시) |
| --- | --- | --- |
| 투척 모드 | 설정 `launch.mode` | `APPROVAL` |
| 투척 사거리 · 허용 범위 | 설정 `launch.range_m`, `launch.range_tolerance_m` | 1.0, 0.2 |
| 좌우 조준 범위 | 설정 `launch.aim_tolerance_deg` | 5 |
| 투척 기구가 카메라 옆에 달린 거리(왼쪽 +) | 설정 `launch.offset_lateral_m` | 0 |
| 한 번에 쏘는 수 · 기구 추가 값 | 설정 `launch.count`, `launch.params` | 1, `{}` |
| 도착 후 찾기 횟수 · 회전 각 | 설정 `launch.search_steps`, `launch.search_step_deg` | 4, 20 |
| 승인 재알림 간격 | 설정 `launch.approval_remind_sec` | 30 |
| 출동시킬 로봇 | 설정 `incident.responder_robot_id`(비우면 투척 기구가 확인된 로봇 중 한가한 로봇 우선. 설정이나 사건에 지정된 로봇은 기구가 없어도 다른 로봇으로 대체하지 않음) | 비움 |
| 가까운 감지를 한 사건으로 묶는 거리 | 설정 `incident.merge_radius_m` | 1.0 |
| 투척 뒤 현장 감시 간격 · 종료 기준 | 설정 `incident.monitor_interval_sec`, `incident.monitor_clear_count` | 10, 2 |
| 닫은 뒤에도 감지가 계속될 때 다시 여는 유예 | 설정 `incident.reopen_grace_sec` | 60 |
| 지도에 제어기 방향(주황 실선) 표시 | 설정 `display.control_direction`(관제 지도 · 대시보드 지도) | `false`(숨김) |
| 열화상 사진의 색상표 · 온도 범위 · 열원 기준 | 감지 설정 `detect.thermal`(= `THERMAL` 규칙의 `params` · `grading`) | `rainbow`, 15~300°C(로그 눈금), 80°C 이상이 뜨거운 곳, 넓이 0.2% 이상 경고 · 3% 이상 비상 |
| 순찰 감시(점검 중 1.5초마다 열화상 판독) 켜기 · 판이 이보다 작으면 판단 안 함 · 연속 횟수 | 설정 `patrol.watch`, `patrol.watch_min_width`, `patrol.watch_confirm` | `true`, 0.08(사진 가로 비율), 2 |
| 사건이 끝난 뒤 멈춘 순찰을 남은 지점부터 이어 가기 | 설정 `patrol.resume` | `true` |
| 열원(과열) 확인 거리 · 찍어 보는 횟수 | 설정 `heat.check_distance_m`, `heat.check_looks` | 1.0, 3 |
| 감지 보고에 필요한 연속 프레임 수 | 설정 `detect.report_frames` | 5 |
| 계기판 · 표시등의 실제 대상, 눈금 · 색 | 규칙의 `params` | — (규칙을 만들 때 입력) |
| 등급 기준 값 | 규칙의 `grading` | — |
| 로봇별 기대 영역 | 규칙의 `regions` | 사진 전체 |
| 새 판독 종류 | 판독기 파일 추가 → `GET /checkers` | — |
| 대기 구역 위치, 마커 번호 · 크기 · 높이 | 마커 표(D5) | — |
| 정렬 구역 추가(1~2곳) | 마커 표에 `ZONE` 행 추가 | 없음 |
| 위치 기준으로 쓸 대상 | 규칙의 `target` · `use_as_reference` | 꺼짐 |
| 대상 기준 보정 한도 | 설정 `patrol.max_correction_m` | 0.5 |
| 복귀 오차 경고 기준 | 설정 `patrol.closure_warn_m` | 0.3 |
| 젯봇 도착 허용 오차, 카메라 화각 · 높이 | 로봇 설정 `arrival`, `camera` | 실측 뒤 입력 |
| 두 로봇 사이 최소 간격 | 설정 `fleet.min_separation_m` | 0.8 |
| 디바이스 쪽 토픽 이름 | 로봇 설정 `topics`, 브리지 파라미터 | 2장의 이름 |
| 투척 기구의 시리얼 형식 | `launcher_bridge.py` 파라미터 | 2.2 의 줄 형식 |
| 현업용 열화상 카메라 | 로봇 설정 `camera.frame = THERMAL` | `RGB` |
| ROS 2 배포판 | 이미지 빌드 인자 `ROS_DISTRO`(compose.yaml) | `jazzy` |

---

## 9. 화면

| 화면 | 더하는 것 | 쓰는 API |
| --- | --- | --- |
| 관리자 · 점검 지점 | 규칙 목록과 편집(폼은 `paramsSchema` 로 그린다), 기준 사진 위 영역 지정, 규칙 시험, 대상 좌표(지도에서 찍기 · 재기) | A2 · A5 |
| 관리자 · 로봇 | 종류 · 허용 오차 · 카메라 · 토픽 | A6 |
| 관리자 · 설정(새 메뉴) | 8장의 설정, 마커 | A4 · A5 |
| 사용자 · 관측 상세 | 규칙별 등급과 근거 겹쳐 보기 | A2 |
| 사용자 · 사건(새 메뉴) | 목록 · 상세, 승인 · 수동 투척 · 닫기 | A3 |
| 사용자 · 경고(새 메뉴) | 목록, 확인 · 해제 | A1 |
| 사용자 · 관제 | 승인 대기 사건 띠(지금의 지연 안내 자리), 젯봇 표시 | A3 · A6 |
| 대시보드 | 사건 패널, 사건 상세(`Ref` 에 `incident` 추가), 지점 핀 등급 색, 머리줄에 투척 모드, 지도에 젯봇 · 화재 위치 | A6 · A1 · A3 |

대시보드는 조회만 한다. 단 **투척 승인은 대시보드에서도 한다**(투척 승인 팝업). 경고 확인 · 해제, 사건 닫기는 사용자 화면에서 한다.

**팝업 두 가지** (사용자 영역의 모든 화면과 대시보드에 뜬다)

| 팝업 | 뜨는 조건 | 내용 | 우선순위 |
| --- | --- | --- | --- |
| 투척 승인(`LaunchDialog`) | 사건이 `AWAITING_APPROVAL`(로봇이 투척 위치에 도착) | 대응 로봇의 실시간 카메라, 도착 후 재판독 결과(등급 · 열원 비율 · 조준), **투척 승인** 단추. "나중에"로 닫으면 30초 뒤 다시 뜬다 | 위 |
| 비상(`EmergencyDialog`) | 등급이 비상인 열린 경고(화재 감지, 규칙 판독 비상 등). 경고(주황)는 띄우지 않는다 | 제목 · 위치 · 시각, **확인** 단추(눌러야 닫힌다) | 아래 |

---

## 10. 구현 작업 목록

인터페이스가 정해졌으므로 아래 순서로 구현한다. 각 묶음은 앞 묶음만 있으면 시뮬레이션에서 끝까지 시험할 수 있다. 실물이 있어야 하는 것은 맨 뒤에 모았다.

| 묶음 | 작업 | 인터페이스 | 실물 필요 |
| --- | --- | --- | --- |
| 1 공용 | 설정 표와 API, 경고 표와 API, 대시보드가 경고 표를 읽게 | D3 · D6 · A1 · A4 · A6 | 아니오 |
| 2 판독 틀 | 판독기 인터페이스, 등급 공통 코드, `/check` · `/checkers`, 작업 큐 확장 | C1~C5 · S4 | 아니오 |
| 3 규칙 | 규칙 표 · 결과 표, 관리자 편집 화면, 결과 저장 → 경고 | D1 · D2 · A2 · F2 | 아니오 |
| 4 판독기 | `LAMP` · `GAUGE` → `THERMAL` → `OBJECT` · `MARKER`, 시뮬레이션 월드에 대상 추가, `target.sh` | C5 | 아니오 |
| 5 화면 | 관측 상세의 등급 · 근거, 경고 메뉴, 대시보드 등급 색 | A1 · A2 · A6 | 아니오 |
| 6 투척 계약 | 토픽 · `actuate` · 명령 표, `mock_launcher.py`, `launcher_bridge.py` | R3 · S2 · D7 | 아니오(모의) |
| 7 사건 | 사건 표 · 상태 흐름, 감지 받기, 출동 미션(`RESPONSE` · `HOLD`), 투척 위치 후보, 가로채기, 두 모드 | D4 · S1~S3 · F1 · A3 | 아니오 |
| 8 사건 화면 · 시험 | 사건 메뉴 · 승인, 대시보드 사건 패널, `fire.sh`, 전 구간 시험(E2E) 추가 | A3 · A6 | 아니오 |
| 9 젯봇 노드 | `ros/patrol`: 정렬, 오도메트리, 목표 브리지, 대상 기준 보정, 실시간 감지. 미션 앞뒤 정렬(F3), 마커 표 · 재기 | R1 · R2 · R4 · R5 · D5 · A5 · F3 | 녹화 영상(rosbag)으로 개발, 확인은 실물 |
| 10 실물 연결 | 터틀봇 실기 + 투척 기구, 젯봇 실기 연결(토픽 이름 · 시리얼 형식 맞추기) | R6 · J1 | **예** |

묶음 1~8 은 시나리오 2 전체와 시나리오 1 의 서버 · 화면 전부다. 실물 없이 완성하고 전 구간 시험으로 확인한다.

## 11. 구현 후 작업 (실측)

장비와 구현이 있어야 할 수 있는 일이다. 계획 단계의 범위가 아니며, 결과는 8장의 설정값으로 들어간다.

| 실측 | 결과가 들어갈 곳 |
| --- | --- |
| 젯봇 정렬 정확도, 마커가 보이는 거리 | 마커 크기(D5), 대기 구역 위치 |
| 젯봇 복귀 오차(대상 기준 보정을 켰을 때 · 껐을 때) | `patrol.closure_warn_m`, 계획 하나의 길이, 정렬 구역 추가 여부 |
| 젯봇 도착 정확도 | 로봇 설정 `arrival`, 규칙 `regions.PATROL` 의 여유 |
| Jetson Nano 처리 속도 | 영상 해상도, `detect.report_frames` |
| 스테레오 거리 오차 | 화재 좌표의 신뢰 범위, `incident.merge_radius_m` |
| 투척 사거리 · 좌우 편차 | `launch.range_m`, `launch.range_tolerance_m`, `launch.aim_tolerance_deg` |
| 판독기별 오판 비율(실제 대상 · 실제 조명) | 규칙의 `params` · `grading`, 필요하면 판독기를 모델로 교체 |
| 터틀봇 카메라로 마커 · 대상 좌표 재기의 편차 | 재기 횟수, 지도에서 직접 찍기로 대체할지 |

### 지도 이름표

로봇 목록과 상세의 `hasLauncher`는 기구 설정이 없는 실물(`physical=true`)이면 어댑터 유무나 기구 상태 수신과 관계없이 `false`다. 그 외에는 어댑터가 없으면 `null`, 어댑터가 있고 `launcher`가 `arduino` 또는 `mock`이면 `true`다. 나머지는 현재 어댑터가 유효한 `actuator_state`를 처음 받기 전까지 `null`, 받은 뒤에는 `true`다. `ready=false`도 유효한 상태다. 응답이 끊기거나 재연결해도 수신 이력은 유지되며, 어댑터가 새로 만들어지면 다시 확인한다. 구독만으로도 나타나는 토픽 이름은 판단에 쓰지 않는다.

로봇 목록은 설정의 `map`(최대 64자)과 `physical`(실물 여부)을 제공한다. 시뮬레이션의 site·reference 지도는 모두 `sim`, Waffle Pi의 현재 지도는 `old_map`이다. 다시 스캔해 좌표 기준이 달라지면 새 이름을 지정한다.
로봇 설정의 `physical`은 실물 여부를 표시하고 서버 자동 회전(진입 불가 사진 촬영 전 회전과 조준) 방식도 정한다. 불리언 `true`이면 전 방향 라이다로 확인한 뒤 돌고, 그 외에는 바로 돈다. 확인 후 회전을 시뮬레이션에서 시험하려면 `tb3-sim`의 **실물 로봇** 스위치를 잠깐 켠다. 사용자 방향키 조종은 워치독을 통해 동작한다.

점검 지점에는 지도가 필수다. 점검 요청과 예약은 로봇과 모든 지점의 지도가 같아야 한다. 사건은 감지 당시 지도, 위치 경고는 지점 또는 사건 지도를 사용한다. 사건 병합·출동·열원 경고 해제는 같은 지도로 제한한다. 지도를 확인할 수 없는 출동은 보류한다.
