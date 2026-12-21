# Waffle Pi에서 old_map으로 웹 주행·점검하기

Pi의 지도와 위치를 웹에서 확인하고, 지정한 목표까지 Nav2로 이동한다. 점검 작업은 도착 후 사진을 찍고 지점에 등록된 판독 규칙을 적용한다. 실기 시험과 같은 Ubuntu 24.04, ROS 2 Jazzy, Waffle Pi, ROS 도메인 99 기준이다. 웹 서버는 기존 Docker Compose 스택을 쓴다.

## 1. 작업 사본의 ROS 파일을 Pi에 준비

맥의 **이 사본 루트**에서 `ros/robot`과 `ros/maps`를 Pi의 `~/team_project3_ros`로 보낸다. `PI_USER`와 `PI_IP`는 실제 계정과 주소로 바꾼다.

```bash
PI=PI_USER@PI_IP
ssh "$PI" 'mkdir -p "$HOME/team_project3_ros"' &&
  scp -r ros/robot ros/maps "${PI}:team_project3_ros/"
```

첫 전송과 재전송에 같은 명령을 쓴다. Pi의 `~/team_project3_ros` 바로 아래에 `robot/`과 `maps/`가 생긴다. `robot/src/`에는 launch와 목표 브리지가 있고, 같은 위치의 `config/`에 Nav2 설정과 행동 트리가 있다. `maps/old_map.yaml`과 `old_map.pgm`은 함께 둔다. 기존 배포를 갱신한 뒤에도 아래의 `robot/src/` 경로에서 launch를 실행한다.

PGM의 픽셀과 좌표계는 시험 자료와 같다. 사본은 `free_thresh`를 0.25에서 0.19로 조정한다. 회색 205는 점유 확률이 약 0.196이라서 이 설정에서 미확인으로 분류된다. 전체 9,300칸 중 빈 바닥 4,126칸, 벽 688칸, 미확인 4,486칸이다.

## 2. Pi에서 구동

실기 시험에서 사용한 TurtleBot3 드라이버·LiDAR 설정과 Nav2가 준비돼 있어야 한다. 웹 연결 패키지가 없으면 Pi에서 설치한다.

```bash
sudo apt install ros-jazzy-rosbridge-server ros-jazzy-rosapi
```

```bash
source /opt/ros/jazzy/setup.bash
source ~/turtlebot3_ws/install/setup.bash
export ROS_DOMAIN_ID=99
export TURTLEBOT3_MODEL=waffle_pi
ros2 launch "$HOME/team_project3_ros/robot/src/waffle_pi.launch.py"
```

이 launch가 베이스 드라이버, 지도 서버, AMCL, Nav2, 목표 브리지, 원격 조종 워치독(`cmd_vel_watchdog`)과 rosbridge(9090)를 한 번씩 시작한다. 기존 `robot.launch.py`만 따로 실행 중이면 끝에 `start_base:=false`를 붙인다. 기존 단독 시험 Nav2는 먼저 종료해 같은 이름의 지도 서버·액션 서버가 두 개 뜨지 않게 한다. `LDS_MODEL` 등 장비 환경 변수는 해당 Pi에서 주행 시험에 사용한 설정을 쓴다.

실기 설정은 설치 위치를 기준으로 지도와 행동 트리를 찾는다. Nav2의 `TwistStamped` 속도 경로와 충돌 감시를 사용하며, 목표 브리지는 바퀴에 속도를 직접 쓰지 않는다. 이 launch는 관제 지도와 일반 점검 작업에서 주행 목표를 받는다. `launcher:=arduino`가 기본값이라 아두이노 투척 기구 노드(`arduino_launcher.py`)도 함께 시작하고 화재 출동 목표를 받는다(8절). 기구 없이 주행만 하려면 `launcher:=none`을 붙인다. 바퀴 제어판(OpenCR)은 `/dev/serial/by-id`의 고유 주소로 열어, 아두이노를 꽂아 `ttyACM` 번호가 바뀌어도 꼬이지 않는다(`usb_port:=`로 바꿀 수 있다).

