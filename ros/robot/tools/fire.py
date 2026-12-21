#!/usr/bin/env python3
"""투척 기구를 손으로 쏘거나 각도 · 시간을 바꾼다. Pi 에서 실행(짧은 이름 fire 를 등록해 두면 fire 만 쳐도 된다):

    fire                     기본 각도로 한 발
    fire 3                   세 발(한 발씩 끝나면 다음)
    fire --fire 160          이번 한 발만 160도로
    fire --fire 170 --save   170도로 쏘고, 170도를 기본 각도로 기억
    fire --fire 170 --set    기본 각도만 170도로 바꾸고 쏘지 않음
    fire --idle 10 --set     대기 각도를 10도로(서보가 그 자리로 천천히 움직인다)
    fire --hold 600 --return 1000 --set   투척 각도에서 머무는 시간 · 돌아오는 시간(ms)
    fire --show              지금 기본값 보기
    fire --direct            런치가 켜져 있어도 아두이노에 직접(투척 노드를 먼저 끌 것)

기본값은 아두이노에 저장돼 전원이 꺼져도 남는다. --idle · --hold · --return 은 늘 기본값으로 저장된다.
런치(arduino_launcher.py)가 켜져 있으면 웹과 같은 길(/inspection/actuator 토픽)로 보내고, 꺼져 있으면 아두이노
시리얼에 직접 보낸다. 직접 보낼 때는 포트를 열어도 아두이노가 다시 켜지지 않게(-hupcl) 해 둔다.
"""
import argparse
import glob
import json
import os
import subprocess
import sys
import time
import uuid

BAUD = 9600
FIRE_TIMEOUT = 10.0    # 한 발이 끝나기(FIRED)까지 기다리는 최대 시간
EXCLUDE = ('OpenCR', 'ROBOTIS', 'CP210')


def launcher_running() -> bool:
    me = str(os.getpid())
    for d in glob.glob('/proc/[0-9]*'):
        if d.endswith('/' + me):
            continue
        try:
            with open(d + '/cmdline', 'rb') as f:
                if b'arduino_launcher.py' in f.read():
                    return True
        except OSError:
            pass
    return False


def find_port() -> str:
    if os.environ.get('LAUNCHER_PORT'):
        return os.environ['LAUNCHER_PORT']
    ports = [p for p in sorted(glob.glob('/dev/serial/by-id/*')) if not any(x in p for x in EXCLUDE)]
    if len(ports) != 1:
        sys.exit(f'아두이노 포트를 하나로 못 찾음: {ports or "없음"} (LAUNCHER_PORT=경로 로 지정)')
    return ports[0]


class Direct:
    """아두이노 시리얼에 직접"""

    def __init__(self):
        import serial
        port = find_port()
        subprocess.run(['stty', '-F', port, '-hupcl'], check=False)
        self.s = serial.Serial(port, BAUD, timeout=0.2)
        buf = b''
        end = time.monotonic() + 0.6
        while time.monotonic() < end:
            buf += self.s.read(64)
        if b'READY' in buf or not buf:
            # 이번에 열면서 다시 켜졌을 수 있다: READY 를 잠깐 더 기다린다
            end = time.monotonic() + 2.5
            while time.monotonic() < end and b'READY' not in buf:
                buf += self.s.read(64)
            if b'READY' in buf:
                print('아두이노가 다시 켜짐(처음 연결). 1초 기다림')
                time.sleep(1.0)

    def line(self, cmd: str, want: tuple, timeout: float) -> str:
        self.s.reset_input_buffer()
        self.s.write((cmd + '\n').encode())
        end = time.monotonic() + timeout
        buf = b''
        while time.monotonic() < end:
            buf += self.s.read(64)
            for ln in buf.decode(errors='replace').splitlines():
                if ln.strip().startswith(want):
                    return ln.strip()
        return ''

    def configure(self, values: dict) -> str:
        conf = ''
        for cmd in [f'SET {k} {v}' for k, v in values.items()] or ['GET']:
            conf = self.line(cmd, ('CONF', 'ERR'), 3.0)
            if not conf.startswith('CONF'):
                sys.exit(f'{cmd} → {conf or "응답 없음(옛 아두이노 코드일 수 있음)"}')
        return conf

    def fire(self, count: int, angle):
        cmd = 'FIRE' if angle is None else f'FIRE {angle}'
        for n in range(1, count + 1):
            t0 = time.monotonic()
            got = self.line(cmd, ('FIRED', 'ERR'), FIRE_TIMEOUT)
            if got != 'FIRED':
                sys.exit(f'[{n}/{count}] {got or f"응답 없음({FIRE_TIMEOUT:.0f}s)"}')
            print(f'[{n}/{count}] FIRED {time.monotonic() - t0:.2f}s')


