#!/usr/bin/env bash
# Fire-inspection web server <-> nano bridge on this laptop (rosbridge :9090, video :8081).
#   ./patrol_bridge.sh            모터를 켜지 않는 시험, 웹 방향키도 받지 않음
#   ./patrol_bridge.sh --execute  웹 목표와 방향키로 주행 (--no-teleop으로 방향키 끄기)
set -euo pipefail
project="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
if ! command -v python3 >/dev/null; then
    echo 'Python 3를 찾지 못했습니다. README의 새 PC 준비 절을 확인하세요.' >&2
    exit 1
fi
if [[ ! -r /opt/ros/jazzy/setup.bash ]]; then
    echo 'ROS 2 Jazzy를 찾지 못했습니다. /opt/ros/jazzy/setup.bash 설치 경로를 확인하세요.' >&2
    exit 1
fi
set +u
source /opt/ros/jazzy/setup.bash || { echo 'ROS 2 Jazzy 환경을 불러오지 못했습니다.' >&2; exit 1; }
set -u
source "$project/scripts/nano_env.sh"
export ROS_DOMAIN_ID=16 ROS_AUTOMATIC_DISCOVERY_RANGE=SUBNET
# Same-map peer robot (TurtleBot rosbridge): its pose/lidar/route to the nano, ours to it.
# PATROL_PEER="" turns it off.
peer="${PATROL_PEER-192.168.0.187:9090}"
cd "$project/scripts"
# Home Wi-Fi: the home room map (nano_drive.sh home map) for the web view. NANO_MAP=school|home.
if [ "${NANO_MAP:-$(case "$NANO_IP" in 192.168.35.*) echo home;; *) echo school;; esac)}" = home ]; then
    set -- --map-yaml "$project/maps/home_room/home_room.yaml" "$@"
fi
if [ -n "$peer" ]; then set -- --peer "$peer" "$@"; fi
exec python3 nano_patrol_bridge.py "$@"
