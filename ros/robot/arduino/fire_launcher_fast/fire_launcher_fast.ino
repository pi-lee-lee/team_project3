// 투척 장치: 팀원 fire_launcher.ino 의 통신(READY · FIRE→FIRED · BUZ_ON/BUZ_OFF, 9600)은 그대로,
// 서보 구동만 9imod BLS-HV20KG(8.4V)용 Timer1 고속 PWM(333Hz, 500~2500us)으로 바꾼 판.
// 서보 신호는 반드시 9번 핀(OC1A). Servo 라이브러리는 쓰지 않는다(같은 Timer1 을 씀).

#define MAX_ANGLE 180.0     // 180도 모델. 270도 모델이면 270.0
const int PULSE_MIN = 500;  // us
const int PULSE_MAX = 2500; // us

const int SERVO_PIN = 9;
const int BUZZER_PIN = 8;

const float IDLE_ANGLE = 0;    // 대기 각도: 켜지면 여기서 기다리고, 던진 뒤 여기로 돌아온다
const float FIRE_ANGLE = 110;   // 투척 각도: 여기로 휘둘러 던진다
const int FIRE_HOLD_MS = 600;  // 투척 각도에서 머무는 시간

inline void setServoPulse(int microseconds) {
  microseconds = constrain(microseconds, PULSE_MIN, PULSE_MAX);
  OCR1A = microseconds * 2;   // 1틱 = 0.5us
}

void setServoAngle(float angle) {
  angle = constrain(angle, 0.0, MAX_ANGLE);
  int pulse = PULSE_MIN + (int)((angle / MAX_ANGLE) * (PULSE_MAX - PULSE_MIN));
  setServoPulse(pulse);
}

void setup() {
  Serial.begin(9600);

  pinMode(BUZZER_PIN, OUTPUT);
  digitalWrite(BUZZER_PIN, LOW);

  pinMode(SERVO_PIN, OUTPUT);
  // Timer1 Fast PWM(Mode 14, TOP=ICR1), 8분주 → 주기 3000us(333Hz)
  TCCR1A = (1 << COM1A1) | (1 << WGM11);
  TCCR1B = (1 << WGM13) | (1 << WGM12) | (1 << CS11);
  ICR1 = 5999;
  setServoAngle(IDLE_ANGLE);

  Serial.println("READY");
}

void loop() {
  if (Serial.available() > 0) {
    String cmd = Serial.readStringUntil('\n');
    cmd.trim();

    if (cmd == "BUZ_ON") {
      digitalWrite(BUZZER_PIN, HIGH);
    } else if (cmd == "BUZ_OFF") {
      digitalWrite(BUZZER_PIN, LOW);
    } else if (cmd == "FIRE") {
      setServoAngle(FIRE_ANGLE);   // 앞으로 휘둘러 던진다
      delay(FIRE_HOLD_MS);
      setServoAngle(IDLE_ANGLE);   // 대기 각도로 돌아온다
      delay(300);                  // 돌아올 때까지 기다린 뒤 완료를 알린다
      Serial.println("FIRED");
    }
  }
}
