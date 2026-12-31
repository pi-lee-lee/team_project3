#!/usr/bin/env bash
# Laptop: run the nano's autonomy yourself (guide: docs/nano-self-run.md).
#   ./nano_drive.sh connect                 SSH connection (key login: none needed, made on demand)
#   ./nano_drive.sh start                   after power-on: driver, cameras, IMU, localizer
#   ./nano_drive.sh status                  battery, motors, pose
#   ./nano_drive.sh dry  24 [options]       decisions only, motors stay off (20 s)
#   ./nano_drive.sh go   24 [options]       drive to marker 24's viewpoint (max 300 s)
#   ./nano_drive.sh go   m24,m25,m22,m23    patrol in that order
#   ./nano_drive.sh stop                    emergency stop: end autonomy, motors off
#   ./nano_drive.sh logs                    copy the Nano's run logs and photos to captures/nano-logs/
# Options go to nano_autonomy.py, e.g. --continuous, --duration 120, --pose-hint=0.2,1.85,180
# dry/go start scripts/laptop_check.py here (obstacle checks on the laptop, ~15/s; the Nano
# checks its own images when it stops). NANO_NO_LAPTOP=1 to not start it.
# Ctrl+C during dry/go also stops the robot; so does closing the terminal window or losing
# the SSH link or the output (| head) during go.
set -euo pipefail
target="${JETBOT_SSH_TARGET:-ros2}"
control="${JETBOT_SSH_CONTROL_PATH:-/tmp/jetbot-small-area}"
project="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
ssh_options=(-o "ControlPath=$control" -o ConnectTimeout=10)
container=jetbot-mini-ros2
# 젯봇 컨테이너 안의 주행: 주행 프로그램과, 그것을 켜려고 준비 중인 run.sh
drives='[n]ano_autonomy[.]py|^bash /config/nano_autonomy/run[.]sh'
busy_message='젯봇이 이미 주행 중이거나 정지 처리 중이어서 출발하지 않았습니다.'
ros='source /opt/ros/humble/setup.bash; export ROS_DOMAIN_ID=16'
# Map: school old_map (room_walls.json, markers) or the home room (home_room_walls.json,
# 3 m x 1.5 m, no markers: the robot starts at NANO_HOME_START x,y,heading). NANO_MAP=home|school;
# by default home when the laptop is on the home Wi-Fi.
source "$project/scripts/nano_env.sh"
nano_map="${NANO_MAP:-$([[ "$NANO_IP" == 192.168.35.* ]] && echo home || echo school)}"
home_start="${NANO_HOME_START:-0.30,0.75,0}"
# The web's '초기 위치 지정' (the bridge writes captures/initial_pose.json): the next home run
# starts there instead, once (the file is then renamed .used). NANO_HOME_START still wins.
initial_pose_file="$project/captures/initial_pose.json"
# stereo filters for every run (web/bridge too) and the laptop check alike: plan #1 (high-pass before
# matching) and the near-fill guard. NANO_STEREO_OPTS= (empty) for the old checks.
read -ra stereo_opts <<< "${NANO_STEREO_OPTS---stereo-highpass 20 --near-guard}"
web_start=""
if [[ "$nano_map" == home && -z "${NANO_HOME_START:-}" && -f "$initial_pose_file" ]]; then
    web_start=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print("%.3f,%.3f,%.1f" % (d["x_m"], d["y_m"], d["yaw_deg"]))' "$initial_pose_file" 2>/dev/null) \
        && home_start="$web_start"
fi
map_args() {
    [[ "$nano_map" == home ]] && echo "--room /config/nano_autonomy/home_room_walls.json --pose-hint=$home_start --hint-budget 6 --hint-std ${NANO_HOME_STD:-0.05}"
    return 0
}