class ViaRos:
    """런치의 투척 노드로(웹과 같은 길)"""

    def __init__(self):
        os.environ.setdefault('ROS_DOMAIN_ID', '99')
        try:
            import rclpy
            from std_msgs.msg import String
        except ImportError:
            sys.exit('rclpy 가 없음: source /opt/ros/jazzy/setup.bash 후 다시 실행')
        self.rclpy, self.String = rclpy, String
        rclpy.init()
        self.node = rclpy.create_node('manual_fire')
        self.got = {}
        self.node.create_subscription(String, '/inspection/actuator_status', self.on_status, 10)
        self.pub = self.node.create_publisher(String, '/inspection/actuator', 10)
        end = time.monotonic() + 3.0
        while time.monotonic() < end and self.pub.get_subscription_count() == 0:
            rclpy.spin_once(self.node, timeout_sec=0.1)
        if self.pub.get_subscription_count() == 0:
            sys.exit('투척 노드가 토픽을 안 받음(런치 확인, ROS_DOMAIN_ID 확인)')

    def on_status(self, m):
        d = json.loads(m.data)
        self.got[d.get('commandId')] = d

    def run(self, kind: str, count: int, params: dict, timeout: float, quiet=False) -> dict:
        cid = f'manual-{uuid.uuid4().hex[:8]}'
        self.pub.publish(self.String(data=json.dumps({'commandId': cid, 'kind': kind, 'count': count, 'params': params})))
        end = time.monotonic() + timeout
        last = None
        while time.monotonic() < end:
            self.rclpy.spin_once(self.node, timeout_sec=0.1)
            r = self.got.get(cid)
            if r and r.get('state') != last:
                last = r.get('state')
                if not quiet:
                    print(f'{last} {r.get("code") or ""} {r.get("reason") or ""} (쏜 수 {r.get("launched")})'.strip())
                if last in ('DONE', 'FAILED'):
                    if last == 'FAILED':
                        sys.exit(1)
                    return r
        sys.exit('끝 응답이 안 옴')

    def configure(self, values: dict) -> str:
        return self.run('CONFIG', 1, {'set': values}, 8.0, quiet=True).get('reason', '')

    def fire(self, count: int, angle):
        self.run('LAUNCH', count, {} if angle is None else {'angle': angle}, FIRE_TIMEOUT * count + 2)


def main() -> None:
    ap = argparse.ArgumentParser(description='투척 기구 손으로 쏘기 · 각도 바꾸기')
    ap.add_argument('count', nargs='?', type=int, default=1, help='쏠 발 수(1~10)')
    ap.add_argument('--fire', type=int, metavar='도', help='투척 각도(0~180). --save/--set 이 없으면 이번만')
    ap.add_argument('--idle', type=int, metavar='도', help='대기 각도(0~180), 기본값으로 저장')
    ap.add_argument('--hold', type=int, metavar='ms', help='투척 각도에서 머무는 시간(0~3000), 저장')
    ap.add_argument('--return', dest='ret', type=int, metavar='ms', help='돌아오는 시간(0~5000), 저장')
    ap.add_argument('--save', action='store_true', help='--fire 각도를 기본값으로 저장하고 쏜다')
    ap.add_argument('--set', action='store_true', help='저장만 하고 쏘지 않는다')
    ap.add_argument('--show', action='store_true', help='지금 기본값만 보여 준다')
    ap.add_argument('--direct', action='store_true', help='투척 노드를 거치지 않고 아두이노에 직접')
    a = ap.parse_args()
    if not 1 <= a.count <= 10:
        sys.exit('발 수는 1~10')

    if a.direct and launcher_running():
        sys.exit('투척 노드가 포트를 쓰는 중: 노드를 끄거나 --direct 없이 실행')
    if a.direct or not launcher_running():
        print('아두이노에 직접 보냄')
        dev = Direct()
    else:
        print('런치의 투척 노드로 보냄')
        dev = ViaRos()

    values = {}
    if a.fire is not None and (a.save or a.set):
        values['FIRE'] = a.fire
    for key, v in (('IDLE', a.idle), ('HOLD', a.hold), ('RETURN', a.ret)):
        if v is not None:
            values[key] = v
    if values or a.show or a.set:
        print(dev.configure(values))
    if a.show or a.set:
        return
    dev.fire(a.count, None if (a.fire is None or a.save) else a.fire)


if __name__ == '__main__':
    main()
