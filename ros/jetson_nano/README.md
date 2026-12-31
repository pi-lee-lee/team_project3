# Jetson Nano (JetBot Mini, 스테레오) — 통합 웹 연결

웹은 다른 로봇과 같은 **목표 단위 토픽 계약**(`/inspection/goal` → `/inspection/goal_status`, `map_pose`, `bridge_status` …)으로 nano 를 다룬다.
nano 는 Nav2 대신 자체 주행(`scripts/nano_autonomy.py`)을 쓰고, 계약은 노트북의 `scripts/nano_patrol_bridge.py` 가 rosbridge(9090) 모양으로 맞춘다.

## 구성

| 어디 | 무엇 | 파일 |
|---|---|---|
| nano (Jetson, 컨테이너 `jetbot-mini-ros2`, ROS 2 Humble) | 자율 주행(경로·장애물·양보·옆자리 정차) | `scripts/nano_autonomy.py` → `/config/nano_autonomy/` |
| | 마커 위치(ArUco) + IMU | `scripts/nano_localizer.py`, `nano/nano_localizer/`, `scripts/nano_imu.py` |
| | 깊이 장애물 표시 | `scripts/nano_depth.py` |
| | 모터 설정(직진 보정) | `nano/settings.json` |
| 노트북 (ROS 2 Jazzy) | 웹 ↔ nano 브리지, TurtleBot 정보 전달, 비켜 주기 | `scripts/nano_patrol_bridge.py` |
| | 장애물 판정(사진 → 결과, 초당 ~15) | `scripts/laptop_check.py` |
| | nano 시작·주행·정지 | `nano_drive.sh` |

지도: `maps/old_map-20261214`, 벽·마커: `docker/nano_autonomy/room_walls_old_map.json`.

## 실행 (노트북, 이 폴더에서)

```bash
source /opt/ros/jazzy/setup.bash && source scripts/nano_env.sh   # ROS_DOMAIN_ID=16, nano 주소
./nano_drive.sh start            # nano 전원 켠 뒤: 드라이버·카메라·IMU·위치·깊이
cd scripts && python3 nano_patrol_bridge.py --peer <터틀봇 IP>:9090 --execute
```

웹 로봇 등록: `{"kind":"PATROL","rosbridgeUrl":"ws://<노트북>:9090","videoUrl":"http://<노트북>:8081", "keepoutForOthers": true}`.
스테레오 판정은 기본으로 고주파 필터(`--stereo-highpass 20`, 통과 판정 10~18% → 28%)와 근접 안전장치(`--near-guard`,
가까운 물체가 화면을 채우면 '통과' 대신 '모름')를 켠다. 노트북 판정과 nano가 같은 설정이어야 하며, `NANO_STEREO_OPTS=` 로 켜면 예전 판정.
nano 접속은 ssh 키(`~/.ssh/config` 의 `Host ros2`)로 한다. 노트북 전원은 정격 어댑터(USB-C PD 충전 중엔 판정이 ~8배 느려짐).

## 같이 다니기 (TurtleBot 과 같은 지도)

- 주행 중: TurtleBot 경로·몸체와 겹치면 nano 가 기다리고, 서 있는 로봇은 돌아간다.
- 목적지에 서 있는 로봇: 60cm 옆자리에서 마커를 보고 촬영(사진 이름 `-side`). `--no-side-spot` 로 끔.
- nano 가 서 있을 때 TurtleBot 경로·목적지 위면: 브리지가 nano 를 가까운 빈 자리로 비킨다. 웹 정지 후에는 다음 목표까지 안 비킴. `--no-dodge` 로 끔.
- 웹 쪽(이 브랜치): 다른 로봇 경로 표시, nano 금지구역(`keepoutForOthers`) 0.3초 재전송, 목적지 점유 대기, Nav2 목표 브리지의 다른 로봇 막힘 칸.

## 시험

```bash
PYTHONPATH=src/jetbot_stereo:scripts python3 -m pytest -q tests
```

원본 개발 저장소: jetbot-mini-ros2-stereo (여기는 실행에 필요한 부분만 복사).

## 통합 웹에 넣기

`integration/README.md`: 넣으면 바뀌는 것, 백업, 넣는 순서(SQL 두 개), 되돌리기.