위 launch는 기본으로 IMX219 카메라 노드와 8080 포트의 영상 서버도 시작한다. 카메라는 기존 시험에 사용한 `~/camera_jazzy_ws/install/setup.bash`를 사용한다. 영상 서버가 없으면 Pi에서 설치한다.

```bash
sudo apt install ros-jazzy-web-video-server ros-jazzy-image-transport-plugins
```

카메라 작업공간이 다른 위치라면 `camera_setup:=/절대/경로/setup.bash`를 전달한다. 지도 주행만 하려면 `start_camera:=false`를 붙인다. IMX219 카메라 노드를 이미 별도로 실행 중이라면 `start_camera:=false start_video:=true`로 영상 서버만 띄운다. Pi에서 `ros2 topic echo /camera/camera_info --once`로 카메라 메시지를 확인할 수 있다.

관제 화면 영상은 카메라가 만든 압축 영상(`/camera/image_raw/compressed`)을 영상 서버가 그대로 넘긴 것이다. 그 압축 화질은 `camera_jpeg_quality`(기본 40, 한 장 약 15KB)로 정한다. 95로 두면 한 장이 약 88KB라 느린 Wi-Fi에서 초당 1장 남짓밖에 오지 않는다. Wi-Fi가 좋으면 `camera_jpeg_quality:=70`처럼 올린다. 점검 사진은 이 값과 상관없이 서버가 원본 영상에서 한 장을 고화질(95)로 따로 받는다. 영상 서버가 매 프레임을 다시 압축하는 방식(`type=mjpeg`)은 보는 사람마다 Pi가 초당 약 28장을 압축해 영상 서버가 멈추므로 쓰지 않는다. 화질은 Pi 카메라 노드에서 `ros2 param get /camera jpeg_quality`로 확인한다.

## 3. 처음 위치 지정

실기 시작 위치는 사람이 AMCL에 알려 줘야 한다. **웹에서 한다(RViz 필요 없음)**: 관제 → 로봇 waffle-pi → 지도 → **제어권 획득** → **초기 위치 지정** → 지도에서 로봇이 놓인 곳을 누른 채 로봇이 바라보는 쪽으로 끌었다 놓기 → **이 위치로 지정**. 서버가 rviz 의 2D Pose Estimate 와 같은 `/initialpose` 를 보낸다(점검 작업 중에는 막힌다). 지도 아래 "위치 추정 없음"이 위치 표시로 바뀌면 끝이다. 조금 어긋나도 로봇이 움직이며 라이다로 맞춰 가고, 크게 틀렸으면 다시 지정한다.

launch 뒤 초기 위치를 줄 때까지 Nav2 전역 비용 지도는 `map` 변환을 기다린다. 기본 60초가 지나면 'Aborting bringup' 으로 Nav2 가 멈췄으므로 `initial_transform_timeout` 을 600초로 늘렸다(`config/nav2_params.yaml` 머리말 12). 10분 안에만 지정하면 된다.

확인용으로 RViz를 쓰려면 Pi와 같은 ROS 도메인의 Jazzy PC에서 다음을 실행한다(2D Pose Estimate 로 지정해도 같다).

```bash
source /opt/ros/jazzy/setup.bash
export ROS_DOMAIN_ID=99
ros2 launch nav2_bringup rviz_launch.py
```

## 4. 웹 서버 연결

이 사본 루트에서 처음 한 번 `cp .env.example .env`를 하고 `.env`의 `WAFFLE_PI_HOST`에 **웹 서버 컨테이너에서 접근 가능한 Pi의 LAN IP**를 넣는다. 예를 들어 주소가 `192.168.0.42`라면 `WAFFLE_PI_HOST=192.168.0.42`다. 같은 LAN에서 `ws://<Pi IP>:9090` 접속이 가능해야 한다.