nano() { ssh "${ssh_options[@]}" "$target" "$@"; }
in_container() { nano "docker exec $container bash -c '$1'"; }
need_connection() {
    # With the key login (~/.ssh/jetbot_nano, ~/.ssh/config) a lost connection is made again
    # without a password; otherwise: ./nano_drive.sh connect
    ssh "${ssh_options[@]}" -O check "$target" 2>/dev/null ||
        ssh -M -S "$control" -o ControlPersist=14400 -o BatchMode=yes -o ConnectTimeout=10 -fnNT "$target" 2>/dev/null || {
        echo 'Nano 연결이 없습니다. 먼저: ./nano_drive.sh connect' >&2; exit 1; }
}
stop_robot() {
    # 브리지가 SSH가 끊긴 주행을 정리할 때만 그 주행의 번호와, 출발을 요청한 뒤 지난 시간(초)을 준다.
    local rc=0 recovery="${1:-}" age="${2:-}" confirmed=0
    [[ "${NANO_RESUME:-}" == 1 ]] && confirmed=1
    [[ "$recovery" =~ ^[0-9a-f]{32}$ ]] || recovery=""
    [[ "$age" =~ ^[0-9]{1,6}$ ]] || age=999999
    age=$((10#$age + 15))                        # 이 명령이 젯봇에 닿기까지 걸리는 시간을 더한다
    # pgrep 1은 종료할 프로세스가 없는 경우다. 종료 요청 실패 시에도 halt는 시도한다.
    ssh "${ssh_options[@]}" -o BatchMode=yes "$target" "
        now=\$(date +%s)
        # 정지는 하나씩 처리하고, 그동안 새 주행이 출발하지 못하게 한다.
        exec 8>/tmp/jetbot-stop.lock || exit 1
        flock -w 15 8 || exit 1
        asked='' failed=0 interrupted=0
        ticket=/tmp/jetbot-drive.ticket
        last=\$(cat \"\$ticket\" 2>/dev/null)
        # 정지한 때는 따로 남긴다. 번호 자리에 적으면 뒤이어 출발한 주행이 지운다.
        stopped_at=\$(cat /tmp/jetbot-stop.time 2>/dev/null)
        next=stopped
        if [ -n '$recovery' ]; then
            # 이미 확인한 번호가 바뀌었으면 다른 주행이 끝났어도 이전 목표를 되살리지 않는다.
            if [ \"\$last\" != '$recovery' ]; then
                [ $confirmed = 0 ] || interrupted=1
                flock -n /tmp/jetbot-drive.lock true || interrupted=1
                [ \$((now - \${stopped_at:-0})) -gt $age ] || interrupted=1
                # SSH만 끊기면 주행 잠금 없이도 젯봇에서 주행 프로그램이 돌 수 있다.
                if [ \$interrupted = 0 ]; then
                    docker exec $container sh -c 'pgrep -f \"$drives\" >/dev/null
                        case \$? in 0) exit 75 ;; 1) exit 0 ;; *) exit 1 ;; esac' ||
                        case \$? in 75) interrupted=1 ;; *) failed=1 ;; esac
                fi
            fi
            if [ \$interrupted = 0 ] && [ \$failed = 0 ]; then next='$recovery'; fi
        fi
        [ \"\$next\" != stopped ] || date +%s > /tmp/jetbot-stop.time || failed=1
        [ \"\$last\" = \"\$next\" ] || echo \"\$next\" > \"\$ticket\" || failed=1
        end_drives() {
            # 아직 준비 중인 주행은 바로 끝낸다. 이미 요청한 주행에 또 요청하면 마무리가 끊기므로 한 번만 보낸다.
            new=\$(docker exec $container sh -c '
                bad=0
                pkill -TERM -f \"^bash /config/nano_autonomy/run[.]sh\"; test \$? -le 1 || bad=1
                pids=\$(pgrep -f \"[n]ano_autonomy[.]py\"); test \$? -le 1 || bad=1
                for pid in \$pids; do
                    case \" \$* \" in *\" \$pid \"*) ;; *) kill -INT \$pid; echo \$pid ;; esac
                done; exit \$bad' sh \$asked) || failed=1
            asked=\"\$asked \$new\"
        }
        end_drives
        sleep 2
        ~/jetbot_ros2/jetbotctl halt || exit 1
        # 주행 프로그램이 끝나 주행 잠금까지 풀려야 정지한 것이다. 출발을 막 받아들인 주행은 처음에
        # 보이지 않을 수 있으므로 기다리는 동안 다시 찾아 끝내고, 그 주행이 켠 모터도 끈다.
        for try in 1 2 3 4 5; do
            flock -w 1 /tmp/jetbot-drive.lock true && break
            end_drives
            test -z \"\$new\" || ~/jetbot_ros2/jetbotctl halt || exit 1
        done
        flock -n /tmp/jetbot-drive.lock true || exit 1
        docker exec $container sh -c 'pgrep -f \"$drives\" >/dev/null; test \$? -eq 1' || exit 1
        test \$failed -eq 0 || exit 1
        [ \$interrupted = 0 ] || exit 79
    " >/dev/null || rc=$?
    case "$rc" in
        0)   echo '정지: 자율주행 종료 요청과 모터 정지 명령이 성공했습니다.' ;;
        79)  echo '정지 확인: 이전 주행의 재출발이 취소됐습니다.' ;;
        255) echo '정지 실패: SSH로 젯봇에 연결할 수 없습니다.' >&2 ;;
        *)   echo '정지 실패: 젯봇에 연결했지만 자율주행 종료 또는 모터 정지를 확인하지 못했습니다.' >&2 ;;
    esac
    return "$rc"
}
goal_args() {
    if [[ "$1" =~ ^[0-9]+$ ]]; then echo "--goal-marker $1"; else echo "--patrol=$1"; fi
}
start_laptop_check() {   # image half of the checks on this laptop (scripts/laptop_check.py)
    [[ -n "${NANO_NO_LAPTOP:-}" ]] && return 0
    local running
    running="$(pgrep -af '^python3 .*laptop_check\.py' | head -1)"
    if [[ -n "$running" ]]; then
        if (( ${#stereo_opts[@]} )); then [[ "$running" == *"${stereo_opts[*]}"* ]] && return 0
        elif [[ "$running" != *--stereo-highpass* && "$running" != *--near-guard* ]]; then return 0; fi
        echo "노트북 판독이 다른 설정으로 켜져 있어 다시 켭니다: ${running#* }"   # else the nano refuses its checks
        pkill -f '^python3 .*laptop_check\.py'; sleep 2
    fi
    mkdir -p "$project/captures"
    (set +u; source /opt/ros/jazzy/setup.bash; source "$project/scripts/nano_env.sh"
     export ROS_DOMAIN_ID=16 ROS_AUTOMATIC_DISCOVERY_RANGE=SUBNET PYTHONUNBUFFERED=1
     view=(); [[ -n "${DISPLAY:-}" && -z "${NANO_NO_VIEW:-}" ]] && view=(--show)   # window of each check
     # 별도로 계속 쓰는 판독기는 브리지의 주행 프로세스 그룹 정지에서 제외한다.
     detach=()
     if [[ "${NANO_BRIDGE_MANAGED:-}" == 1 ]]; then detach=(setsid); fi
     nohup "${detach[@]}" python3 "$project/scripts/laptop_check.py" "${view[@]}" "${stereo_opts[@]}" >> "$project/captures/laptop_check.log" 2>&1 &)
    echo '노트북 장애물 판독 시작 (로그: captures/laptop_check.log)'
    sleep 3
}
seed_home_pose() {   # home map: start the localizer's odometry (it has no marker to fix on)
    [[ "$nano_map" == home ]] || return 0
    local x y h
    IFS=, read -r x y h <<< "$home_start"
    (set +u; source /opt/ros/jazzy/setup.bash; export ROS_DOMAIN_ID=16 ROS_AUTOMATIC_DISCOVERY_RANGE=SUBNET
     timeout 15 ros2 topic pub -t 3 -r 2 -w 1 /nano/seed_pose std_msgs/msg/String \
         "{data: '{\"x_m\": $x, \"y_m\": $y, \"yaw_deg\": ${h:-0}, \"replace\": true}'}" >/dev/null) \
        || echo '경고: 시작 위치를 localizer에 보내지 못했습니다' >&2
}
run_autonomy() {   # $1 dry|go, $2 goal, rest options
    local mode="$1" goal="${2:?목표를 주세요: 예) 24 또는 m24,m25}"; shift 2
    local log="/tmp/jetbot-home/nano_autonomy_logs/autonomy-$mode-$(date +%Y%m%d-%H%M%S).jsonl"
    local extra=(--duration 20)
    # go: continuous driving by default (checks while moving, clear views extend the pulse);
    # NANO_GO_OPTS= (empty) for stop-and-go
    [[ "$mode" == go ]] && extra=(--execute --duration 300 ${NANO_GO_OPTS---continuous})
    trap 'echo; stop_robot || true; exit 130' INT TERM
    # 브리지가 보낸 TERM은 별도 정지 스레드가 처리한다. 터미널의 Ctrl+C는 그대로 둔다.
    if [[ "${NANO_BRIDGE_MANAGED:-}" == 1 ]]; then trap 'exit 130' TERM; fi
    # 터미널 창이 닫히면(HUP) 글을 쓸 곳이 없어 이 셸도 쓰다가 죽을 수 있다(PIPE).
    # 신호가 겹쳐 오거나 출력이 실패해도 정지가 끊기지 않게 한 뒤 정지한다.
    trap 'trap "" HUP PIPE; exec </dev/null >/dev/null 2>&1; stop_robot || true; exit 129' HUP PIPE
    # 집 지도에서는 출발 전에 시작 위치를 보내므로, 주행 중인 젯봇의 위치를 덮어쓰지 않게 먼저 확인한다.
    if [[ "$nano_map" == home ]] && nano "docker exec $container pgrep -f nano_autonomy.py" >/dev/null; then
        echo "$busy_message" >&2
        return 75
    fi
    start_laptop_check
    seed_home_pose
    [[ -n "$web_start" && "$mode" == go ]] && mv -f "$initial_pose_file" "$initial_pose_file.used"
    echo "로그: Nano $log"
    if [[ "$nano_map" == home ]]; then echo "지도: 집 (3m x 1.5m), 시작 위치 $home_start"; else echo '지도: 학교 old_map'; fi
    # 젯봇에서 한 번에 한 주행만 허용한다(75: 이미 주행 중이거나 정지 처리 중). 주행 잠금은 실행이 끝날 때 풀린다.
    # SSH만 끊기고 남은 주행은 잠금 없이 돌 수 있어 프로세스도 확인한다.
    local guard="" after="" rc=0 codes=(0 0) unsure=""
    if [[ "$mode" == go ]]; then
        local id="${NANO_DRIVE_ID:-}" resume="${NANO_RESUME:-0}"
        [[ "$id" =~ ^[0-9a-f]{32}$ ]] || id=terminal
        [[ "$resume" == 1 ]] || resume=0
        guard="echo '{\"event\": \"connected\"}'
            ticket=/tmp/jetbot-drive.ticket
            check_resume() {
                [ '$resume' = 1 ] || return 0
                [ \"\$(cat \"\$ticket\" 2>/dev/null)\" != '$id' ] || return 0
                echo '{\"event\": \"stopped\"}'
                exit 0
            }
            exec 8>/tmp/jetbot-stop.lock || exit 1
            flock -n 8 || { check_resume; exit 75; }
            check_resume
            exec 9>/tmp/jetbot-drive.lock || exit 1
            flock -n 9 || exit 75
            # docker 자체의 오류도 1로 끝나므로, 주행이 없다는 확인은 컨테이너 안에서 0으로 바꿔 알린다.
            docker exec $container sh -c 'pgrep -f \"$drives\" >/dev/null
                case \$? in 0) exit 75 ;; 1) exit 0 ;; *) exit 1 ;; esac' || exit \$?
            # 두 잠금을 모두 얻은 주행만 번호를 바꾼다. 거절된 go는 기존 주행에 영향을 주지 않는다.
            tmp=\$(mktemp /tmp/jetbot-drive.XXXXXXXX) || exit 1
            echo '$id' > \"\$tmp\" && mv -fT \"\$tmp\" \"\$ticket\" || exit 1
            flock -u 8 || exit 1
            echo '{\"event\": \"accepted\"}';"
        # 잠금은 다른 go도 잡는다. 실제 정지 여부는 주행 번호로 확인한다.
        after="
            code=\$?
            if [ \$code = 130 ] || [ \$code = 143 ] || [ \"\$(cat \"\$ticket\" 2>/dev/null)\" != '$id' ]; then
                echo '{\"event\": \"stopped\"}'
            fi
            exit \$code"
    fi
    nano "$guard docker exec $container bash /config/nano_autonomy/run.sh $(goal_args "$goal") $(map_args) ${extra[*]} ${stereo_opts[*]} $* --log $log$after" \
        2> >(grep -v 'sequence size' >&2) | python3 -u -c '
import json, os, signal, sys
signal.signal(signal.SIGINT, signal.SIG_IGN)     # Ctrl+C is for the robot, not this printer
# asked: 출발을 요청함, running: 출발했고 아직 끝났다는 기록이 없음, over: 끝났다는 기록을 받음
asked = running = over = False
def show(*words):
    try:
        print(*words)
    except OSError:                              # 출력을 받던 tee 등이 먼저 끝남
        os._exit(76 if running else 78 if asked else 77 if over else 1)
for line in sys.stdin:
    try:
        e = json.loads(line)
    except ValueError:
        continue
    t = e.get("time_utc", "")[11:19]
    if e.get("event") == "decision" and e.get("reason") != "pulse_done":
        p = e.get("pose_used") or {}
        show(t, e["command"], e["reason"], "| 앞:", e.get("corridor"), e.get("source"),
              "| 위치:", p.get("x_m"), p.get("y_m"), p.get("source"), "| 배터리:", round(e.get("battery_v") or 0, 2))
    elif e.get("event") == "connected":
        asked = True
        show("젯봇에 접속해 출발을 확인하는 중입니다")
    elif e.get("event") == "accepted":
        running = True
        show("젯봇이 출발을 받아들였습니다")
    elif e.get("event") == "stopped":
        show("다른 곳에서 보낸 정지로 주행이 끝났습니다")
    elif e.get("event") in ("start", "stop", "goal_reached", "goal_skipped_timeout", "goal_skipped", "check_error"):
        if e["event"] == "stop":                 # "(stop: ": 주행은 끝났지만 모터를 끄지 못함
            asked = running = running and " (stop: " in str(e.get("reason"))
            over = not running
        show(t, e["event"], {k: v for k, v in e.items() if k not in ("time_utc", "event", "pose")})
sys.exit(76 if running else 77 if over else 0)
' || codes=("${PIPESTATUS[@]}")
    rc="${codes[0]}"                             # ssh의 종료 코드 (75: 출발을 거절함, 255: 연결이 끊김)
    if [[ "$rc" == 0 && "${codes[1]}" != 77 ]]; then rc="${codes[1]}"; fi
    # 젯봇이 계속 갈 수 있는 경우. 76: 멈췄다는 기록 없이 끝남, 78: 출발 답을 받기 전에 출력이 끊김,
    # 255: 연결이 끊김(접속은 앞에서 확인했으므로 아무 답을 못 받았어도 출발했을 수 있음).
    # 77(끝났다는 기록을 받음)이면 끊겨도 정지하지 않는다. 그사이 출발한 다른 PC의 주행을 멈추게 된다.
    case "$mode:${codes[1]}:$rc" in
        go:78:75|go:77:*) ;;
        go:76:*|go:78:*|go:*:255) unsure=1 ;;
    esac
    if [[ -n "$unsure" && "${NANO_BRIDGE_MANAGED:-}" != 1 ]]; then     # 브리지가 켰으면 브리지가 정지한다
        echo '젯봇이 멈췄는지 확인되지 않아 정지합니다.' >&2 || true
        stop_robot >&2 || true
        rc=76
    fi
    trap - INT TERM HUP PIPE
    if [[ "$rc" == 75 ]]; then echo "$busy_message" >&2; fi
    return "$rc"
}

