#!/usr/bin/env python3
"""Laptop bridge: the fire-inspection web server (team_project3, robot-service) <-> the nano.

The server talks to each robot through rosbridge (WebSocket JSON) and web_video_server
(HTTP JPEG). Nothing extra is installed for that: this file serves both itself, with the
standard library, and relays to the nano's ROS 2 topics (ROS_DOMAIN_ID 16) through rclpy.

  ws://<laptop>:9090   rosbridge v2 subset: advertise / subscribe (throttle_rate) / unsubscribe /
                       publish / call_service /rosapi/topics. Any ROS topic and type is relayed.
  http://<laptop>:8081 /snapshot?topic=..  and  /stream?topic=..  (JPEG / MJPEG from the nano's
                       compressed left camera)

Contract topics it makes (docs/design/INTERFACES.md of team_project3, 2.1 / 2.3), all in the
SERVER's map frame (--transform maps nano map -> server map):
  /inspection/map_pose     geometry_msgs/PoseStamped 5 Hz   rotation centre (wheel axle), not the lens
  /odom                    nav_msgs/Odometry 5 Hz          same pose (the server's "connected" check)
  /battery_state           sensor_msgs/BatteryState 1 Hz  from /jetbot/status
  /inspection/bridge_status String 1 Hz  {"navReady", "localized", "poseQuality"}
  /inspection/goal         <- {"goalId", "x", "y", "yaw"}  runs ./nano_drive.sh go x:y on the nano
                              (dry, motors off, unless --execute)
  /inspection/goal_cancel  <- {"goalId"} | "*"              "*" disables motors; SSH stop as needed
  /inspection/goal_status  -> {"goalId", "state", "code", "reason", "traveled", "arrivalError"}
  /patrol/align            <- {"cmdId", "kind", "markerId"}  START: is the pose from a fresh marker fix?
  /patrol/align_status     -> {"cmdId", "state", "code", "reason", "error"}

  python3 scripts/nano_patrol_bridge.py [--execute] [--transform config/server_map_transform.json]

Register the nano in the web admin (로봇 등록) with config like
  {"kind": "PATROL", "rosbridgeUrl": "ws://<laptop>:9090", "videoUrl": "http://<laptop>:8081",
   "topics": {"image": "/stereo/left/image_raw", "camera": "/stereo/left/camera_info"}}
"""

import argparse
import base64
from collections import deque
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib
import json
import math
import os
from pathlib import Path
import queue
import re
import signal
import shutil
import socket
import struct
import subprocess
import threading
import time
import uuid

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parent
DEFAULT_MAP = PROJECT.parent / 'maps/old_map.yaml'
WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'
FIX_FRESH_S = 5.          # align START: a marker fix this recent counts as aligned
LOCALIZED_MAX_STD_M = .15


# ---- pure helpers (tested without ROS) ---------------------------------------------------
class MapTransform:
    """server = R(yaw) * nano + (x, y); yaw_server = yaw_nano + yaw."""

    def __init__(self, x=0., y=0., yaw_deg=0.):
        self.x, self.y, self.yaw = float(x), float(y), math.radians(float(yaw_deg))

    @classmethod
    def load(cls, path):
        if path is None or not Path(path).exists():
            return cls()
        d = json.loads(Path(path).read_text())
        return cls(d.get('x', 0.), d.get('y', 0.), d.get('yaw_deg', 0.))

    def to_server(self, x, y, yaw=0.):
        c, s = math.cos(self.yaw), math.sin(self.yaw)
        return self.x + c * x - s * y, self.y + s * x + c * y, wrap(yaw + self.yaw)

    def to_nano(self, x, y, yaw=0.):
        c, s = math.cos(self.yaw), math.sin(self.yaw)
        dx, dy = x - self.x, y - self.y
        return c * dx + s * dy, -s * dx + c * dy, wrap(yaw - self.yaw)


AVOID_FRESH_S = 5.    # marks/route from the last check: checks come every ~1-3 s while driving


INITIAL_POSE_FILE = PROJECT / 'captures' / 'initial_pose.json'   # web start pose for the next home run



# The nano for the peer's Nav2 obstacle layer: its body as points in the map frame (2026-12-22).
# The nano sits below the TurtleBot's lidar, so the lidar never marks it; these points do.
PEER_CLOUD_TOPIC = '/peer_cloud'
PEER_CLOUD_Z_M = .1


def body_points(x, y, radius_m):
    """A filled disc of points: the center, a ring at half radius and a ring at the edge."""
    pts = [(x, y)]
    for r, n in ((radius_m * .5, 6), (radius_m, 12)):
        pts += [(x + r * math.cos(2 * math.pi * k / n), y + r * math.sin(2 * math.pi * k / n)) for k in range(n)]
    return pts


def peer_cloud_msg(points, stamp_s, frame='map', z=PEER_CLOUD_Z_M):
    """A rosbridge JSON sensor_msgs/PointCloud2 (x, y, z float32) of map-frame points."""
    data = b''.join(struct.pack('<fff', px, py, z) for px, py in points)
    sec = int(stamp_s)
    return dict(header=dict(stamp=dict(sec=sec, nanosec=int((stamp_s - sec) * 1e9)), frame_id=frame),
                height=1, width=len(points), is_bigendian=False, point_step=12, row_step=12 * len(points),
                is_dense=True, data=base64.b64encode(data).decode(),
                fields=[dict(name=n, offset=4 * i, datatype=7, count=1) for i, n in enumerate('xyz')])

def wrap(a):
    return math.atan2(math.sin(a), math.cos(a))


STOP_CODES = {
    'goal_reached': ('SUCCEEDED', ''),
    'goal_skipped_timeout': ('ABORTED', 'NO_PROGRESS'),
    'time_limit': ('ABORTED', 'NO_PROGRESS'),
    'no_clear_way': ('ABORTED', 'BLOCKED_NO_PATH'),
    'goal_turns_exhausted': ('ABORTED', 'NAV_FAILED'),
    'contacts': ('ABORTED', 'NAV_FAILED'),
    'interrupted': ('CANCELED', ''),
}


DRIVE_RESUMES = 2       # a run that died on an error (check_error, no stop line) is started again


def drive_crashed(reason):
    """nano_autonomy ended on an error rather than on the goal: no stop line, or check_error."""
    return reason is None or reason.startswith('check_error')


def stop_status(reason, dry):
    """(state, code) for nano_autonomy's stop reason."""
    if dry:
        return 'ABORTED', 'DRY_RUN'
    if reason == DRIVE_BUSY:
        return 'ABORTED', 'BUSY'
    for key, value in STOP_CODES.items():
        if reason.startswith(key):
            return value
    if reason.startswith('battery'):
        return 'ABORTED', 'BATTERY_LOW'
    return 'ABORTED', 'NAV_FAILED'


def parse_drive_line(line):
    """nano_drive.sh output -> ('stop', reason) | ('pose', (x, y)) | None."""
    m = re.match(r"^\d\d:\d\d:\d\d stop \{'reason': (['\"])(.*?)\1", line)
    if m:
        return 'stop', m.group(2)
    m = re.search(r'위치: (-?[\d.]+) (-?[\d.]+) ', line)
    if m:
        return 'pose', (float(m.group(1)), float(m.group(2)))
    return None


def bridge_status(pose, status_age_s, now_age_s=0.):
    """The contract's bridge status from the nano's pose report."""
    nav = status_age_s is not None and status_age_s < 3.
    std = (pose or {}).get('std_m')
    localized = bool(pose and pose.get('x_m') is not None and std is not None and std <= LOCALIZED_MAX_STD_M
                     and now_age_s < 2.)
    return {'navReady': nav, 'localized': localized, 'poseQuality': None if std is None else round(std, 3)}


def align_result(kind, pose):
    """(state, code, reason, error) for /patrol/align with the nano's current pose."""
    if kind != 'START':
        return 'ABORTED', 'UNSUPPORTED', '%s 정렬은 아직 없음' % kind, None
    p = pose or {}
    since = p.get('since_marker_s')
    if p.get('source') == 'marker' or (since is not None and since <= FIX_FRESH_S):
        return 'SUCCEEDED', '', '', {'xy': 0., 'yaw': 0.}
    return 'ABORTED', 'MARKER_NOT_FOUND', '최근 %s초 안에 본 마커가 없음' % FIX_FRESH_S, None


TELEOP_HOLD_S = .35        # no key message this long: stop (the web repeats every 100 ms)
TELEOP_RELEASE_S = 5.      # idle this long: motors off, /cmd_vel publisher removed
TELEOP_OFF_RETRY_S = 1.    # 모터가 꺼진 것을 확인할 때까지 끄기를 다시 보내는 간격
TELEOP_OFF_WAIT_S = 10.    # 방향키 조종 뒤 출발하는 목표가 모터 꺼짐을 기다리는 시간
TELEOP_LET_GO_S = .5       # 전체 취소 때 누르고 있던 방향키는 이만큼 끊겨야 손을 뗀 것으로 본다
TELEOP_LINEAR, TELEOP_ANGULAR = .04, .5   # the nano's drive magnitudes (nano_autonomy twist_values)


def teleop_command(linear, angular):
    """Web arrow keys (0.18 m/s, 0.9 rad/s) -> the nano's fixed forward and turn commands."""
    lin = math.copysign(TELEOP_LINEAR, linear) if abs(linear) > 1e-3 else 0.
    ang = math.copysign(TELEOP_ANGULAR, angular) if abs(angular) > 1e-3 else 0.
    return lin, ang


# ---- WebSocket (RFC 6455, server side, text frames) ----------------------------------------
def ws_accept_key(key):
    return base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()


