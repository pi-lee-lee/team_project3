"""실물 투척 기구(아두이노 + 서보): 서버의 투척 명령을 아두이노에 FIRE 로 전한다. (docs/design/INTERFACES.md 2.2 절)

서버와의 약속은 mock_launcher.py 와 같다(모두 std_msgs/String, JSON):
  /inspection/actuator         ← {"commandId": "...", "kind": "LAUNCH", "count": 1, "params": {}}
                                   params.angle(0~180) 이 있으면 그 각도로 던진다(없으면 아두이노에 저장된 기본 각도).
                                   kind "CONFIG", params {"set": {"FIRE": 170, "IDLE": 0, "HOLD": 600, "RETURN": 1000}} 은
                                   아두이노 기본값을 바꾸고(params 가 비면 읽기만), DONE 의 reason 에 "CONF ..." 를 담는다(fire.py 용).
  /inspection/actuator_status  → {"commandId", "state": ACCEPTED|DONE|FAILED, "code", "reason", "launched"}
  /inspection/actuator_state   → {"ready": bool, "remaining": null, "fault": ""}  (1초마다)

아두이노와의 약속(9600, 줄 단위): 켜지면 READY, "FIRE" / "FIRE 160" → 투척 후 "FIRED", "SET 키 값" / "GET" → "CONF ...".
  아두이노 코드: ros/robot/arduino/fire_launcher_fast. 서보 신호 9번 핀, Timer1 고속 PWM. 각도 · 시간은 아두이노 EEPROM 에 저장.

포트: LAUNCHER_PORT 환경변수. 없으면 /dev/serial/by-id 에서 바퀴 제어판(OpenCR) · 라이다(CP210x)를 뺀 장치 하나를 쓴다.
아두이노가 빠지거나 응답이 끊기면 ready=false(fault 에 이유)로 알리고, 2초마다 다시 찾아 연결한다.
같은 commandId 가 다시 오면 다시 쏘지 않고 지난 결과를 보낸다(서버는 받았다는 답이 올 때까지 2초마다 다시 보낸다).
실패 code: NOT_READY(연결 없음 · 다른 명령 실행 중) · UNSUPPORTED(LAUNCH 가 아닌 명령) · TIMEOUT(FIRED 가 오지 않음) · IO(시리얼 오류).
"""
import json
import os
import threading
import time
from collections import OrderedDict

import rclpy
from rclpy.node import Node
from std_msgs.msg import String

try:
    import serial
except ImportError:                       # pyserial 이 없으면 노드는 뜨되 계속 준비 안 됨으로 알린다
    serial = None

BAUD = 9600
BOOT_WAIT = 2.5           # 포트를 열면 우노가 다시 켜진다. READY 를 기다리는 시간(초)
FIRE_TIMEOUT = float(os.environ.get('LAUNCHER_FIRE_TIMEOUT', '') or 10.0)   # 머무는 시간 + 천천히 돌아오는 시간보다 길게
RECONNECT_SEC = 2.0
KEEP_RESULTS = 200
BY_ID = '/dev/serial/by-id'
SKIP = ('OpenCR', 'ROBOTIS', 'CP210')     # 바퀴 제어판 · 라이다


def find_port():
    port = os.environ.get('LAUNCHER_PORT', '').strip()
    if port:
        return port, ''
    names = sorted(os.listdir(BY_ID)) if os.path.isdir(BY_ID) else []
    cands = [n for n in names if not any(s in n for s in SKIP)]
    if len(cands) == 1:
        return os.path.join(BY_ID, cands[0]), ''
    if not cands:
        return None, '아두이노가 연결되지 않음'
    return None, f'아두이노 후보가 여럿이라 고를 수 없음({", ".join(cands)}) — LAUNCHER_PORT 로 지정'