```bash
docker compose up -d --build
```

`http://localhost:8080`을 연다. 기본 Compose 프로젝트 이름은 `tp3`이고 DB 볼륨은 `tp3_pgdata`다. 서버 시작 시 `waffle-pi`와 `tb3-sim` 중 빠진 항목을 자동 등록한다. 기존 DB의 연결 설정은 보존하고, 이번 버전을 처음 적용할 때 두 항목을 활성화한다. 관제의 첫 선택은 `waffle-pi`다.

Pi 주소가 **등록 후** 바뀌었다면 **관리자 → 로봇 → waffle-pi → 연결 설정**에서 `rosbridgeUrl`과 `videoUrl`을 고치고 저장한다. 사진 점검에는 웹 서버에서 `http://<Pi IP>:8080`에도 접근할 수 있어야 한다. 실기 연결 설정의 `"mapRendering": "occupancy"`는 원본 점유 격자를 표시한다.

## 5. 지도에서 목적지 보내기

1. 조종 권한이 있는 계정으로 로그인해 **사용자 화면 → 관제 → 지도 → waffle-pi**를 선택한다. 화면에서 실제 로봇 위치와 방향을 확인한다.
2. **제어권 획득**을 누른다. 가까운 빈 바닥을 클릭하면 목적지가 선택된다. 도착했을 때의 방향도 정하려면 그 지점에서 누른 채 드래그한다.
3. **이 위치로 이동**을 누른다. 웹은 클릭 위치를 `map` 좌표(m)로 보내고 Pi의 `NavigateToPose`가 실행한다. 웹에서 **이동 중 → 도착** 또는 실패 이유를 확인한다.
4. 진행 중에는 **이동 취소**나 **비상 정지**로 현재 웹 목표를 취소할 수 있다. 웹 연결이 끊겨도 이미 수락된 Nav2 목표는 Pi에서 계속될 수 있다. 실기 시험은 현장에서 바로 멈출 수 있는 상태에서 진행한다.

## 6. 점검 지점 한 곳에서 사진과 판독 결과 받기

1. **관리자 → 점검 지점**에서 현장 지점을 하나 추가한다. 지도는 `waffle-pi`를 선택한다. `old_map`의 빈 바닥에서 로봇이 설 위치를 클릭하고 촬영 대상 쪽으로 드래그한다.
2. **관리자 → 점검 지점**의 해당 지점에서 **규칙**을 열어 활성 규칙을 등록한다. 표시등을 읽는다면 **표시등(LAMP)**을 선택해 실제 표시등에 맞는 색과 촬영 영역을 설정한다.
3. **사용자 화면 → 점검 → 새 계획**에서 로봇을 `waffle-pi`, 실행 방식을 수동으로 선택하고 그 지점만 넣는다. 관제 화면에서 이 로봇의 제어권을 가지고 있다면 반납한다.
4. **지금 실행**을 누른다. 로봇이 도착하면 사진을 찍고 분석 서비스가 지점 규칙을 적용한다. 작업 상세에서 해당 **관측**을 열면 사진과 **규칙 판독**의 등급·측정값이 표시된다. 촬영 전에 실패하면 작업 상세의 관측에 실패 사유가 표시된다.

## 7. 방향키로 조종하기

1. **사용자 화면 → 관제 → 카메라 모드**에서 `waffle-pi`를 선택하고 **제어권 획득**을 누른다.
2. 방향키를 짧게 눌러 움직이는지 보고, 손을 떼면 정지하는지 확인한다. 키를 떼면 화면이 정지 명령을 보낸다. 연결이 끊겨 명령이 오지 않으면 마지막 명령 약 0.5초 뒤에 워치독이 정지 명령을 보낸다. 워치독의 검사 주기는 0.1초다.
3. 방향키 명령은 워치독에서 `/cmd_vel`로 전달돼 Nav2와 충돌 감시를 거치지 않는다. 바퀴를 띄우거나 주변을 비우고 현장에서 바로 멈출 수 있는 상태에서 시험한다.