def ws_frame(text):
    data = text.encode()
    n = len(data)
    if n < 126:
        head = struct.pack('!BB', 0x81, n)
    elif n < 65536:
        head = struct.pack('!BBH', 0x81, 126, n)
    else:
        head = struct.pack('!BBQ', 0x81, 127, n)
    return head + data


def ws_read_frame(read):
    """(opcode, payload bytes) from read(n) (blocking), client frames are masked."""
    b0, b1 = read(2)
    opcode, masked, n = b0 & 0x0F, b1 & 0x80, b1 & 0x7F
    if n == 126:
        n = struct.unpack('!H', read(2))[0]
    elif n == 127:
        n = struct.unpack('!Q', read(8))[0]
    mask = read(4) if masked else b'\0\0\0\0'
    payload = bytearray(read(n))
    for i in range(n):
        payload[i] ^= mask[i % 4]
    return opcode, bytes(payload), bool(b0 & 0x80)


def to_json_value(value):
    """rosbridge JSON for a converted message value (uint8[] as base64, like rosbridge)."""
    if isinstance(value, (bytes, bytearray)):
        return base64.b64encode(bytes(value)).decode()
    if isinstance(value, dict):
        return {k: to_json_value(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [to_json_value(v) for v in value]
    if hasattr(value, 'tolist'):
        return value.tolist()
    if hasattr(value, 'typecode'):          # array.array
        return base64.b64encode(value.tobytes()).decode() if value.typecode == 'B' else list(value)
    if isinstance(value, float) and not math.isfinite(value):
        return None
    return value


# ---- peer robot (TurtleBot) over its rosbridge -------------------------------------------------
PEER_RADIUS_M = .22      # TurtleBot3 Waffle Pi: Nav2 robot_radius
PEER_FRESH_S = 2.        # pose older than this: the peer is not shown to the nano
PEER_GRID_M = .05        # its lidar points thinned to this grid
PEER_REACH_M = 3.        # ... and to this far from the nano
NANO_RADIUS_M = .125     # sent to the peer: the nano's footprint


def ws_client_connect(host, port, timeout=5.):
    """A websocket client socket (handshake done)."""
    import socket
    sock = socket.create_connection((host, port), timeout=timeout)
    key = base64.b64encode(os.urandom(16)).decode()
    sock.sendall(('GET / HTTP/1.1\r\nHost: %s:%d\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n'
                  'Sec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n' % (host, port, key)).encode())
    head = b''
    while b'\r\n\r\n' not in head:
        chunk = sock.recv(1)
        if not chunk:
            raise ConnectionError('closed during handshake')
        head += chunk
    if b' 101 ' not in head.split(b'\r\n', 1)[0]:
        raise ConnectionError(head.split(b'\r\n', 1)[0].decode(errors='replace'))
    sock.settimeout(None)
    return sock


def ws_client_frame(text):
    """A masked text frame (client to server)."""
    data = text.encode()
    mask = os.urandom(4)
    n = len(data)
    head = bytes([0x81]) + (bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + struct.pack('>H', n)
                            if n < 65536 else bytes([0x80 | 127]) + struct.pack('>Q', n))
    return head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data))


class Sender:
    """보내기만 맡는 스레드. 상대가 받지 않아도 정지와 방향키 처리가 기다리지 않는다.
    보내기가 막히거나 밀리면 연결을 끊어 다시 연결하게 한다."""

    def __init__(self, sock, limit=200):
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDTIMEO, struct.pack('ll', 2, 0))
        self.sock, self.waiting = sock, queue.Queue(limit)
        threading.Thread(target=self._run, daemon=True).start()

    def send(self, data):
        try:
            self.waiting.put_nowait(data)
        except queue.Full:
            self.close()

    def close(self):
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.waiting.put_nowait(None)     # 보낼 것을 기다리던 스레드를 끝낸다
        except queue.Full:
            pass

    def _run(self):
        while True:
            data = self.waiting.get()
            if data is None:
                return
            try:
                self.sock.sendall(data)
            except OSError:
                self.close()
                return


PEER_ROUTE_STEP_M = .1   # its planned route thinned to this spacing
PEER_ROUTE_MAX_S = 180.  # a route older than this is dropped
PEER_ROUTE_DONE_M = .3   # ... and when the peer is this near its end
DODGE_MARGIN_M = .12     # the nano stands idle on the peer's route: move this far clear of its body
DODGE_RADII_M = (.3, .45, .6, .8, 1.)   # spots tried around the nano, nearest first,
DODGE_STEP_DEG = 30      # ... every this many degrees
DODGE_VIEW_M, DODGE_VIEW_DEG = 1.5, 40.   # not in front of the peer at its goal (its camera view)
DODGE_AGAIN_S = 15.      # after a dodge drive, not again this soon
DODGE_POSE_STD_M = .15   # only on a pose this good (a marker fix not long ago)


def remaining_route(route, pose):
    """The part of a route (map x, y list) from the point nearest pose on, thinned to
    PEER_ROUTE_STEP_M; [] once pose is within PEER_ROUTE_DONE_M of its end."""
    if len(route) < 2 or pose is None:
        return []
    if math.hypot(route[-1][0] - pose[0], route[-1][1] - pose[1]) <= PEER_ROUTE_DONE_M:
        return []
    # Theta* (the TurtleBot's planner) gives few vertices joined by long straight legs:
    # fill the legs in at PEER_ROUTE_STEP_M first, then cut at the point nearest pose.
    dense = [tuple(route[0])]
    for a, b in zip(route, route[1:]):
        n = max(1, int(math.hypot(b[0] - a[0], b[1] - a[1]) / PEER_ROUTE_STEP_M))
        dense += [(a[0] + (b[0] - a[0]) * k / n, a[1] + (b[1] - a[1]) * k / n) for k in range(1, n + 1)]
    i = min(range(len(dense)), key=lambda k: math.hypot(dense[k][0] - pose[0], dense[k][1] - pose[1]))
    out = [dense[i]]
    for q in dense[i + 1:]:
        if math.hypot(q[0] - out[-1][0], q[1] - out[-1][1]) >= PEER_ROUTE_STEP_M - 1e-9:
            out.append(q)
    if out[-1] != dense[-1]:
        out.append(dense[-1])
    return [[round(x, 3), round(y, 3)] for x, y in out]


def dodge_spot(planner, nano_xy, route, peer_xy, clear_m=PEER_RADIUS_M + NANO_RADIUS_M + DODGE_MARGIN_M,
               end_yaw=None):
    """Where the idle nano should go so the peer's remaining route (map x, y list, from the
    peer on) passes clear of it: None when it already does or no spot is free. Spots around
    the nano, nearest first, off the map's walls, reached straight, clear of the route, the
    peer and the route's end (where the peer will stand), and with end_yaw (its arrival
    heading) not in front of it there: that is the marker it came to photograph."""
    if not route or min(math.hypot(q[0] - nano_xy[0], q[1] - nano_xy[1]) for q in route) >= clear_m:
        return None
    end = route[-1]
    for r in DODGE_RADII_M:
        for k in range(0, 360, DODGE_STEP_DEG):
            x = nano_xy[0] + r * math.cos(math.radians(k))
            y = nano_xy[1] + r * math.sin(math.radians(k))
            if planner.blocked[planner.cell(x, y)] or not planner.line_clear(nano_xy, (x, y)):
                continue
            if min(math.hypot(q[0] - x, q[1] - y) for q in route) < clear_m + .05:
                continue
            if math.hypot(peer_xy[0] - x, peer_xy[1] - y) < clear_m or math.hypot(end[0] - x, end[1] - y) < clear_m + .1:
                continue
            if end_yaw is not None and math.hypot(x - end[0], y - end[1]) < DODGE_VIEW_M:
                off = math.atan2(y - end[1], x - end[0]) - end_yaw
                if abs(math.degrees(math.atan2(math.sin(off), math.cos(off)))) < DODGE_VIEW_DEG:
                    continue
            return (round(x, 3), round(y, 3))
    return None


def peer_message(peer_pose, peer_pts, nano_xy, name='waffle-pi', route=()):
    """What the nano gets about the peer: its footprint and its lidar points near the nano
    (thinned; none on the nano itself, which a lidar at nano height would see)."""
    robots = [dict(name=name, x=round(peer_pose[0], 3), y=round(peer_pose[1], 3),
                   yaw_deg=round(math.degrees(peer_pose[2]), 1), radius_m=PEER_RADIUS_M)]
    cells = set()
    for x, y in peer_pts:
        if nano_xy is not None:
            d = math.hypot(x - nano_xy[0], y - nano_xy[1])
            if d > PEER_REACH_M or d < NANO_RADIUS_M + .1:
                continue
        cells.add((round(x / PEER_GRID_M), round(y / PEER_GRID_M)))
    return dict(robots=robots, pts=[[round(cx * PEER_GRID_M, 3), round(cy * PEER_GRID_M, 3)] for cx, cy in sorted(cells)],
                route=remaining_route(list(route), peer_pose))


# ---- the bridge -----------------------------------------------------------------------------

