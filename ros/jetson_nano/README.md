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

실습실 기본 지도는 [ros/maps/old_map.yaml](../maps/old_map.yaml)과 같은 폴더의 `old_map.pgm`이다. [마커 측량 기록](nano/nano_localizer/old_map-markers.json)은 12월 14일 기준 지도를 `team_project3 ros/maps/old_map`으로 명시한다. [벽 좌표](docker/nano_autonomy/room_walls_old_map.json)도 이 지도를 기준으로 하고, [서버 좌표 변환](config/server_map_transform.json)의 이동과 회전은 모두 0이다.

## 새 PC 준비

1. **ROS 설치** — Ubuntu 24.04(WSL 2 포함)에서 [ROS 2 Jazzy 설치 안내](https://docs.ros.org/en/jazzy/Installation/Ubuntu-Install-Debs.html)에 따라 ROS Base 또는 Desktop을 설치한다. Ubuntu의 시스템 Python 3에서 `numpy`, `cv2`, `yaml`을 불러올 수 있어야 한다(`python3-numpy`, `python3-opencv`, `python3-yaml`). `openssh-client`와 `procps`도 준비한다. 저장소의 `ros/maps`와 `ros/jetson_nano`를 함께 둔다. 실행 스크립트는 패키지를 설치하지 않는다.
2. **SSH 키** — [OpenSSH 안내](https://documentation.ubuntu.com/server/how-to/security/openssh-server/)에 따라 각 PC에서 키를 준비하고 공개키만 젯봇 계정에 등록한다. WSL이면 WSL 안에서 준비한다. `~/.ssh/config`의 `Host ros2`에 젯봇 주소·계정·키 경로를 지정한다. 별칭이 다르면 `JETBOT_SSH_TARGET`을 지정한다. 첫 접속 때 호스트 키 지문을 확인하고, 암호가 있는 개인키는 에이전트에 등록한다. 아래 명령이 입력을 요구하지 않고 성공해야 한다.

   ```bash
   ssh -o BatchMode=yes -o ConnectTimeout=2 "${JETBOT_SSH_TARGET:-ros2}" true
   ```

3. **로봇 설정** — 관리자 → 로봇 → 젯봇의 연결 설정에서 `rosbridgeUrl`과 `videoUrl`에 이 PC의 주소를 넣는다. 로봇 서비스에서 접속할 수 있는 주소여야 하며 젯봇의 주소를 넣지 않는다.
4. **방화벽** — 중계 PC에서 로봇 서비스의 접속 주소에만 TCP 9090(중계)과 8081(영상) 인바운드를 허용한다. 바꾼 포트가 있으면 그 번호를 쓴다. [WSL 네트워크 안내](https://learn.microsoft.com/en-us/windows/wsl/networking)에 따라 미러링 모드는 Windows·Hyper-V 방화벽도 확인하고, NAT 모드는 두 포트를 Windows에서 WSL 주소로 전달한다. 젯봇과의 ROS 2 통신도 필요하다. TCP 접속이 돼도 위치·영상이 안 오면 젯봇과 PC 사이의 DDS 탐색과 UDP 통신을 확인한다.
5. **실행** — 아래 순서대로 실행한다. 젯봇 전원을 켠 뒤 드라이버를 시작하고, 웹이 접속할 PC에서 브리지를 띄운다.

## 실행 (노트북, 이 폴더에서)

```bash
export NANO_MAP=school
# 젯봇 주소가 scripts/nano_env.sh의 실습실 기본값과 다르면 먼저 NANO_IP를 지정한다.
./nano_drive.sh start          # 젯봇 전원을 켠 뒤
./patrol_bridge.sh --execute   # 웹이 접속할 PC에서
```

`patrol_bridge.sh`가 Jazzy와 `ROS_DOMAIN_ID=16`을 설정한다. 터틀봇 주소가 다르면 `PATROL_PEER`를 `주소:9090`으로 지정한다. 중계 시작 때 지도 파일·패키지·포트 오류가 나오면 해당 항목을 고치고 다시 실행한다. 다른 지도는 `--map-yaml`에 절대 경로를 준다. 지도 전송을 의도적으로 생략할 때만 `--map-yaml ""`를 쓴다. SSH가 안 되면 한 번 경고하고 계속 켜져 있으며, 연결될 때까지 출발과 정지는 실패한다.

`--execute`가 없으면 목표는 모터를 켜지 않고 시험하며 웹 방향키도 받지 않는다. 시험 주행을 취소하거나 이때의 브리지를 꺼도 젯봇에 정지를 보내지 않는다(전체 취소는 다른 주행도 멈춘다). `--execute --no-teleop`으로 방향키만 끌 수 있다. 다른 곳에서 모터를 켜 둔 동안에는 방향키를 받지 않으므로 먼저 정지한다(상태가 끊겨도 마지막에 켜져 있었으면 받지 않는다). 전체 취소 때 누르고 있던 방향키는 손을 뗐다가 다시 눌러야 받는다. 방향키로 조종하는 동안에는 비켜 주기를 하지 않는다.

방향키를 놓고 5초가 지나거나 새 목표가 오면 `/cmd_vel` 발행기를 반납하고 모터 끄기를 요청한다. 마지막으로 보낸 끄기 요청의 성공 응답이나 모터 꺼짐 상태를 확인할 때까지 1초마다 다시 요청한다. 그동안 방향키와 비켜 주기를 막는다. 새 목표는 거절하지 않고 모터가 꺼진 것을 확인한 뒤 출발한다. 10초 안에 확인하지 못하면 `ABORTED`(`NAV_FAILED`)로 끝낸다. 계속 확인되지 않으면 비상 정지를 누르고 젯봇을 직접 확인한다.

브리지가 시작한 실주행을 취소하면 즉시 `/jetbot/enable`에 모터 끄기를 요청하고 별도 스레드에서 SSH 정지를 시도한다. 시작 전 목표를 번호로 취소하면 출발만 막고, 이미 끝난 주행을 취소하면 정지를 보내지 않는다. 브리지는 목표보다 먼저 온 취소와 취소로 끝난 목표의 번호를 최근 100개까지 기억한다. 같은 번호가 다시 오면 출발하지 않고 `CANCELED`로 답한다.

전체 취소(`goalId="*"`)는 매번 모터 끄기를 요청한다. 외부 주행도 모터가 켜져 있거나 상태가 불명확하면 SSH로 정지한다. SSH 정지 중 모터가 다시 켜졌거나 성공 후 3초가 지나도 켜짐 상태가 들어오면 다음 전체 취소 때 SSH 정지를 다시 시도한다(직전 성공 후 최소 10초 간격). 상태 수신만으로 정상 주행을 멈추지 않는다.

내부·외부 주행 모두 SSH 정지가 실패하면 성공할 때까지 10초 간격으로 모터 끄기와 SSH 정지를 다시 요청한다. 1분이 지나면 한 번 경고한다. 첫 시도 중에는 새 목표가 기다리지만 한 번이라도 실패하면 기다리던 목표와 이후 들어오는 목표를 `ABORTED`(`NAV_FAILED`)로 끝낸다. 정지 처리 중에는 방향키와 비켜 주기도 막는다. 성공하면 새 목표를 받을 수 있다. Ctrl+C나 `kill`로 끄거나 터미널 창을 닫으면 주행을 정지한 뒤 종료하며, 다음 재시도는 기다리지 않는다. 정지를 확인하는 동안(최대 45초) 온 명령은 받지 않고, Ctrl+C를 여러 번 눌러도 바로 꺼지지 않는다. 정지를 확인하지 못하면 그렇게 알리고 종료하므로 젯봇을 직접 확인한다.

브리지를 켤 때는 정지나 모터 명령을 보내지 않는다. 웹 서버 연결이 5초 동안 없으면 이 브리지가 시작한 주행만 멈춘다. 5초 안에 다시 연결되면 계속 간다. 연결이 조용히 끊기면(전원·랜선) 끊긴 것을 알기까지 5초쯤 더 걸린다. 다른 PC나 터미널에서 시작한 주행은 멈추지 않고, 서버 연결이 없으면 비켜 주기도 하지 않는다. 단, 출발 명령을 보내고 젯봇의 답을 받기 전에 취소하거나 연결이 끊기면 누구의 주행인지 알 수 없어 안전하게 정지를 보내므로, 이때는 다른 주행도 멈출 수 있다.

출발을 요청한 뒤 SSH가 끊기면 젯봇의 답을 하나도 못 받았어도 계속 갈 수 있어 바로 정지를 보낸다. 브리지는 정지를 확인하고, 다른 곳에서 정지한 흔적이 없을 때만 다시 출발한다(최대 2번). 터미널에서 켠 `nano_drive.sh go`도 이때나 출력(`| head` 등)이 끊겼을 때 정지를 보내며, 다시 출발하지는 않는다. 끝났다는 기록을 받은 뒤에 끊기면 정지를 보내지 않는다. 단, 기록에 모터 끄기 실패가 있으면 정지한다.

**주행과 정지를 실행하는 모든 PC에서 같은 버전의 브리지와 `nano_drive.sh`를 사용한다.** 출발이 허용되면 젯봇의 `/tmp/jetbot-drive.ticket`에 주행 번호를 저장한다. 다른 PC에서 거절된 출발 요청은 번호를 바꾸지 않는다. 끊긴 주행을 복구하기 위한 정지만 같은 번호를 유지하고, 일반 `stop`은 번호를 지우고 정지한 시각을 `/tmp/jetbot-stop.time`에 따로 남긴다. 출발이나 복구 때 확인한 번호가 바뀌면 다른 주행이 이미 끝났어도 재개하지 않는다. 처음 출발 응답을 받기 전에 끊겨 번호가 다르면, 요청 시각(여유 15초) 이후의 정지 기록과 다른 주행의 잠금·실행 여부를 확인한다. 정지 기록이 있거나 다른 주행이 남았으면 재개하지 않는다. 실행 여부를 확인하지 못해도 모터 정지는 시도하고 재출발은 막는다.

외부에서 정지해 중단된 목표는 `CANCELED`로 알린다. 도착이나 재시도 대상이 아닌 실패가 이미 기록됐다면 그 결과는 유지한다. 어느 경우든 외부 정지를 확인한 브리지는 웹의 다음 목표를 수락할 때까지 비켜 주기를 쉰다.

주행은 끝났지만 젯봇이 모터를 끄지 못했다고 기록하면 정지를 따로 보낸다. 정지를 확인하지 못하거나 정지 중에 모터가 꺼졌다 다시 켜진 채라면 도착한 목표도 `ABORTED`(`NAV_FAILED`)로 알린다. 정지 직전이나 정지 중에 `enabled`가 빠진 상태가 와도 앞서 확인한 꺼짐을 기억한다. 브리지를 종료할 때도 SSH 정지가 끝날 때까지 모터 상태를 받는다.

젯봇은 한 번에 한 주행만 한다. 이미 주행 중이거나 정지 처리 중이면 `nano_drive.sh go`는 출발하지 않고 종료 코드 75로 끝나며, 브리지는 목표를 `ABORTED`(`BUSY`)로 한 번 알린다. 여러 PC에서 브리지를 켜도 웹의 목표는 그 웹이 접속한 브리지만 실행한다. `stop`은 어느 PC에서나 쓸 수 있고, 모터 정지와 자율주행 종료를 모두 확인해야 성공으로 끝난다.

웹 로봇 등록: `{"kind":"PATROL","rosbridgeUrl":"ws://<노트북>:9090","videoUrl":"http://<노트북>:8081", "keepoutForOthers": true}`. 포트를 바꾸면 `--port`와 `--video-port`를 이 주소와 맞춘다.

`nano_drive.sh start`는 실행 중인 드라이버 컨테이너를 다시 시작하지 않는다. 웹 영상과 판독기는 압축 영상을 직접 읽는다. 이 PC에 `install/setup.bash`가 없으면 카메라를 켠 뒤 로컬 영상 변환만 건너뛴다.

스테레오 판정은 기본으로 고주파 필터(`--stereo-highpass 20`, 통과 판정 10~18% → 28%)와 근접 안전장치(`--near-guard`,
가까운 물체가 화면을 채우면 '통과' 대신 '모름')를 켠다. 노트북 판정과 nano가 같은 설정이어야 하며, `NANO_STEREO_OPTS=` 로 켜면 예전 판정.

nano 접속은 ssh 키(`~/.ssh/config` 의 `Host ros2`)로 한다. 노트북 전원은 정격 어댑터(USB-C PD 충전 중엔 판정이 ~8배 느려짐).

## 같이 다니기 (TurtleBot 과 같은 지도)

- 주행 중: TurtleBot 경로·몸체와 겹치면 nano 가 기다리고, 서 있는 로봇은 돌아간다.
- 목적지에 서 있는 로봇: 60cm 옆자리에서 마커를 보고 촬영(사진 이름 `-side`). `--no-side-spot` 로 끔.
- nano 가 서 있을 때 TurtleBot 경로·목적지 위면: 브리지가 nano 를 가까운 빈 자리로 비킨다. 웹에서 정지하거나 이 브리지의 주행을 다른 곳에서 정지한 뒤에는 다음 목표를 수락할 때까지 안 비킴. `--no-dodge` 로 끔.
- 웹 쪽(이 브랜치): 다른 로봇 경로 표시, nano 금지구역(`keepoutForOthers`) 0.3초 재전송, 목적지 점유 대기, Nav2 목표 브리지의 다른 로봇 막힘 칸.

## 시험

```bash
PYTHONPATH=src/jetbot_stereo:scripts python3 -m pytest -q tests
```

원본 개발 저장소: jetbot-mini-ros2-stereo (여기는 실행에 필요한 부분만 복사).

## 통합 웹에 넣기

`integration/README.md`: 넣으면 바뀌는 것, 백업, 넣는 순서(SQL 두 개), 되돌리기.