case "${1:-help}" in
connect)
    ssh -M -S "$control" -o ControlPersist=14400 -fnNT "$target" && echo '연결됨 (4시간 유지, 키 접속이면 끊겨도 자동 재연결).'
    ;;
start)
    need_connection
    nano "exec 8>/tmp/jetbot-driver-start.lock || exit 1
          flock -w 15 8 || exit 1
          if [ \"\$(docker inspect -f '{{.State.Running}}' $container 2>/dev/null)\" = true ]; then
              echo '드라이버 컨테이너가 실행 중이어서 다시 시작하지 않습니다.'
          else
              ~/jetbot_ros2/jetbotctl start >/dev/null || exit 1
              sleep 5
          fi"
    JETBOT_SSH_CONTROL_PATH="$control" bash "$project/ros_cameras.sh" start 2>&1 | tail -1
    for service in nano_imu nano_localizer nano_depth; do
        if nano "docker exec $container pgrep -f $service.py" >/dev/null; then
            echo "$service: 이미 실행 중"
        else
            nano "docker exec -d $container bash /config/$service/run.sh" && echo "$service: 시작"
            sleep 3
        fi
    done
    if nano 'pgrep -f nano_camera_watchdog.sh' >/dev/null; then
        echo 'camera watchdog: 이미 실행 중'
    elif nano 'test -x ~/jetbot_camera_watchdog/nano_camera_watchdog.sh'; then
        nano 'nohup ~/jetbot_camera_watchdog/nano_camera_watchdog.sh >> ~/jetbot_camera_watchdog/watchdog.log 2>&1 < /dev/null &' \
            && echo 'camera watchdog: 시작 (카메라가 멈추면 자동 재시작)'
    fi
    sleep 5
    "$0" status
    ;;
status)
    need_connection
    in_container "$ros; timeout 6 ros2 topic echo --once /jetbot/status 2>/dev/null | head -1 | cut -c1-200; timeout 6 ros2 topic echo --once /nano/pose_json 2>/dev/null | head -1 | cut -c1-200" \
        || echo '드라이버가 꺼져 있습니다: ./nano_drive.sh start'
    ;;
dry|go)
    need_connection
    mode="$1"; shift
    run_autonomy "$mode" "$@"
    ;;
stop)
    stop_robot "${NANO_RECOVERY_ID:-}" "${NANO_RECOVERY_AGE:-}"
    ;;
logs)
    need_connection
    mkdir -p "$project/captures/nano-logs"
    nano "docker exec $container tar -C /tmp/jetbot-home -cf - nano_autonomy_logs" | tar -C "$project/captures/nano-logs" -xf -
    echo "복사됨: $project/captures/nano-logs/nano_autonomy_logs"
    ;;
*)
    sed -n 2,12p "$0" | sed 's/^# \{0,1\}//'
    ;;
esac