TELEOP_OFF_UNCONFIRMED = '방향키 조종 뒤 젯봇 모터가 꺼졌는지 확인하지 못했습니다'
STOP_UNCONFIRMED = '젯봇의 정지를 확인하지 못해 출발하지 않았습니다'
BUSY_EXIT = 75       # nano_drive.sh go: 젯봇에서 이미 주행 중이거나 정지 처리 중이라 출발하지 않음
DRIVE_BUSY = '젯봇이 이미 주행 중이거나 정지 처리 중이어서 출발하지 않았습니다'
SSH_CUT_EXIT = 255   # ... 출발을 요청한 SSH가 끊김 (처음부터 접속하지 못하면 1)
DRIVE_ACCEPTED = '젯봇이 출발을 받아들였습니다'    # ... 원격 확인을 통과한 직후 출력
DRIVE_STOPPED = '다른 곳에서 보낸 정지로 주행이 끝났습니다'    # ... 정지 명령 때문에 끝났을 때 출력
STOP_NOT_DONE = ' (stop: '    # nano_autonomy.py의 종료 기록: 주행은 끝났지만 모터를 끄지 못함
SERVER_LOST_S = 5.   # 웹 서버 연결이 이만큼 끊기면 이 브리지가 시작한 주행을 멈춘다


def startup_errors(port, video_port, map_yaml):
    errors = []
    if os.environ.get('ROS_DISTRO') != 'jazzy' or os.environ.get('ROS_VERSION') != '2':
        errors.append('ROS 2 Jazzy 환경이 아닙니다. source /opt/ros/jazzy/setup.bash 를 먼저 실행하세요.')
    packages = ['numpy', 'cv2', 'rclpy', 'rosidl_runtime_py.convert', 'rosidl_runtime_py.set_message',
                'rosidl_runtime_py.utilities', 'geometry_msgs.msg', 'nav_msgs.msg', 'sensor_msgs.msg',
                'std_msgs.msg', 'std_srvs.srv']
    if map_yaml:
        packages.append('yaml')
        if not Path(map_yaml).is_file():
            errors.append(f'지도 파일이 없습니다: {Path(map_yaml).resolve()} (경로는 --map-yaml로 지정하세요.)')
    for package in packages:
        try:
            importlib.import_module(package)
        except (ImportError, OSError, ValueError, RuntimeError) as error:
            errors.append(f'파이썬 패키지를 불러오지 못했습니다: {package} ({error})')
    if not errors:
        try:
            importlib.import_module('nano_autonomy')
            if map_yaml:
                importlib.import_module('rviz_room_publisher')
        except (ImportError, OSError, ValueError, RuntimeError) as error:
            errors.append(f'젯봇 모듈을 불러오지 못했습니다. scripts와 src 폴더를 확인하세요. ({error})')
    if not shutil.which('ssh'):
        errors.append('SSH 클라이언트가 없습니다. openssh-client 설치 여부를 확인하세요.')
    if port == video_port or not all(1 <= p <= 65535 for p in (port, video_port)):
        errors.append(f'중계({port})와 영상({video_port}) 포트는 1~65535 사이의 서로 다른 값이어야 합니다.')
    return errors


def open_ports(port, video_port, handler):
    """검사에 사용한 소켓을 그대로 써서 실행 직전 포트를 뺏기지 않게 한다."""
    ws = socket.socket()
    video = None
    label = f'중계 TCP {port} (--port)'
    try:
        ws.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        ws.bind(('0.0.0.0', port))
        label = f'영상 TCP {video_port} (--video-port)'
        video = ThreadingHTTPServer(('0.0.0.0', video_port), handler, bind_and_activate=False)
        video.server_bind()
        return ws, video
    except OSError as error:
        ws.close()
        if video is not None:
            video.server_close()
        raise SystemExit(f'{label} 포트를 열 수 없습니다. 다른 프로그램의 사용 여부와 권한을 확인하세요. ({error})') from error


def ssh_available():
    try:
        return subprocess.run(['ssh', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=2',
                               '-o', 'ControlPath=' + os.environ.get('JETBOT_SSH_CONTROL_PATH', '/tmp/jetbot-small-area'),
                               os.environ.get('JETBOT_SSH_TARGET', 'ros2'), 'true'],
                              timeout=3, stderr=subprocess.DEVNULL).returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return False


class Drive:
    def __init__(self, goal_id):
        self.goal_id = goal_id  # None은 비켜 주기
        self.ticket = uuid.uuid4().hex     # 같은 목표의 재시도에만 재사용한다
        self.asked_at = None    # 처음 출발을 요청한 때
        self.resume = False
        self.external_stop = False
        self.recovering = False
        self.cancelled = threading.Event()
        self.stop_failed = False
        self.proc = None
        self.running = False    # 젯봇에서 주행이 시작됐고 아직 끝났다는 기록이 없음
        self.over = False       # 젯봇에서 주행이 끝났다는 기록을 받았음


