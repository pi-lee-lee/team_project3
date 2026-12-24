#!/bin/bash
# Start inside the jetbot-mini-ros2 container (/config is read-only there; logs go to ~/nano_pose_logs):
#   docker exec -d jetbot-mini-ros2 bash /config/nano_localizer/run.sh
source /opt/ros/humble/setup.bash
export PYTHONPATH=/config/pylib:$PYTHONPATH ROS_DOMAIN_ID=16
mkdir -p ~/nano_pose_logs
exec python3 -u /config/nano_localizer/nano_localizer.py --markers /config/nano_localizer/old_map-markers.json --turn-left-rate 88 --turn-right-rate 89.7     >> ~/nano_pose_logs/localizer.out 2>&1
