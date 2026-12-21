// 투척 장치: 팀원 fire_launcher.ino 의 통신(READY · FIRE→FIRED · BUZ_ON/BUZ_OFF, 9600)은 그대로,
// 서보 구동만 9imod BLS-HV20KG(8.4V)용 Timer1 고속 PWM(333Hz, 500~2500us)으로 바꾼 판.
// 서보 신호는 반드시 9번 핀(OC1A). Servo 라이브러리는 쓰지 않는다(같은 Timer1 을 씀).
//
// 명령(줄 단위, 9600):
//   FIRE            기본 투척 각도로 던지고 FIRED
//   FIRE 160        이번 한 번만 160도로 던지고 FIRED
//   SET FIRE 170    기본 투척 각도를 바꿔 기억(EEPROM, 전원이 꺼져도 유지) → CONF ...
//   SET IDLE 10     대기 각도(바꾸면 그 각도로 천천히 움직인다) → CONF ...
//   SET HOLD 600    투척 각도에서 머무는 시간(ms) → CONF ...
//   SET RETURN 1000 대기 각도로 천천히 돌아오는 시간(ms, 0 이면 한 번에) → CONF ...
//   GET             CONF IDLE=0 FIRE=180 HOLD=600 RETURN=1000
//   잘못된 명령은 ERR <이유>
// 처음 올리면(EEPROM 이 비어 있으면) 아래 기본값을 쓴다.

#include <EEPROM.h>

#define MAX_ANGLE 180.0     // 180도 모델. 270도 모델이면 270.0
const int PULSE_MIN = 500;  // us
const int PULSE_MAX = 2500; // us

const int SERVO_PIN = 9;
const int BUZZER_PIN = 8;

struct Conf {
  uint16_t magic;
  int16_t idle;      // 도
  int16_t fire;      // 도
  int16_t holdMs;
  int16_t returnMs;
};
const uint16_t MAGIC = 0x7A31;
Conf conf = {MAGIC, 0, 180, 600, 1000};   // 기본값
float current = 0;                        // 지금 서보에 준 각도

inline void setServoPulse(int microseconds) {
  microseconds = constrain(microseconds, PULSE_MIN, PULSE_MAX);
  OCR1A = microseconds * 2;   // 1틱 = 0.5us
}

void setServoAngle(float angle) {
  angle = constrain(angle, 0.0, MAX_ANGLE);
  current = angle;
  int pulse = PULSE_MIN + (int)((angle / MAX_ANGLE) * (PULSE_MAX - PULSE_MIN));
  setServoPulse(pulse);
}

// from → to 로 ms 동안 1도씩 나눠 천천히 움직인다
void moveSlow(float from, float to, int ms) {
  int steps = (int)abs(to - from);
  for (int i = 1; i <= steps && ms > 0; i++) {
    setServoAngle(from + (to - from) * i / steps);
    delay(ms / steps);
  }
  setServoAngle(to);
}

void printConf() {
  Serial.print("CONF IDLE="); Serial.print(conf.idle);
  Serial.print(" FIRE="); Serial.print(conf.fire);
  Serial.print(" HOLD="); Serial.print(conf.holdMs);
  Serial.print(" RETURN="); Serial.println(conf.returnMs);
}

void fire(int angle) {
  setServoAngle(angle);          // 앞으로 휘둘러 던진다
  delay(conf.holdMs);
  moveSlow(angle, conf.idle, conf.returnMs);   // 대기 각도로 천천히 돌아온다
  delay(300);                    // 다 돌아온 뒤 완료를 알린다
  Serial.println("FIRED");
}

bool readInt(const String& s, int lo, int hi, int& out) {
  if (s.length() == 0) return false;
  for (unsigned i = 0; i < s.length(); i++) {
    if (!isDigit(s[i]) && !(i == 0 && s[i] == '-')) return false;
  }
  long v = s.toInt();
  if (v < lo || v > hi) return false;
  out = (int)v;
  return true;
}

void setup() {
  Serial.begin(9600);

  pinMode(BUZZER_PIN, OUTPUT);
  digitalWrite(BUZZER_PIN, LOW);

  Conf saved;
  EEPROM.get(0, saved);
  if (saved.magic == MAGIC) conf = saved;

  // 각도를 먼저 넣고 나서 PWM 출력을 켠다(켜는 순간 엉뚱한 펄스로 서보가 튀지 않게)
  ICR1 = 5999;
  setServoAngle(conf.idle);
  // Timer1 Fast PWM(Mode 14, TOP=ICR1), 8분주 → 주기 3000us(333Hz)
  TCCR1A = (1 << COM1A1) | (1 << WGM11);
  TCCR1B = (1 << WGM13) | (1 << WGM12) | (1 << CS11);
  pinMode(SERVO_PIN, OUTPUT);

  Serial.println("READY");
}

void loop() {
  if (Serial.available() <= 0) return;
  String cmd = Serial.readStringUntil('\n');
  cmd.trim();
  cmd.toUpperCase();
  int v;

  if (cmd == "BUZ_ON") {
    digitalWrite(BUZZER_PIN, HIGH);
  } else if (cmd == "BUZ_OFF") {
    digitalWrite(BUZZER_PIN, LOW);
  } else if (cmd == "FIRE") {
    fire(conf.fire);
  } else if (cmd.startsWith("FIRE ")) {
    if (readInt(cmd.substring(5), 0, (int)MAX_ANGLE, v)) fire(v);
    else Serial.println("ERR angle 0-180");
  } else if (cmd == "GET") {
    printConf();
  } else if (cmd.startsWith("SET ")) {
    String rest = cmd.substring(4);
    int sp = rest.indexOf(' ');
    String key = sp < 0 ? rest : rest.substring(0, sp);
    String val = sp < 0 ? "" : rest.substring(sp + 1);
    val.trim();
    if (key == "FIRE" && readInt(val, 0, (int)MAX_ANGLE, v)) {
      conf.fire = v;
    } else if (key == "IDLE" && readInt(val, 0, (int)MAX_ANGLE, v)) {
      moveSlow(current, v, 600);
      conf.idle = v;
    } else if (key == "HOLD" && readInt(val, 0, 3000, v)) {
      conf.holdMs = v;
    } else if (key == "RETURN" && readInt(val, 0, 5000, v)) {
      conf.returnMs = v;
    } else {
      Serial.println("ERR SET FIRE|IDLE 0-180, HOLD 0-3000, RETURN 0-5000");
      return;
    }
    EEPROM.put(0, conf);
    printConf();
  } else if (cmd.length() > 0) {
    Serial.println("ERR unknown");
  }
}