class DriveControl:
    """목표 등록부터 재시도까지 같은 취소 표시를 쓴다. SSH와 프로세스 시작은 잠금 밖에서 한다."""

    def __init__(self, stop, clock=time.monotonic, *, disable=lambda: None, warn=lambda msg: None, dry=False,
                 recover=None):
        self.stop, self.clock = stop, clock
        self.recover = recover
        self.disable, self.warn = disable, warn
        self.dry = dry          # 모터를 켜지 않는 시험 주행만 함
        self.closing = threading.Event()
        self.cv = threading.Condition()
        self.current = None
        self.cancelled_ids = deque(maxlen=100)
        self.starting = self.stopping = False
        self.enabled = self.status_t = None
        self.stopped = self.stop_failed = self.reenabled = False
        self.saw_off = False
        self.releasing, self.off_at = None, -math.inf   # 방향키 조종을 마치고 모터 꺼짐을 확인하는 중
        self.stopped_at = None

    def status(self, enabled):
        with self.cv:
            if not isinstance(enabled, bool):
                if self.enabled is True:
                    return                  # 꺼졌다는 상태가 올 때까지는 켜져 있는 것으로 본다
                enabled = None
            now = self.clock()
            if enabled is False:
                self.saw_off = True
                self.reenabled = False
                self._end_release()
            if enabled is True:
                if self.stopping and self.saw_off:
                    self.reenabled = True
                # 상태 수신만으로 정지하지 않는다. 다음 전체 취소에서 다시 판단한다.
                if self.saw_off or (self.stopped_at is not None and now - self.stopped_at > 3.):
                    self.stopped = False
                self.saw_off = False
            self.enabled, self.status_t = enabled, now

    def _remember_cancel(self, goal_id):
        if goal_id is None or goal_id == '*':
            return
        if goal_id in self.cancelled_ids:
            self.cancelled_ids.remove(goal_id)
        self.cancelled_ids.append(goal_id)

    def reserve(self, goal_id):
        with self.cv:
            if goal_id in self.cancelled_ids:
                return None, 'CANCELED'
            job = self.current
            if job is not None and job.goal_id == goal_id:
                # 취소·정지 실패는 이미 대기 중인 주행 스레드가 한 번만 보고한다.
                return None, None if job.cancelled.is_set() or job.stop_failed else 'ACTIVE'
            if self.stop_failed:
                return None, 'NAV_FAILED'
            # 방향키 조종 뒤 모터 끄기를 확인하는 중이면 목표는 start에서 기다렸다 출발하고, 비켜 주기는 하지 않는다.
            if job is not None or (goal_id is None and self.releasing):
                return None, 'BUSY'
            self.current = Drive(goal_id)
            return self.current, 'ACTIVE'

    def start(self, job, spawn):
        with self.cv:
            self.cv.wait_for(lambda: not self.stopping or job.stop_failed or job.cancelled.is_set())
            self.cv.wait_for(lambda: not self.releasing or job.cancelled.is_set(), TELEOP_OFF_WAIT_S)
            if self.closing.is_set() or job.cancelled.is_set() or self.current is not job:
                job.cancelled.set()
                return None
            if job.stop_failed:
                raise RuntimeError(STOP_UNCONFIRMED)
            if job.resume and self._on_again():
                raise RuntimeError(STOP_UNCONFIRMED)
            if self.releasing:
                raise RuntimeError(TELEOP_OFF_UNCONFIRMED)
            self.starting = True
            job.running = job.over = False
            self.stopped = self.reenabled = self.saw_off = False
            self.stopped_at = None
        proc = None
        try:
            proc = spawn()
            return proc
        finally:
            with self.cv:
                self.starting = False
                self.cv.notify_all()
                job.proc = proc
                if proc is not None and job.cancelled.is_set():
                    terminate_drive(proc)

    def finish(self, job, state=None):
        with self.cv:
            if self.current is not job:
                return False
            if job.cancelled.is_set() or state == 'CANCELED':
                self._remember_cancel(job.goal_id)
            self.current = None
            return True

    def busy(self):
        with self.cv:
            return self.current is not None or self.stopping or self.stop_failed or self.releasing is not None

    def teleop_block_reason(self, driving=False):
        """driving: 이미 방향키로 움직이는 중(모터를 켠 것이 이 브리지)."""
        with self.cv:
            if self.stop_failed:
                return '젯봇 정지를 확인하지 못해 방향키를 무시합니다. SSH 연결을 확인하세요.'
            if self.releasing:
                return '방향키 조종을 마치고 모터 끄기를 확인하고 있습니다.'
            if self.current is not None or self.stopping:
                return '주행 또는 SSH 정지 처리 중에는 방향키를 무시합니다'
            # 상태가 끊겨도 마지막에 켜져 있었으면 막는다. 다른 주행이 계속되고 있을 수 있다.
            if not driving and self.enabled is True:
                return '다른 곳에서 젯봇 모터를 켜 두어 방향키를 무시합니다. 먼저 정지하세요.'
            return None

    def teleop_started(self):
        with self.cv:
            self.reenabled = self.saw_off = False
            self.stopped, self.stopped_at = False, None

    def _end_release(self):
        self.releasing = None
        self.cv.notify_all()

    def release_teleop(self, send_off, *, begin=False):
        """발행기는 바로 반납하고, 모터가 꺼진 것을 확인할 때까지 끄기를 다시 보낸다(보내지 못함, 실패 응답, 답 없음)."""
        with self.cv:
            now = self.clock()
            if not begin and (self.releasing is None or now - self.off_at < TELEOP_OFF_RETRY_S):
                return
            previous = self.releasing
            release = self.releasing = object()
            self.off_at = now

            def answered(ok):
                with self.cv:
                    if ok and self.releasing is release:     # 마지막 끄기 요청의 답만 받는다
                        self._end_release()
            if send_off(answered) is False and not begin and self.releasing is release:
                self.releasing = previous     # 재전송하지 못했으면 앞의 요청이 마지막이다

    def _driving(self, job):
        """정지를 보내야 하는 주행인지. 끝났다는 기록을 받은 주행에 보내면 그사이 출발한 다른 PC의 주행을 멈춘다."""
        return not self.dry and (self.starting or (job.proc is not None and not job.over))

    def _mark_cancelled(self, job):
        job.cancelled.set()
        self.cv.notify_all()
        if self.dry and job.proc is not None:       # 시험 주행은 정지를 보내지 않고 이 PC의 실행만 끝낸다
            terminate_drive(job.proc)

    def cancel(self, goal_id, teleop=False):
        with self.cv:
            job = self.current
            if goal_id != '*' and (job is None or job.goal_id is None or job.goal_id != goal_id):
                self._remember_cancel(goal_id)
                return False
            now = self.clock()
            # 아직 시작하지 않았거나 이미 끝난 목표의 개별 취소는 표시만 한다.
            started = False
            if job is not None and not job.cancelled.is_set():
                started = self._driving(job)
                self._mark_cancelled(job)
            if goal_id != '*' and not started:
                return True
            teleop = teleop or self.releasing is not None
            self._end_release()
            self.disable()  # 응답을 기다리지 않는 모터 끄기 요청
            if started and job.proc is not None:
                terminate_drive(job.proc)
            unknown = self.status_t is None or now - self.status_t > 3. or self.enabled is None
            needed = started or teleop or self.enabled is True or unknown
            ready = self.stopped_at is None or now - self.stopped_at >= 10.
            if not self.stopping and needed and ready and not self.stopped:
                self.begin_stop(now)
            return True

    def cancel_own(self):
        """이 브리지가 시작한 주행만 취소한다. 다른 PC나 터미널에서 시작한 주행은 건드리지 않는다."""
        with self.cv:
            job = self.current
            if job is None or job.cancelled.is_set():
                return False
            if self._driving(job):
                return self.cancel('*')
            self._mark_cancelled(job)
            return True

    def ended(self, job, cut=False):
        """로컬 실행이 끝났다. 끝났다는 기록이 없으면 SSH만 끊기고 젯봇이 계속 갈 수 있으므로 바로 정지하고,
        정지를 확인할 때까지 새 주행을 막는다. 그 밖에는 남은 주행이 없으니 뒤늦은 취소로 다른 PC의 주행을 멈추지 않는다.
        cut: SSH가 끊겼으면 젯봇의 답을 하나도 못 받았어도 출발했을 수 있어 똑같이 정지한다."""
        with self.cv:
            job.proc = None
            left, job.running = job.running or (cut and not job.over), False
            if self.dry or not left or job.cancelled.is_set():
                return
            self.disable()
            if not self.stopping:
                job.recovering = True
                self.begin_stop(self.clock(), job)

    def settled(self, job):
        """이 주행 때문에 시작한 정지를 기다린다. 정지를 확인하지 못했으면 False."""
        with self.cv:
            self.cv.wait_for(lambda: not self.stopping or job.stop_failed or job.cancelled.is_set())
            return not job.stop_failed and not self._on_again()

    def _on_again(self):
        """정지하는 동안 다른 곳에서 모터를 다시 켰고 아직 꺼지지 않았는지."""
        return self.reenabled and self.enabled is True

    def begin_stop(self, now, recovery=None):
        # 호출자는 cv를 잡은 상태에서 중복 정지 여부를 확인한다.
        self.stopping = True
        self.reenabled = False
        self.saw_off = self.saw_off or self.enabled is False
        threading.Thread(target=self._stop, args=(now, recovery), daemon=False).start()

    def _stop(self, requested_at, recovery):
        ok = warned = False
        try:
            with self.cv:
                self.cv.wait_for(lambda: not self.starting)
            while True:
                ok = self.recover(recovery) if recovery is not None and self.recover else self.stop()
                with self.cv:
                    if ok:
                        if recovery is not None and not recovery.external_stop:
                            recovery.resume = True     # 출발 답을 잃었어도 이제 주행 번호가 기록됐다
                        break
                    self.stop_failed = True
                    # 재시도가 먼저 성공해도 첫 실패 때 기다리던 목표는 출발시키지 않는다.
                    if self.current is not None and not self.current.cancelled.is_set():
                        self.current.stop_failed = True
                    self.cv.notify_all()
                retry_at = self.clock() + 10.
                if not warned and retry_at >= requested_at + 60.:
                    if self.closing.wait(max(0., requested_at + 60. - self.clock())):
                        break
                    self.warn('1분 동안 SSH 정지에 실패했습니다. SSH 연결을 확인하세요. 정지를 계속 시도합니다.')
                    warned = True
                if self.closing.wait(max(0., retry_at - self.clock())):
                    break
                with self.cv:
                    if self.closing.is_set():
                        break
                self.disable()
        finally:
            with self.cv:
                self.stopping = False
                self.stop_failed = not ok
                self.stopped = ok and not self.reenabled
                self.stopped_at = self.clock() if ok else None
                self.cv.notify_all()

    def shutdown(self, teleop=False, pump=None):
        """이 브리지가 움직이던 것을 정지하고 기다린다. 정지를 확인하지 못했으면 False."""
        with self.cv:
            self.closing.set()
            if self.stopping:
                # 정지 작업이 끝나도 대기하던 목표가 출발하지 않도록 한다.
                if self.current is not None:
                    self.current.cancelled.set()
                    self.cv.notify_all()
            elif teleop or self.releasing is not None:
                self.cancel('*', teleop)
            else:
                self.cancel_own()
            stopping = self.stopping
        # 정지 중에도 상태 콜백이 cv를 잡고 모터 재활성화를 알릴 수 있어야 한다.
        while pump is not None:
            with self.cv:
                if not self.stopping:
                    break
            try:
                pump()
            except Exception as error:
                self.warn('종료 중 모터 상태 수신 실패: %s' % error)
                with self.cv:
                    self.cv.wait_for(lambda: not self.stopping)
                return False
        with self.cv:
            self.cv.wait_for(lambda: not self.stopping)
            # 정지하지 않았으면 다른 PC의 주행일 수 있으므로 켜진 모터를 문제로 보지 않는다.
            return not self.stop_failed and not (stopping and self._on_again())


class ServerLink:
    """웹에서 멈출 수 없는 상태로 계속 가지 않게, 서버 연결이 모두 끊긴 채 SERVER_LOST_S가 지나면 멈춘다."""

    def __init__(self, drives, clock=time.monotonic):
        self.drives, self.clock = drives, clock
        self.lost_at = None

    def tick(self, connected):
        now = self.clock()
        if connected:
            self.lost_at = None
        elif self.lost_at is None:
            self.lost_at = now
        elif now - self.lost_at >= SERVER_LOST_S:
            return self.drives.cancel_own()
        return False