변경을 적용하려면 1절과 같이 이 사본의 `ros/robot`을 Pi에 다시 복사하고, 2절의 launch를 종료한 뒤 다시 실행한다. Pi의 같은 ROS 도메인에서 `ros2 node info /cmd_vel_watchdog`로 `/cmd_vel_teleop` 구독과 `/cmd_vel` 발행을 확인한다.

`physical`이 불리언 `true`인 로봇은 서버 자동 회전 직전과 회전 중에 전 방향 라이다를 확인한다. 가장 가까운 유효 거리가 0.36 m 이상이거나 유효한 반사점이 없는 새 스캔이면 회전한다. 연결이 끊겼거나 스캔을 받은 적이 없거나 마지막 수신 후 1.5초가 지나면 라이다 정보 없음으로 본다.

여유가 부족하거나 정보가 없으면 회전을 건너뛴다. 진입 불가 사진은 현재 방향 그대로 찍고, 조준 요청은 거절한다. 회전 중 여유나 정보가 사라지면 정지 명령을 보낸다. 진입 불가 사진은 멈춘 방향에서 찍으며, 조준 응답에는 그때까지 확인한 회전 각도가 담긴다.

라이다의 최소 측정 거리(`range_min`)보다 가까운 물체나 라이다 높이보다 낮은 물체는 감지되지 않을 수 있다. 처음 시험할 때는 비상 정지를 준비하고 로봇을 지켜본다.

## 8. 투척 기구(아두이노)와 출동

투척 기구는 아두이노 우노 + 서보다. 서보 신호는 9번 핀, 서보 전원은 따로(8.4V) 넣고 GND 만 아두이노와 묶는다(서보가 로봇 전원을 끌어내리면 USB 장치가 한꺼번에 끊긴다). 아두이노에는 `ros/robot/arduino/fire_launcher_fast/fire_launcher_fast.ino`(켜지면 `READY`, `FIRE` 를 받으면 던지고 `FIRED`, 9600)를 Arduino IDE 로 한 번 올린다. 대기 · 투척 각도와 머무는 시간 · 돌아오는 시간은 아두이노 EEPROM 에 저장되며 업로드 없이 Pi 에서 바꾼다(처음 기본값: 대기 0° · 투척 180° · 0.6초 · 1초).

손으로 쏘거나 각도를 바꿀 때는 Pi 에서 `ros/robot/tools/fire.py` 를 쓴다(`~/.local/bin/fire` 로 링크해 두면 `fire` 만 쳐도 된다). 런치가 켜져 있으면 투척 노드를 거치고, 꺼져 있으면 아두이노에 직접 보낸다.

```bash
fire                     # 기본 각도로 한 발 (fire 3 = 세 발)
fire --fire 160          # 이번 한 발만 160°
fire --fire 170 --set    # 기본 투척 각도만 170° 로 바꾸고 쏘지 않음 (--save 는 바꾸고 쏨)
fire --idle 10 --set     # 대기 각도(서보가 그 자리로 천천히 움직인다)
fire --hold 600 --return 1000 --set   # 투척 각도에서 머무는 시간 · 돌아오는 시간(ms)
fire --show              # 지금 기본값
```

