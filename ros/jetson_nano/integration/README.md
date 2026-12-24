# 통합 웹에 JetBot Nano 넣기: 바뀌는 것 · 백업 · 되돌리기

2026-12-24 기준 방법만 정리한다. 통합 웹(팀 서버)에는 아직 아무것도 넣지 않았다.

## 지금 차이(12-24 읽기만 해서 비교)

| 항목 | 팀 서버 | 개인 웹(노트북) |
|---|---|---|
| Waffle Pi 설정(`robotdb.robot`, code `waffle-pi`) | 같음 | 같음 |
| 점검 지점 T1 · T2 · W1, 꺼진 OLD-P5~P7 · W2 · W3 | 같음 | 같음 |
| 점검 지점 OLD-M26~M30 | **없음** | 있음(12-24 동시 점검 3바퀴에 씀) |
| JetBot Nano 로봇 줄 | 없음 | 있음 |
| 웹 코드 커밋 `51c1df3`(다른 로봇 금지구역 · 경로 예약 · 지도 표시) | 없음 | 있음 |

## 1. 넣으면 바뀌는 것

| 곳 | 바뀌는 것 |
|---|---|
| robot-service `KeepoutService.java` | `keepoutForOthers` 로봇(Nano)의 몸체와 카메라 장애물을 다른 로봇(TurtleBot)에게 금지구역으로 보낸다(0.3초마다 다시 보냄) |
| robot-service `MissionService.java` | 같은 지도 경로 예약: Nano 목표가 다른 로봇 경로와 0.6 m 안으로 겹치면 최대 60초 보류. 목적지에 다른 로봇이 서 있으면 최대 3분 대기(Nano 는 대기하지 않고 가는 길에 비킨다) |
| 화면 `Monitor.tsx` · `panels.tsx` · `styles.css` | 지도에 다른 로봇 위치와 계획 경로(보라 점선), Nano 그림 |
| `inspectiondb.inspection_point` | OLD-M26~M30 다섯 줄 추가 → `01_old_map_m_points.sql` |
| `robotdb.robot` | `jetbot-nano` 한 줄 추가(rosbridge `ws://<노트북 IP>:9090`, 영상 `:8081`) → `02_nano_robot.sql` |
| TurtleBot `robot/src/nav2_goal_bridge.py` | 이 브랜치 버전(다른 로봇 장애물 받기, 가는 길이 막히면 최대 60초 기다린 뒤 다시 출발) |
| 노트북 | `ros/jetson_nano/patrol_bridge.sh --execute` 가 켜져 있어야 한다 |
| Nano | 바뀌는 것 없음 |

주의
- 같은 TurtleBot 에 금지구역을 보내는 서버가 둘이면 서로 덮어쓴다. 통합 웹으로 옮기면 다른 서버(개인 웹)는 TurtleBot 연결을 끊는다.
- Nano 로봇 줄의 주소는 노트북 IP 다. 노트북 IP 가 바뀌면 `robot.config` 의 `rosbridgeUrl` · `videoUrl` 을 고친다.
- TurtleBot 프로그램은 한 번만 켠다. 두 번 켜면 모터 보드를 두 프로그램이 잡아 움직이지 않는다(`pgrep -af "ros2 launch"` 로 하나인지 확인).

## 2. 넣기 전 백업

서버에서(`<db>` = DB 컨테이너 이름, 예 `tp3-db-1`):
```bash
mkdir -p backup
git -C <배포 폴더> log -1 --format=%H > backup/web-commit-$(date +%Y%m%d-%H%M).txt
docker exec <db> pg_dumpall -U postgres > backup/all-$(date +%Y%m%d-%H%M).sql
docker exec <db> pg_dump -U postgres -d robotdb -t robot -t keepout_zone > backup/robot-$(date +%Y%m%d-%H%M).sql
docker exec <db> pg_dump -U postgres -d inspectiondb -t inspection_point -t inspection_rule > backup/points-$(date +%Y%m%d-%H%M).sql
```
웹 이미지도 남긴다: `docker image tag <이미지> <이미지>:before-nano`(서비스마다).

TurtleBot(`~/team_project3_ros/robot/src/`):
```bash
cp nav2_goal_bridge.py nav2_goal_bridge.py.bak-$(date +%Y%m%d-%H%M)
```

## 3. 넣는 순서

1. 백업(위).
2. 웹 코드: 이 브랜치의 `web/` 를 배포하고 robot-service · 화면을 다시 빌드한다.
3. 지점: `docker exec -i <db> psql -U postgres -d inspectiondb -v ON_ERROR_STOP=1 < 01_old_map_m_points.sql`
4. Nano: `docker exec -i <db> psql -U postgres -d robotdb -v ON_ERROR_STOP=1 -v laptop=<노트북 IP> < 02_nano_robot.sql`
5. robot-service 다시 시작, 노트북에서 `patrol_bridge.sh --execute`.
6. TurtleBot 목표 브리지를 이 브랜치 파일로 바꾸고 TurtleBot 프로그램을 다시 켠다.
7. 확인: 웹에 Nano 위치가 보이는지, TurtleBot 로그에 `keepout zones: N` 이 0 이 아닌지, 두 로봇 한 바퀴.

두 SQL 은 이미 있는 코드는 건너뛰므로 다시 실행해도 된다(개인 웹 DB 에서 트랜잭션을 되돌리는 방식으로 넣는 경로까지 확인함).

## 4. 되돌리기

가벼운 것부터:
1. Nano 만 끄기(기록은 남음): robotdb `UPDATE robot SET enabled = false WHERE code = 'jetbot-nano';` 후 robot-service 다시 시작. 노트북 `patrol_bridge.sh` 는 Ctrl+C.
2. 지점 끄기: inspectiondb `UPDATE inspection_point SET active = false WHERE code LIKE 'OLD-M%';`
3. 넣은 줄 지우기(기록이 가리키지 않을 때만): `90_rollback.sql` 의 DELETE 문.
4. 웹 코드: 백업한 커밋으로 `git checkout <커밋>` 후 다시 빌드, 또는 `:before-nano` 이미지로 다시 띄움.
5. DB 통째로(마지막 수단, 그 뒤 기록은 사라짐): `docker exec -i <db> psql -U postgres < backup/all-<날짜>.sql`
6. TurtleBot: `cp nav2_goal_bridge.py.bak-<날짜> nav2_goal_bridge.py` 후 TurtleBot 프로그램을 다시 켠다(하나만 떴는지 확인).