def terminate_drive(proc):
    # 셸과 그 아래 SSH·출력 파이프를 함께 끝낸다. 원격 정지는 별도 스레드가 맡는다.
    if proc.poll() is None:
        try:
            os.killpg(proc.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass


def run_drive(drives, job, cmd):
    job.recovering = False

    def spawn():
        if job.asked_at is None:
            job.asked_at = time.monotonic()
        return subprocess.Popen(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding='utf-8', errors='replace', cwd=str(PROJECT),
            start_new_session=True, env=dict(os.environ, NANO_BRIDGE_MANAGED='1', NANO_DRIVE_ID=job.ticket,
                                             NANO_RESUME='1' if job.resume else '0'))
    proc = drives.start(job, spawn)
    if proc is None:
        return None
    reason = None
    try:
        with proc:
            for line in proc.stdout:
                line = line.strip()
                parsed = parse_drive_line(line)
                if parsed and parsed[0] == 'stop':
                    reason = parsed[1]
                    # 모터를 끄지 못하고 끝났으면 아직 끝나지 않은 것으로 보고 ended에서 정지한다.
                    job.running = job.running and STOP_NOT_DONE in reason
                    job.over = not job.running
                elif line == DRIVE_ACCEPTED:
                    job.resume = True
                    job.running = True
                elif line == DRIVE_STOPPED:
                    job.external_stop = True
    finally:
        drives.ended(job, cut=proc.returncode == SSH_CUT_EXIT)
    if job.external_stop and drive_crashed(reason):
        return 'interrupted'            # 누군가 정지했으므로 오류로 끝난 주행처럼 다시 출발하지 않는다
    return DRIVE_BUSY if proc.returncode == BUSY_EXIT else reason


def drive_with_pause(drives, job, cmd, dodge):
    reason = run_drive(drives, job, cmd)
    # 정지 응답까지 잃으면 외부 정지가 아니었다고 확인할 수 없다.
    if job.recovering and not drives.settled(job):
        dodge['paused'] = True
    if job.external_stop or (reason or '').startswith('interrupted'):
        dodge['paused'] = True
        if drive_crashed(reason):
            return 'interrupted'
    return reason


def release_idle_keys(tele, drives, drop, send_off, zero, now):
    """모터 끄기를 다시 시도하는 동안에는 조종용 발행기를 남겨 두지 않는다."""
    if tele['pub'] is None:
        drives.release_teleop(send_off)
        return
    idle = now - tele['last']
    if idle > TELEOP_RELEASE_S:
        drop()       # 속도 0을 보내고 발행기를 반납한다
        drives.release_teleop(send_off, begin=True)
    elif idle > TELEOP_HOLD_S:
        tele['pub'].publish(zero())


def nano_stop(node, recovery=None):
    """SSH 정지 결과를 반환한다. 시간 초과 시 로컬 SSH도 함께 종료한다.
    recovery: SSH가 끊긴 주행. 출발을 요청한 뒤에 다른 곳에서 정지했는지도 확인한다."""
    env = dict(os.environ, NANO_RECOVERY_ID='')
    if recovery is not None:
        env.update(NANO_RECOVERY_ID=recovery.ticket,
                   NANO_RESUME='1' if recovery.resume else '0',
                   NANO_RECOVERY_AGE=str(math.ceil(time.monotonic() - recovery.asked_at)))
    try:
        proc = subprocess.Popen([str(PROJECT / 'nano_drive.sh'), 'stop'], cwd=str(PROJECT),
                                start_new_session=True, env=env)
        try:
            code = proc.wait(timeout=45)
            if code == 79 and recovery is not None:
                recovery.external_stop = True
                return True
            return code == 0
        except subprocess.TimeoutExpired:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            proc.wait()
            node.get_logger().warning('nano stop: SSH 정지 시간 초과')
    except OSError as error:
        node.get_logger().warning('nano stop: %r' % error)
    return False


class EndSignal:
    """Ctrl+C, 종료 신호, 터미널 창 닫기를 모두 같은 방법으로 끝내게 한다.

    신호가 온 순간에는 표시만 남긴다. 하던 일을 끊으면 막 시작하던 정지가 빠질 수 있고, 신호가 여러 번 와도
    진행 중인 정지가 끊기지 않아야 한다. main이 표시를 보고 주행을 정지한 뒤 끝낸다."""

    def __init__(self):
        self.received = False

    def listen(self):
        signal.signal(signal.SIGINT, self)
        signal.signal(signal.SIGTERM, self)
        if signal.getsignal(signal.SIGHUP) != signal.SIG_IGN:      # nohup으로 켰으면 창을 닫아도 계속 켜 둔다
            signal.signal(signal.SIGHUP, self)

    def __call__(self, number, _frame):
        if number == signal.SIGHUP and not self.received:
            # 창이 없어 글을 쓸 수 없다. 출력 오류로 정지 명령이 실패하지 않게 입출력을 버린다.
            null = os.open(os.devnull, os.O_RDWR)
            for fd in (0, 1, 2):
                os.dup2(null, fd)
        self.received = True


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--port', type=int, default=9090)
    ap.add_argument('--video-port', type=int, default=8081)
    ap.add_argument('--execute', action='store_true', help='drive (motors on); default: dry runs only')
    ap.add_argument('--no-teleop', action='store_true', help='ignore the web arrow keys (/cmd_vel_teleop)')
    ap.add_argument('--transform', default=str(PROJECT / 'config/server_map_transform.json'),
                    help='nano map -> server map: {"x", "y", "yaw_deg"} (missing file: identity)')
    ap.add_argument('--image-topic', default='/stereo/left/image_raw/compressed')
    ap.add_argument('--map-yaml', default=str(DEFAULT_MAP),
                    help='nano map sent as /inspection/map every 5 s (the server draws it); "" = none')
    ap.add_argument('--room', default=str(PROJECT / 'docker/nano_autonomy/room_walls_old_map.json'),
                    help="the nano's map walls (for where to step aside from the peer's route)")
    ap.add_argument('--no-dodge', action='store_true', help='do not move the idle nano off the peer route')
    ap.add_argument('--peer', default='',
                    help='peer robot rosbridge host:port (TurtleBot, same map): its pose and lidar go to the '
                         'nano as /nano/peer_json, the nano footprint and marks to it as /inspection/peer_obstacles')
    a = ap.parse_args()
    errors = startup_errors(a.port, a.video_port, a.map_yaml)
    if errors:
        ap.error('\n'.join(errors))

    import rclpy
    from rclpy.qos import qos_profile_sensor_data
    from rclpy.signals import SignalHandlerOptions
    from rosidl_runtime_py.convert import message_to_ordereddict
    from rosidl_runtime_py.set_message import set_message_fields
    from rosidl_runtime_py.utilities import get_message
    from geometry_msgs.msg import PoseStamped
    from nav_msgs.msg import Odometry
    from sensor_msgs.msg import BatteryState, CompressedImage
    from std_msgs.msg import String
    import nano_autonomy as na

    if a.map_yaml:
        import yaml
        from nav_msgs.msg import OccupancyGrid
        from rviz_room_publisher import load_grid
        try:
            image = Path(a.map_yaml).parent / yaml.safe_load(Path(a.map_yaml).read_text())['image']
            if not image.is_file():
                ap.error(f'지도 이미지가 없습니다: {image.resolve()} (지도 YAML의 image 항목을 확인하세요.)')
            w, h, res, origin, cells = load_grid(a.map_yaml)
        except (OSError, KeyError, TypeError, ValueError, yaml.YAMLError) as error:
            ap.error(f'지도를 읽지 못했습니다: {a.map_yaml} ({error})')

    tf = MapTransform.load(a.transform)
    # 끌 때 ROS가 먼저 닫히면 모터 끄기와 취소 알림을 보낼 수 없다. 신호를 직접 받아 정지를 마친 뒤 ROS를 닫는다.
    rclpy.init(signal_handler_options=SignalHandlerOptions.NO)
    end = EndSignal()
    end.listen()
    node = rclpy.create_node('nano_patrol_bridge')
    s = dict(pose=None, pose_t=None, status=None, status_t=None, jpeg=None)
    drives = DriveControl(lambda: nano_stop(node), disable=lambda: set_enable(False), warn=node.get_logger().warning,
                          dry=not a.execute, recover=lambda job: nano_stop(node, job))
    link = ServerLink(drives)
    command_lock = threading.RLock()                  # 서버 연결마다 스레드가 따로라 명령은 하나씩 처리한다
    clients = []                                      # Client objects

    # -- ROS side: relay any topic for the websocket clients
    ros_pubs, ros_subs = {}, {}

    def ros_publisher(topic, type_name):
        if topic not in ros_pubs:
            ros_pubs[topic] = node.create_publisher(get_message(type_name), topic, 10)
        return ros_pubs[topic]

    def ros_subscribe(topic, type_name):
        if topic in ros_subs:
            return
        cls = get_message(type_name)

        def on_msg(msg, topic=topic):
            payload = to_json_value(message_to_ordereddict(msg))
            for c in list(clients):
                c.deliver(topic, payload)
        qos = qos_profile_sensor_data if 'Image' in type_name or 'CameraInfo' in type_name else 10
        ros_subs[topic] = node.create_subscription(cls, topic, on_msg, qos)

    local = {}                                        # topics this bridge itself answers

    def publish_local(topic, payload):
        for c in list(clients):
            c.deliver(topic, payload)

    # -- contract outputs
    pose_pub = node.create_publisher(PoseStamped, '/inspection/map_pose', 10)
    odom_pub = node.create_publisher(Odometry, '/odom', 10)
    battery_pub = node.create_publisher(BatteryState, '/battery_state', 10)
    bridge_pub = node.create_publisher(String, '/inspection/bridge_status', 10)
    goal_status_pub = node.create_publisher(String, '/inspection/goal_status', 10)
    align_status_pub = node.create_publisher(String, '/patrol/align_status', 10)
    for topic in ('/inspection/map_pose', '/odom', '/battery_state', '/inspection/bridge_status',
                  '/inspection/goal_status', '/patrol/align_status'):
        local[topic] = True

    # -- the web's '초기 위치 지정' (click + drag heading) on the home map: the nano has no
    # marker there, so it goes to the localizer as a replacing seed and is kept in
    # INITIAL_POSE_FILE, which nano_drive.sh uses once as the next run's start (--pose-hint).
    home_map = 'home_room' in (a.map_yaml or '')
    seed_pub = node.create_publisher(String, '/nano/seed_pose', 10)

    def seed_from_web(msg):
        pp = msg.pose.pose
        yaw = 2 * math.atan2(pp.orientation.z, pp.orientation.w)
        x, y, yaw = tf.to_nano(pp.position.x, pp.position.y, yaw)
        pose = dict(x_m=round(x, 3), y_m=round(y, 3), yaw_deg=round(math.degrees(yaw), 1))
        INITIAL_POSE_FILE.parent.mkdir(parents=True, exist_ok=True)
        INITIAL_POSE_FILE.write_text(json.dumps(dict(pose, time=time.time())))
        data = String(data=json.dumps(dict(pose, replace=True)))
        for i in range(3):                    # single messages were lost (2026-12-16)
            threading.Timer(.4 * i, seed_pub.publish, args=(data,)).start()
        node.get_logger().info('초기 위치 (웹): %s' % pose)

    def emit(pub, topic, msg):
        pub.publish(msg)
        publish_local(topic, to_json_value(message_to_ordereddict(msg)))

    def server_pose():
        p = s['pose']
        if not p or p.get('x_m') is None:
            return None
        ax, ay, yaw = na.axle_pose((p['x_m'], p['y_m'], math.radians(p['yaw_deg'])))
        return tf.to_server(ax, ay, yaw)

    def on_pose(msg):
        try:
            s['pose'], s['pose_t'] = json.loads(msg.data), time.monotonic()
        except ValueError:
            pass

    def on_status(msg):
        try:
            status = json.loads(msg.data)
            if isinstance(status, dict):
                s['status'], s['status_t'] = status, time.monotonic()
                drives.status(status.get('enabled'))
        except ValueError:
            pass

    def on_image(msg):
        s['jpeg'] = bytes(msg.data)

    def on_avoid(msg):
        try:
            s['avoid'], s['avoid_t'] = json.loads(msg.data), time.monotonic()
        except ValueError:
            pass

    node.create_subscription(String, '/nano/avoid_json', on_avoid, 10)
    node.create_subscription(String, '/nano/pose_json', on_pose, 10)
    node.create_subscription(String, '/jetbot/status', on_status, 10)
    node.create_subscription(CompressedImage, a.image_topic, on_image, qos_profile_sensor_data)

    def tick_fast():
        q = server_pose()
        if q is None:
            return
        stamp = node.get_clock().now().to_msg()
        ps = PoseStamped()
        ps.header.frame_id, ps.header.stamp = 'map', stamp
        ps.pose.position.x, ps.pose.position.y = q[0], q[1]
        ps.pose.orientation.z, ps.pose.orientation.w = math.sin(q[2] / 2), math.cos(q[2] / 2)
        emit(pose_pub, '/inspection/map_pose', ps)
        od = Odometry()
        od.header = ps.header
        od.child_frame_id = 'base_link'
        od.pose.pose = ps.pose
        emit(odom_pub, '/odom', od)

    def tick_slow():
        now = time.monotonic()
        age = None if s['status_t'] is None else now - s['status_t']
        pose_age = 1e9 if s['pose_t'] is None else now - s['pose_t']
        emit(bridge_pub, '/inspection/bridge_status',
             String(data=json.dumps(bridge_status(s['pose'], age, pose_age))))
        st = s['status'] or {}
        if st.get('battery_voltage') is not None:
            b = BatteryState()
            b.voltage = float(st['battery_voltage'])
            b.percentage = float(min(1., max(0., (b.voltage - 10.5) / (12.4 - 10.5))))   # 3S pack, rough
            b.present = True
            emit(battery_pub, '/battery_state', b)

    # -- obstacle marks and the route for the web map: '/inspection/scan_map' (drawn like lidar
    # points, kept 1.5 s by the server) and '/plan' (nav_msgs/Path, kept 3 s)
    local['/inspection/scan_map'] = local['/plan'] = True

    def tick_avoid():
        av, t = s.get('avoid'), s.get('avoid_t')
        if not av or t is None or time.monotonic() - t > AVOID_FRESH_S:
            return
        pts = [list(tf.to_server(x, y)[:2]) for x, y in av.get('marks', [])]
        if pts:
            publish_local('/inspection/scan_map', dict(data=json.dumps(dict(pts=[[round(x, 3), round(y, 3)] for x, y in pts]))))
        route = [tf.to_server(x, y)[:2] for x, y in av.get('route', [])]
        if len(route) >= 2:
            publish_local('/plan', dict(header=dict(frame_id='map'), poses=[
                dict(pose=dict(position=dict(x=round(x, 3), y=round(y, 3), z=0.))) for x, y in route]))

    node.create_timer(.5, tick_avoid)

    # -- peer robot: read its map pose and lidar (map frame), send ours
    peer_pub = node.create_publisher(String, '/nano/peer_json', 10)
    peer = dict(pose=None, pose_t=None, pts=[], out=None, route=[], route_t=None, goal=None)

    def peer_loop(host, port):
        while True:
            try:
                sock = ws_client_connect(host, port)
                for topic, typ in (('/inspection/map_pose', 'geometry_msgs/msg/PoseStamped'),
                                   ('/inspection/scan_map', 'std_msgs/msg/String'),
                                   ('/plan', 'nav_msgs/msg/Path'),
                                   ('/inspection/goal', 'std_msgs/msg/String'),
                                   ('/inspection/goal_status', 'std_msgs/msg/String')):
                    sock.sendall(ws_client_frame(json.dumps(dict(op='subscribe', topic=topic, type=typ))))
                sock.sendall(ws_client_frame(json.dumps(dict(op='advertise', topic='/inspection/peer_obstacles',
                                                             type='std_msgs/msg/String'))))
                sock.sendall(ws_client_frame(json.dumps(dict(op='advertise', topic=PEER_CLOUD_TOPIC,
                                                             type='sensor_msgs/msg/PointCloud2'))))
                peer['out'] = Sender(sock)
                node.get_logger().info('peer connected %s:%d' % (host, port))
                read = sock.makefile('rb')
                while True:
                    op, payload, _ = ws_read_frame(read.read)
                    if op == 8:
                        raise ConnectionError('peer closed')
                    if op != 1:
                        continue
                    m = json.loads(payload)
                    if m.get('op') != 'publish':
                        continue
                    if m['topic'] == '/inspection/map_pose':
                        q = m['msg']['pose']
                        o = q['orientation']
                        yaw = 2 * math.atan2(o['z'], o['w'])
                        x, y, yaw = tf.to_nano(q['position']['x'], q['position']['y'], yaw)
                        peer['pose'], peer['pose_t'] = (x, y, yaw), time.monotonic()
                    elif m['topic'] == '/inspection/scan_map':
                        pts = json.loads(m['msg']['data']).get('pts', [])
                        peer['pts'] = [tf.to_nano(px, py)[:2] for px, py in pts]
                    elif m['topic'] == '/plan':
                        # Nav2 plans once per goal (and on replans): keep it until done
                        peer['route'] = [tf.to_nano(q['pose']['position']['x'], q['pose']['position']['y'])[:2]
                                         for q in m['msg'].get('poses', [])]
                        peer['route_t'] = time.monotonic()
                    elif m['topic'] == '/inspection/goal':
                        try:
                            g = json.loads(m['msg']['data'])
                            yaw = g.get('yaw')
                            yaw = float(yaw) if yaw is not None and math.isfinite(float(yaw)) else None
                            gx, gy, gyaw = tf.to_nano(float(g['x']), float(g['y']), yaw or 0.)
                            peer['goal'], peer['goal_yaw'] = (gx, gy), (None if yaw is None else gyaw)
                        except (ValueError, KeyError, TypeError):
                            pass
                    elif m['topic'] == '/inspection/goal_status':
                        st = json.loads(m['msg']['data']).get('state', '')
                        if st in ('SUCCEEDED', 'FAILED', 'CANCELED', 'CANCELLED', 'ABORTED', 'REJECTED'):
                            peer['route'], peer['goal'] = [], None
            except Exception as error:
                if peer['out'] is not None:
                    peer['out'].close()
                peer['out'] = None
                node.get_logger().warning('peer %s:%d: %s (retry in 5 s)' % (host, port, error))
                time.sleep(5)

    def tick_peer():
        now = time.monotonic()
        p = s['pose'] or {}
        nano = (p['x_m'], p['y_m']) if p.get('x_m') is not None else None
        if peer['route_t'] is not None and now - peer['route_t'] > PEER_ROUTE_MAX_S:
            peer['route'] = []
        if peer['pose'] is not None and now - peer['pose_t'] <= PEER_FRESH_S:
            peer_pub.publish(String(data=json.dumps(peer_message(peer['pose'], peer['pts'], nano,
                                                                 route=peer['route']))))
            maybe_dodge(p, now)
        out = peer['out']
        if out is not None and nano is not None:
            ax, ay, ayaw = na.axle_pose((p['x_m'], p['y_m'], math.radians(p['yaw_deg'])))
            sx, sy, syaw = tf.to_server(ax, ay, ayaw)
            av = s.get('avoid') if s.get('avoid_t') and now - s['avoid_t'] <= AVOID_FRESH_S else None
            marks = [list(tf.to_server(x, y)[:2]) for x, y in (av or {}).get('marks', [])]
            body = dict(robots=[dict(name='jetbot-nano', x=round(sx, 3), y=round(sy, 3),
                                     yaw_deg=round(math.degrees(syaw), 1), radius_m=NANO_RADIUS_M)],
                        pts=[[round(x, 3), round(y, 3)] for x, y in marks],
                        route=[list(tf.to_server(x, y)[:2]) for x, y in (av or {}).get('route', [])])
            cloud = peer_cloud_msg(body_points(sx, sy, NANO_RADIUS_M) + [tuple(q) for q in marks], time.time())
            out.send(ws_client_frame(json.dumps(dict(op='publish', topic='/inspection/peer_obstacles',
                                                     msg=dict(data=json.dumps(body))))))
            out.send(ws_client_frame(json.dumps(dict(op='publish', topic=PEER_CLOUD_TOPIC, msg=cloud))))

    dodge = dict(planner=None, until=-1e9, paused=False)   # paused: 정지한 뒤 웹의 다음 목표까지 비켜 주지 않음

    def maybe_dodge(p, now):
        """The TurtleBot's route runs over the idle nano: drive it to a spot clear of the route."""
        if closing.is_set() or not clients or a.no_dodge or not a.execute or dodge['paused'] or now < dodge['until']:
            return
        route = remaining_route(list(peer['route']), peer['pose'])
        pg = peer.get('goal')
        if pg is not None and math.hypot(pg[0] - peer['pose'][0], pg[1] - peer['pose'][1]) <= PEER_ROUTE_DONE_M:
            pg = peer['goal'] = None         # it is there
        if pg is not None and not route:
            # Nav2 does not plan into the nano standing on its goal (the nano is on its costmap):
            # the goal itself is what has to be cleared.
            route = [pg]
        if not route:
            return
        if p.get('x_m') is None or p.get('std_m', 1.) > DODGE_POSE_STD_M or now - (s['pose_t'] or -1e9) > 2.:
            return
        if drives.busy() or tele['pub'] is not None:
            return                       # driving: nano_autonomy yields by itself. 방향키로 조종 중이면 끼어들지 않는다
        if dodge['planner'] is None:
            dodge['planner'] = na.GoalPlanner(na.load_room(Path(a.room)), point=(0., 0.))
        ax, ay, _ = na.axle_pose((p['x_m'], p['y_m'], math.radians(p['yaw_deg'])))
        spot = dodge_spot(dodge['planner'], (ax, ay), route, peer['pose'][:2],
                          end_yaw=peer.get('goal_yaw') if peer.get('goal') is not None else None)
        if spot is None:
            return
        with command_lock:                   # 자리를 계산하는 동안 온 취소와 연결 끊김을 다시 확인한다
            if dodge['paused'] or not clients or tele['pub'] is not None:
                return
            job, _ = drives.reserve(None)
        if job is None:
            return
        dodge['until'] = now + 1e9               # until the drive ends
        node.get_logger().info('dodge: peer route over the nano at (%.2f, %.2f) -> %s' % (ax, ay, spot))
        threading.Thread(target=run_dodge, args=(job, *spot), daemon=True).start()

    def run_dodge(job, x, y):
        cmd = [str(PROJECT / 'nano_drive.sh'), 'go', '%.3f:%.3f' % (x, y), '--duration', '40',
               '--no-yield']   # its first steps are on the peer's route: waiting there would defeat it
        try:
            reason = drive_with_pause(drives, job, cmd, dodge)
            node.get_logger().info('dodge drive ended: %s' % reason)
        finally:
            drives.finish(job)
            dodge['until'] = time.monotonic() + DODGE_AGAIN_S

    if a.peer:
        host, _, port = a.peer.rpartition(':')
        node.create_timer(.5, tick_peer)
    node.create_timer(.2, tick_fast)
    node.create_timer(1., tick_slow)

    # -- the nano's map for the server's map view (only right with an identity transform)
    if a.map_yaml:
        map_pub = node.create_publisher(OccupancyGrid, '/inspection/map', 1)
        local['/inspection/map'] = True
        grid = OccupancyGrid()
        grid.header.frame_id = 'map'
        grid.info.width, grid.info.height, grid.info.resolution = w, h, res
        ox, oy, _ = tf.to_server(float(origin[0]), float(origin[1]))
        grid.info.origin.position.x, grid.info.origin.position.y = ox, oy
        grid.info.origin.orientation.z, grid.info.origin.orientation.w = math.sin(tf.yaw / 2), math.cos(tf.yaw / 2)
        grid.data = cells
        map_json = None

        def tick_map():
            nonlocal map_json
            grid.header.stamp = node.get_clock().now().to_msg()
            map_pub.publish(grid)
            if map_json is None:
                map_json = to_json_value(message_to_ordereddict(grid))
            publish_local('/inspection/map', map_json)
        node.create_timer(5., tick_map)

    # -- goals
    def goal_status(goal_id, state, code='', reason='', **extra):
        d = dict(goalId=goal_id, state=state, code=code, reason=reason, detoured=False, recoveries=0, **extra)
        emit(goal_status_pub, '/inspection/goal_status', String(data=json.dumps(d, ensure_ascii=False)))
        node.get_logger().info('goal %s %s %s %s' % (goal_id, state, code, reason))

    def run_goal(job, x, y, yaw):
        goal_id = job.goal_id
        extra = {}
        try:
            nx, ny, nyaw = tf.to_nano(x, y, yaw or 0.)
            mode = 'go' if a.execute else 'dry'
            target = '%.3f:%.3f' % (nx, ny) if yaw is None else '%.3f:%.3f:%.1f' % (nx, ny, math.degrees(nyaw))
            cmd = [str(PROJECT / 'nano_drive.sh'), mode, target]
            start = server_pose()
            for attempt in range(1 + DRIVE_RESUMES):
                reason = drive_with_pause(drives, job, cmd, dodge)
                if job.cancelled.is_set() or not a.execute or not drive_crashed(reason) or attempt == DRIVE_RESUMES:
                    break
                node.get_logger().warning('goal %s: run ended %r → resume %d/%d'
                                          % (goal_id, reason, attempt + 1, DRIVE_RESUMES))
                if job.cancelled.wait(1.):
                    break
            end = server_pose()
            if start and end:
                extra['traveled'] = round(math.hypot(end[0] - start[0], end[1] - start[1]), 3)
                extra['arrivalError'] = round(math.hypot(end[0] - x, end[1] - y), 3)
            state, code = stop_status(reason or 'no_output', not a.execute)
            reason = reason or 'nano_drive.sh ended without a stop line'
            if state == 'SUCCEEDED' and not drives.settled(job):
                state, code, reason = 'ABORTED', 'NAV_FAILED', '도착했지만 젯봇의 정지를 확인하지 못했습니다'
        except Exception as error:
            state, code, reason = 'ABORTED', 'NAV_FAILED', str(error)
        if drives.finish(job, state):
            if job.cancelled.is_set():
                state, code, reason = 'CANCELED', '', 'canceled'
            goal_status(goal_id, state, code, reason, **extra)

    def on_goal(msg):
        try:
            g = json.loads(msg.data)
            goal_id, x, y = str(g['goalId']), float(g['x']), float(g['y'])
            yaw = float(g['yaw']) if g.get('yaw') is not None and math.isfinite(float(g['yaw'])) else None
        except (ValueError, KeyError, TypeError):
            node.get_logger().warning('bad goal: %r' % msg.data)
            return
        job, reply = drives.reserve(goal_id)
        if job is None:
            if reply == 'CANCELED':
                goal_status(goal_id, 'CANCELED', '', 'canceled')
            elif reply == 'NAV_FAILED':
                goal_status(goal_id, 'ABORTED', 'NAV_FAILED', STOP_UNCONFIRMED)
            elif reply == 'BUSY':
                goal_status(goal_id, 'ABORTED', 'BUSY', '다른 목표 진행 중')
            elif reply == 'ACTIVE':
                goal_status(goal_id, 'ACTIVE', plannedLength=None)
            return
        dodge['paused'] = False
        goal_status(goal_id, 'ACTIVE', plannedLength=None)
        if tele['pub'] is not None:          # 방향키 조종을 바로 마치고, 모터가 꺼진 것을 확인한 뒤 출발한다
            drop_teleop()
            drives.release_teleop(send_off, begin=True)
        threading.Thread(target=run_goal, args=(job, x, y, yaw), daemon=True).start()

    def on_cancel(msg):
        try:
            data = json.loads(msg.data)
            gid = data.get('goalId') if isinstance(data, dict) else data
        except ValueError:
            gid = msg.data
        if gid is None:
            return
        was_driving = tele['pub'] is not None
        if drives.cancel(str(gid), was_driving):
            dodge['paused'] = True
            if gid == '*':
                drop_teleop()
                tele['let_go'] = False

    def on_align(msg):
        try:
            c = json.loads(msg.data)
        except ValueError:
            return
        state, code, reason, error = align_result(c.get('kind'), s['pose'])
        d = dict(cmdId=c.get('cmdId'), state=state, code=code, reason=reason, error=error)
        emit(align_status_pub, '/patrol/align_status', String(data=json.dumps(d, ensure_ascii=False)))

    # -- web arrow keys: /cmd_vel_teleop -> the nano's /cmd_vel with its motors enabled while used.
    # The web sends every 100 ms while a key is held and a zero on release; a silent link stops
    # the robot after TELEOP_HOLD_S. The /cmd_vel publisher exists only while driving
    # (nano_autonomy refuses to start while another /cmd_vel publisher is on the graph).
    from geometry_msgs.msg import Twist
    from std_srvs.srv import SetBool
    teleop_allowed = a.execute and not a.no_teleop
    # let_go: 전체 취소 뒤에는 누르고 있던 방향키로 다시 움직이지 않게, 손을 뗐다가 다시 눌러야 받는다.
    tele = dict(pub=None, last=0., pressed=-1e9, let_go=True, warned=-1e9, warning=None, service_warned=-1e9)
    enable_cli = node.create_client(SetBool, '/jetbot/enable')

    def set_enable(value, done=None):
        """모터 켜기·끄기를 요청한다. 답은 기다리지 않고, 요청을 보냈으면 True."""
        def warn(error):
            now = time.monotonic()
            if now - tele['service_warned'] >= 10.:
                node.get_logger().warning('/jetbot/enable: 모터 %s 실패: %s' % ('켜기' if value else '끄기', error))
                tele['service_warned'] = now

        def answered(future):
            try:
                ok = future.result().success
                if not ok:
                    warn('젯봇이 처리하지 못했다고 답했습니다')
            except Exception as error:
                ok = False
                warn(error)
            if done is not None:
                done(ok)
        try:
            if not enable_cli.service_is_ready():
                raise RuntimeError('서비스가 준비되지 않았습니다')
            enable_cli.call_async(SetBool.Request(data=value)).add_done_callback(answered)
            return True
        except Exception as error:
            warn(error)
            return False

    def drop_teleop():
        pub, tele['pub'] = tele['pub'], None
        tele['last'] = 0.
        if pub is not None:
            try:
                pub.publish(Twist())
            except Exception as error:
                node.get_logger().warning('정지 속도 전송 실패: %s' % error)
            try:
                node.destroy_publisher(pub)
            except Exception as error:
                node.get_logger().warning('방향키 정리 실패: %s' % error)

    def on_teleop(msg):
        now = time.monotonic()
        lin, ang = teleop_command(msg.linear.x, msg.angular.z)
        if lin or ang:
            if now - tele['pressed'] > TELEOP_LET_GO_S:
                tele['let_go'] = True
            tele['pressed'] = now
            if not tele['let_go']:
                return
        blocked = drives.teleop_block_reason(tele['pub'] is not None)
        if blocked:
            if (lin or ang) and (blocked != tele['warning'] or now - tele['warned'] >= 10.):
                node.get_logger().warning(blocked)
                tele['warning'] = blocked
                tele['warned'] = now
            return
        if lin == 0 and ang == 0 and tele['pub'] is None:
            return
        if tele['pub'] is None:
            if not set_enable(True):
                return
            drives.teleop_started()
            tele['pub'] = node.create_publisher(Twist, '/cmd_vel', 1)
            node.get_logger().info('teleop: motors on')
        out = Twist()
        out.linear.x, out.angular.z = lin, ang
        tele['pub'].publish(out)
        if lin or ang:
            tele['last'] = now

    def tick_teleop():
        with command_lock:
            if not closing.is_set():
                release_idle_keys(tele, drives, drop_teleop, send_off, Twist, time.monotonic())

    def send_off(done):
        return set_enable(False, done)

    if teleop_allowed:
        local['/cmd_vel_teleop'] = True
        node.create_timer(.1, tick_teleop)

    # -- websocket clients
    class Client:
        def __init__(self, conn):
            self.subs, self.out = {}, Sender(conn)

        def send(self, obj):
            self.out.send(ws_frame(json.dumps(obj, ensure_ascii=False)))

        def deliver(self, topic, payload):
            sub = self.subs.get(topic)
            if sub is None:
                return
            now = time.monotonic()
            if now - sub['last'] < sub['throttle']:
                return
            sub['last'] = now
            self.send({'op': 'publish', 'topic': topic, 'msg': payload})

        def handle(self, m):
            op = m.get('op')
            topic = m.get('topic')
            if not teleop_allowed and topic == '/cmd_vel_teleop':
                return
            if op == 'subscribe':
                self.subs[topic] = dict(throttle=m.get('throttle_rate', 0) / 1000., last=0.)
                if topic not in local:
                    ros_subscribe(topic, m.get('type') or type_of(topic))
            elif op == 'unsubscribe':
                self.subs.pop(topic, None)
            elif op == 'advertise':
                if topic == '/initialpose':
                    ros_publisher(topic, m['type'])
            elif op == 'publish':
                # 목표와 방향키를 ROS로 다시 내보내지 않는다. 같은 도메인에 다른 PC의 브리지가 켜져 있어도
                # 같은 목표를 함께 실행하지 않는다.
                with command_lock:
                    if closing.is_set():
                        return                   # 끄는 중: 정지한 뒤에 온 명령으로 다시 움직이지 않게 한다
                    if topic == '/inspection/goal_cancel':
                        on_cancel(String(data=m['msg']['data']))
                    elif topic == '/inspection/goal':
                        on_goal(String(data=m['msg']['data']))
                    elif topic == '/patrol/align':
                        on_align(String(data=m['msg']['data']))
                    elif topic == '/cmd_vel_teleop':
                        twist = Twist()
                        set_message_fields(twist, m['msg'])
                        on_teleop(twist)
                    elif topic == '/initialpose' and topic in ros_pubs:
                        msg = ros_pubs[topic].msg_type()
                        set_message_fields(msg, m['msg'])
                        ros_pubs[topic].publish(msg)
                        if home_map:
                            seed_from_web(msg)
            elif op == 'call_service' and m.get('service') == '/rosapi/topics':
                names = node.get_topic_names_and_types()
                topics = sorted(set([n for n, _ in names]) | set(local) | {a.image_topic})
                if not teleop_allowed:
                    topics = [t for t in topics if t != '/cmd_vel_teleop']
                types = [dict(names).get(t, [''])[0] for t in topics]
                self.send({'op': 'service_response', 'service': '/rosapi/topics', 'id': m.get('id'),
                           'values': {'topics': topics, 'types': types}, 'result': True})

    def type_of(topic):
        for name, types in node.get_topic_names_and_types():
            if name == topic and types:
                return types[0]
        return None

    def serve_ws(conn):
        # 랜선이 빠지거나 PC가 꺼져 조용히 끊긴 연결도 5초 안에 끊긴 것으로 처리한다.
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_USER_TIMEOUT, 5000)
        f = conn.makefile('rb')
        request = b''
        while not request.endswith(b'\r\n\r\n'):
            line = f.readline()
            if not line:
                return
            request += line
        key = re.search(rb'Sec-WebSocket-Key: *(\S+)', request, re.I)
        if not key:
            conn.close()
            return
        conn.sendall(('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n'
                      'Sec-WebSocket-Accept: %s\r\n\r\n' % ws_accept_key(key.group(1).decode())).encode())
        client = Client(conn)

        def read(n):
            data = f.read(n)
            if len(data) < n:
                raise EOFError
            return data
        text = b''
        clients.append(client)
        try:
            node.get_logger().info('server connected %s' % (conn.getpeername(),))
            while True:
                opcode, payload, fin = ws_read_frame(read)
                if opcode == 8:
                    break
                if opcode == 9:
                    client.out.send(struct.pack('!BB', 0x8A, len(payload)) + payload)
                    continue
                if opcode in (1, 0):
                    text += payload
                    if fin:
                        try:
                            client.handle(json.loads(text))
                        except Exception as error:        # one bad message must not drop the link
                            node.get_logger().warning('ws message: %r' % error)
                        text = b''
        except (EOFError, OSError, ValueError):
            pass
        finally:
            clients.remove(client)
            client.out.close()
            conn.close()
            f.close()
            node.get_logger().info('server disconnected')

    closing = threading.Event()
    node.context.on_shutdown(closing.set)

    def tick_link():
        if not closing.is_set() and link.tick(bool(clients)):
            node.get_logger().warning('웹 서버 연결이 %.0f초 동안 없어 주행을 멈춥니다' % SERVER_LOST_S)

    node.create_timer(.5, tick_link)

    def ws_loop():
        while not closing.is_set():
            try:
                conn, _ = srv.accept()
            except OSError:
                if closing.is_set():
                    return
                raise
            threading.Thread(target=serve_ws, args=(conn,), daemon=True).start()

    # -- video (web_video_server subset)
    class Video(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            if self.path.startswith('/snapshot'):
                jpeg = s['jpeg']
                if jpeg is None:
                    self.send_error(503, 'no image yet')
                    return
                self.send_response(200)
                self.send_header('Content-Type', 'image/jpeg')
                self.send_header('Content-Length', str(len(jpeg)))
                self.end_headers()
                self.wfile.write(jpeg)
            elif self.path.startswith('/stream'):
                self.send_response(200)
                self.send_header('Content-Type', 'multipart/x-mixed-replace;boundary=boundarydonotcross')
                self.end_headers()
                last = None
                try:
                    while True:
                        jpeg = s['jpeg']
                        if jpeg is not None and jpeg is not last:
                            last = jpeg
                            self.wfile.write(b'--boundarydonotcross\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n'
                                             % len(jpeg) + jpeg + b'\r\n')
                        time.sleep(.1)
                except OSError:
                    pass
            else:
                self.send_error(404)

    srv, video = open_ports(a.port, a.video_port, Video)
    executor = None
    try:
        try:
            srv.listen(4)
            video.server_activate()
        except OSError as error:
            ap.error(f'중계({a.port}) 또는 영상({a.video_port}) 포트를 열지 못했습니다. ({error})')
        if a.peer:
            threading.Thread(target=peer_loop, args=(host, int(port)), daemon=True).start()
        threading.Thread(target=ws_loop, daemon=True).start()
        threading.Thread(target=video.serve_forever, daemon=True).start()
        node.get_logger().info('중계 :%d, 영상 :%d, %s, 지도 변환 x %.3f y %.3f yaw %.1f°' % (
            a.port, a.video_port, '주행 허용' if a.execute else '모터 끔',
            tf.x, tf.y, math.degrees(tf.yaw)))
        if not ssh_available():
            # SSH가 안 돼도 위치 표시와 모터 끄기는 ROS로 되므로 계속 켜 둔다.
            node.get_logger().warning('젯봇 SSH 접속 실패(%s). 출발과 정지가 안 되니 주소와 SSH 키를 확인하세요.'
                                      % os.environ.get('JETBOT_SSH_TARGET', 'ros2'))
        executor = rclpy.get_global_executor()
        executor.add_node(node)
        while not end.received:
            executor.spin_once(timeout_sec=.5)
    finally:
        with command_lock:
            closing.set()
        srv.close()
        video.server_close()
        if drives.busy() or tele['pub'] is not None:
            node.get_logger().info('젯봇 정지를 확인한 뒤 끕니다 (최대 45초)')
        pump = (lambda: executor.spin_once(timeout_sec=.05)) if executor is not None else None
        if not drives.shutdown(tele['pub'] is not None, pump):
            node.get_logger().error('젯봇의 정지를 확인하지 못한 채 끕니다. 계속 움직일 수 있으니 젯봇을 직접 확인하세요.')
        if executor is not None:
            executor.remove_node(node)
        node.destroy_node()
        rclpy.try_shutdown()


if __name__ == '__main__':
    import sys
    sys.path[:0] = [str(HERE), str(PROJECT / 'src/jetbot_stereo')]
    main()
