#!/usr/bin/env python3
"""Drive straight for a fixed time and report the IMU yaw change (forward PWM trim check).

Runs in the jetbot-mini-ros2 container next to the driver and nano_imu:
    python3 straight_test.py --seconds 7
Publishes /cmd_vel forward (linear 0.04, angular 0 -> both wheels at min_pwm with the
forward gains) and integrates /nano/imu angular_velocity.z. Only an attempted motor enable
requires a final zero velocity and disable, even if the enable response was lost.
"""
import argparse
import json
import math
import time

import rclpy
from geometry_msgs.msg import Twist
from rclpy.qos import qos_profile_sensor_data
from sensor_msgs.msg import Imu
from std_msgs.msg import String
from std_srvs.srv import SetBool


SETTLE_S = 1.5   # the caster swings when the direction changes; steady_dps skips this


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--seconds', type=float, default=7.)
    parser.add_argument('--reverse', action='store_true', help='drive backwards (linear -0.04)')
    args = parser.parse_args()
    if not 0 < args.seconds <= 10:
        raise SystemExit('--seconds must be 0-10')
    rclpy.init()
    node = rclpy.create_node('straight_test')
    enable_attempted = False
    enable = node.create_client(SetBool, '/jetbot/enable')
    s = dict(t=None, yaw=0., steady_yaw=0., start=0., driving=False, samples=0, status=None, pose=None)

    def on_imu(m):
        t = m.header.stamp.sec + m.header.stamp.nanosec * 1e-9
        if s['t'] is not None and s['driving']:
            dyaw = m.angular_velocity.z * min(max(t - s['t'], 0.), .1)
            s['yaw'] += dyaw
            if time.monotonic() - s['start'] >= SETTLE_S:   # caster has swung round by now
                s['steady_yaw'] += dyaw
            s['samples'] += 1
        s['t'] = t

    node.create_subscription(Imu, '/nano/imu', on_imu, qos_profile_sensor_data)
    node.create_subscription(String, '/jetbot/status', lambda m: s.update(status=json.loads(m.data)), 10)
    node.create_subscription(String, '/nano/pose_json', lambda m: s.update(pose=json.loads(m.data)), 10)

    def call(value):
        nonlocal enable_attempted
        if not enable.wait_for_service(timeout_sec=3):
            raise RuntimeError('no /jetbot/enable')
        if value:
            enable_attempted = True
        f = enable.call_async(SetBool.Request(data=value))
        rclpy.spin_until_future_complete(node, f, timeout_sec=3)
        return f.done() and f.result().success

    def spin(seconds, twist=None):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            if twist is not None:
                cmd.publish(twist)
            rclpy.spin_once(node, timeout_sec=.05)

    try:
        deadline = time.monotonic() + 8.
        spin(2.)
        while not isinstance(s['status'], dict) or not isinstance(s['status'].get('enabled'), bool):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RuntimeError('no motor state on /jetbot/status')
            rclpy.spin_once(node, timeout_sec=min(.05, remaining))
        if s['status']['enabled']:
            raise RuntimeError('motors already enabled by something else')
        if s['t'] is None:
            raise RuntimeError('no /nano/imu')
        before = s['pose']
        cmd = node.create_publisher(Twist, '/cmd_vel', 1)
        if not call(True):
            raise RuntimeError('enable failed')
        go = Twist()
        go.linear.x = -.04 if args.reverse else .04
        s['start'] = time.monotonic()
        s['driving'] = True
        start = s['start'] = time.monotonic()
        spin(args.seconds, go)
        driven = time.monotonic() - start
        spin(.6, Twist())
        s['driving'] = False
        spin(1.5, Twist())
        print(json.dumps(dict(reverse=args.reverse, seconds=round(driven, 2), yaw_deg=round(math.degrees(s['yaw']), 1),
                              steady_dps=round(math.degrees(s['steady_yaw']) / max(driven - SETTLE_S, .1), 2),
                              imu_samples=s['samples'], pwm_settings='see /config/settings.json',
                              pose_before=before, pose_after=s['pose'])), flush=True)
    finally:
        if enable_attempted:
            try:
                for _ in range(5):
                    cmd.publish(Twist())
                    rclpy.spin_once(node, timeout_sec=.02)
            except Exception as error:
                node.get_logger().warning('정지 속도 전송 실패: %s' % error)
            try:
                if not call(False):
                    raise RuntimeError('젯봇이 모터를 껐다고 답하지 않았습니다')
            except Exception as error:
                node.get_logger().warning('모터 끄기 실패: %s. nano_drive.sh stop으로 정지하세요.' % error)
        node.destroy_node()
        rclpy.shutdown()


if __name__ == '__main__':
    main()