1. Pi 의 `test` 계정이 시리얼 포트를 쓰도록 한 번만 그룹에 넣는다(비밀번호 필요, 다음 로그인부터 적용): `sudo usermod -aG dialout test`
2. 아두이노를 Pi USB 에 꽂고 평소처럼 2절의 launch 를 실행한다. `arduino_launcher` 가 바퀴 제어판 · 라이다를 뺀 장치를 찾아 연결하고(`LAUNCHER_PORT` 로 지정 가능), 빠지면 다시 찾는다.
3. **관리자 → 로봇 → waffle-pi → 연결 설정**의 JSON 에 `"launcher": "arduino"` 가 있어야 서버가 투척 명령과 화재 출동 목표를 보낸다(robot-service V6 마이그레이션이 예전 `mock` 설정을 바꾼다).
4. **관리자 → 투척 보정**에서 제어권을 얻고 방향키로 자리를 잡은 뒤 **발사**를 두 번 누른다. 쏜 뒤 사진에 목표 · 맞은 곳을 찍고 결과(맞음 · 짧음 · 김 · 왼쪽 · 오른쪽 · 안 보임)를 저장한다. 앞 거리(라이다 정면 거리)별 요약으로 사거리 설정 `launch.range_m` 을 정한다.
5. 투척 기구가 카메라 옆에 달려 있으면 설정 **투척 기구 옆 거리**(`launch.offset_lateral_m`, 왼쪽 +)를 넣는다. 사건 조준 때 카메라가 아니라 기구가 대상을 향하도록 그만큼 더 돈다.

사건 흐름: 승인 모드(`APPROVAL`)에서 `waffle-pi` 로 `old_map` 지점을 점검하다 열화상 화재 인쇄물을 감지하면 사건이 생기고, 출동 · 도착 · 재판독 · 조준 뒤 **투척 승인**을 누르면 실제로 던진다. 후속 판독이 정상이어야 **해결**로 바뀐다(인쇄물을 정상으로 바꿔 시험한다). 서버는 기구 응답이 없으면 `UNSUPPORTED`, 응답은 있지만 준비되지 않았으면 `NOT_READY`(사유는 기구 상태의 `fault`)를 돌려준다.

모의 기구(`mock_launcher.py`)는 시뮬레이션 전용이다(`ros/sim`).

## 장비 없이 목표 처리 검사

Jazzy와 Nav2 환경을 source한 셸에서 `python3 ~/team_project3_ros/robot/tests/test_waffle_goal.py`를 실행한다. 이 테스트는 액션 클라이언트를 모의 객체로 대체해 관제·점검·모의 출동 목표의 좌표와 방향 전달, 벽·미확인 영역·지도 밖 거부, 모의 출동의 형식과 실행 모드 제한, Nav2가 수락하기 전에 도착한 취소를 검사한다.

## 수신 상태 확인

| 증상 | 확인할 곳 |
|---|---|
| 웹에 연결 끊김으로 표시 | 등록된 `rosbridgeUrl`과 Pi의 9090 포트, 웹 서버의 `docker compose logs robot-service` 확인 |
| 연결됐지만 지도가 없음 | Pi에서 `ros2 topic echo /inspection/map --field info --once`. 5초마다 재발행하며 기대값은 148×131칸, 0.05 m/칸, 원점 (−1.311, −3.978)이다. 원본은 `ros2 topic echo /map --field info --qos-durability transient_local --once`로 확인 |
| 지도만 보이고 이동 버튼이 비활성 | 제어권, 초기 위치(웹 '초기 위치 지정' 또는 RViz), `ros2 run tf2_ros tf2_echo map base_footprint`와 `ros2 topic echo /inspection/bridge_status --once`의 `navReady`·`localized` 확인 |
| 목적지를 보냈지만 이동 실패 | 웹의 실패 이유 확인. 검은 벽·회색 미확인 칸 대신 흰 바닥을 선택하고, RViz에서 실제 라이다 위치·전역 경로·Nav2 lifecycle 상태 확인 |
| 카메라 수신 없음 또는 촬영 실패 | `/camera/camera_info`와 `/camera/image_raw` 확인. 웹 서버 PC에서 `curl --fail --max-time 5 'http://<Pi IP>:8080/snapshot?topic=/camera/image_raw&type=ros_compressed' -o waffle-test.jpg` 실행 |

위 ROS 진단 명령도 Pi의 Jazzy 셸에서 같은 `ROS_DOMAIN_ID`로 실행한다. 웹 지도는 라이브 지도 서버가 발행한 격자다. 실기 점검에는 현장의 `old_map` 기준으로 등록한 지점을 사용한다.