class ArduinoLauncher(Node):
    def __init__(self):
        super().__init__('arduino_launcher')
        self.lock = threading.Lock()
        self.ser = None
        self.port = None
        self.fault = '연결 준비 중'
        self.results = OrderedDict()        # commandId → 마지막으로 보낸 상태(dict)
        self.busy = None
        self.status_pub = self.create_publisher(String, '/inspection/actuator_status', 10)
        self.state_pub = self.create_publisher(String, '/inspection/actuator_state', 10)
        self.create_subscription(String, '/inspection/actuator', self.on_command, 10)
        self.create_timer(1.0, self.publish_state)
        threading.Thread(target=self.keep_connected, daemon=True).start()
        self.get_logger().info('arduino launcher started')

    # ------------------------------------------------------------ 연결
    def keep_connected(self):
        while rclpy.ok():
            if self.ser is None:
                self.connect()
            elif self.busy is None:
                self.drain()                # 쉬는 동안 아두이노가 보낸 줄(다시 켜짐의 READY 등)을 읽어 끊김을 알아챈다
            time.sleep(RECONNECT_SEC)

    def connect(self):
        if serial is None:
            self.set_fault('pyserial 이 설치되지 않음')
            return
        port, why = find_port()
        if port is None:
            self.set_fault(why)
            return
        try:
            ser = serial.Serial(port, BAUD, timeout=0.1)
        except (OSError, serial.SerialException) as e:
            self.set_fault(f'포트를 열 수 없음: {e}')
            return
        end = time.monotonic() + BOOT_WAIT
        ready = False
        while time.monotonic() < end and not ready:
            line = ser.readline().decode('utf-8', 'ignore').strip()
            ready = line == 'READY'
        if not ready:
            # 포트를 열어도 다시 켜지지 않게(-hupcl) 해 둔 경우: 이미 켜져 있으니 GET 으로 살아 있는지 본다
            ser.write(b'GET\n')
            end = time.monotonic() + 1.5
            while time.monotonic() < end and not ready:
                ready = ser.readline().decode('utf-8', 'ignore').strip().startswith('CONF')
        if not ready:
            ser.close()
            self.set_fault('아두이노가 READY 를 보내지 않음(투척 코드가 올라가 있는지 확인)')
            return
        with self.lock:
            self.ser, self.port, self.fault = ser, port, ''
        self.get_logger().info(f'아두이노 연결: {port}')
        self.publish_state()

    def drain(self):
        try:
            with self.lock:
                if self.ser is None:
                    return
                while self.ser.in_waiting:
                    line = self.ser.readline().decode('utf-8', 'ignore').strip()
                    if line == 'READY':
                        self.get_logger().warn('아두이노가 다시 켜짐(READY) — 전원이 흔들렸을 수 있음')
        except (OSError, serial.SerialException) as e:
            self.drop(f'연결 끊김: {e}')

    def drop(self, why):
        with self.lock:
            if self.ser is not None:
                try:
                    self.ser.close()
                except Exception:
                    pass
            self.ser = None
            self.fault = why
        self.get_logger().warn(why)
        self.publish_state()

    def set_fault(self, why):
        if why != self.fault:
            self.get_logger().warn(why)
        self.fault = why

    # ------------------------------------------------------------ 계약
    def publish_state(self):
        body = {'ready': self.ser is not None and self.busy is None, 'remaining': None, 'fault': self.fault}
        self.state_pub.publish(String(data=json.dumps(body, ensure_ascii=False)))

    def send(self, command_id, state, code='', reason='', launched=0):
        body = {'commandId': command_id, 'state': state, 'code': code, 'reason': reason, 'launched': launched}
        self.results[command_id] = body
        self.results.move_to_end(command_id)
        while len(self.results) > KEEP_RESULTS:
            self.results.popitem(last=False)
        self.status_pub.publish(String(data=json.dumps(body, ensure_ascii=False)))

    def on_command(self, msg):
        try:
            d = json.loads(msg.data)
            command_id = str(d['commandId'])
            kind = str(d.get('kind', 'LAUNCH'))
            count = int(d.get('count', 1))
            params = d.get('params') or {}
            if not isinstance(params, dict):
                params = {}
        except (ValueError, KeyError, TypeError) as e:
            self.get_logger().warn(f'invalid actuator command: {e}')
            return
        if command_id in self.results:      # 재전송: 다시 쏘지 않는다
            self.status_pub.publish(String(data=json.dumps(self.results[command_id], ensure_ascii=False)))
            return
        angle = None
        if kind == 'LAUNCH' and params.get('angle') is not None:
            try:
                angle = int(params['angle'])
            except (TypeError, ValueError):
                angle = -1
            if not 0 <= angle <= 180:
                return self.send(command_id, 'FAILED', 'UNSUPPORTED', f'각도는 0~180: {params.get("angle")}')
        if kind not in ('LAUNCH', 'CONFIG') or count < 1:
            return self.send(command_id, 'FAILED', 'UNSUPPORTED', f'지원하지 않는 명령: {kind} x{count}')
        if self.busy is not None:
            return self.send(command_id, 'FAILED', 'NOT_READY', f'다른 명령 실행 중({self.busy})')
        if self.ser is None:
            return self.send(command_id, 'FAILED', 'NOT_READY', self.fault or '아두이노 연결 없음')
        self.busy = command_id
        self.send(command_id, 'ACCEPTED')
        self.publish_state()
        if kind == 'CONFIG':
            threading.Thread(target=self.configure, args=(command_id, params.get('set') or {}), daemon=True).start()
        else:
            threading.Thread(target=self.fire, args=(command_id, count, angle), daemon=True).start()

    def configure(self, command_id, values):
        try:
            lines = [f'SET {str(k).upper()} {int(v)}' for k, v in values.items()] or ['GET']
            conf = ''
            for line in lines:
                conf = self.ask(line)
                if not conf.startswith('CONF'):
                    self.send(command_id, 'FAILED', 'UNSUPPORTED', f'{line} → {conf or "응답 없음"}')
                    return
            self.send(command_id, 'DONE', reason=conf)
            self.get_logger().info(f'{command_id}: {conf}')
        except (TypeError, ValueError) as e:
            self.send(command_id, 'FAILED', 'UNSUPPORTED', f'설정 값 오류: {e}')
        except (OSError, serial.SerialException) as e:
            self.send(command_id, 'FAILED', 'IO', f'시리얼 오류: {e}')
            self.drop(f'연결 끊김: {e}')
        finally:
            self.busy = None
            self.publish_state()

    def ask(self, line):
        """한 줄 보내고 CONF/ERR 줄을 받는다(SET IDLE 은 서보가 움직이는 동안 늦게 온다)"""
        with self.lock:
            ser = self.ser
            if ser is None:
                raise OSError('아두이노 연결 없음')
            ser.reset_input_buffer()
            ser.write((line + '\n').encode())
            end = time.monotonic() + 3.0
            while time.monotonic() < end:
                got = ser.readline().decode('utf-8', 'ignore').strip()
                if got.startswith('CONF') or got.startswith('ERR'):
                    return got
        return ''

    def fire(self, command_id, count, angle=None):
        launched = 0
        try:
            for _ in range(count):
                if not self.fire_once(angle):
                    self.send(command_id, 'FAILED', 'TIMEOUT', f'{FIRE_TIMEOUT:.0f}초 안에 FIRED 가 오지 않음',
                              launched=launched)
                    return
                launched += 1
            self.send(command_id, 'DONE', launched=launched)
            self.get_logger().info(f'{command_id}: {launched}번 투척')
        except (OSError, serial.SerialException) as e:
            self.send(command_id, 'FAILED', 'IO', f'시리얼 오류: {e}', launched=launched)
            self.drop(f'연결 끊김: {e}')
        finally:
            self.busy = None
            self.publish_state()

    def fire_once(self, angle=None):
        with self.lock:
            ser = self.ser
            if ser is None:
                raise OSError('아두이노 연결 없음')
            ser.reset_input_buffer()
            ser.write(b'FIRE\n' if angle is None else f'FIRE {angle}\n'.encode())
            end = time.monotonic() + FIRE_TIMEOUT
            while time.monotonic() < end:
                line = ser.readline().decode('utf-8', 'ignore').strip()
                if line == 'FIRED':
                    return True
                if line == 'READY':     # 쏘는 도중 다시 켜짐 = 서보가 전원을 끌어내려 아두이노가 리셋됨
                    raise OSError('투척 중 아두이노가 다시 켜짐(서보 전원 확인)')
        return False


def main():
    rclpy.init()
    rclpy.spin(ArduinoLauncher())


if __name__ == '__main__':
    main()
