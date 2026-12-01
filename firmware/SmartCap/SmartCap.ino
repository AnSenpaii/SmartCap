/*
 * SmartCap – firmware thật cho mũ hỗ trợ người khiếm thị (ESP32 DevKit).
 *
 * Chức năng:
 *   - 2 cảm biến siêu âm: TRƯỚC (vật cản phía trước) → rung; ĐẦU (vật cản ngang
 *     đầu như cành cây, biển hiệu) → còi bíp. Càng gần càng dồn dập.
 *     Cảnh báo chạy trên mũ, KHÔNG cần điện thoại.
 *   - Nút bấm: nhấn nhanh = Tạm dừng / Chạy lại; giữ 2 giây = SOS.
 *   - Phát hiện té ngã bằng MPU6050: rung + bíp 20 giây. Nhấn nút để hủy,
 *     không hủy thì báo SOS cho app.
 *   - Đo pin Li-ion 1 cell qua cầu chia áp; pin ≤ 20% thì báo app.
 *   - Gửi trạng thái và sự kiện lên app qua BLE, đúng BLE_PROTOCOL.md.
 *     SOS lúc chưa kết nối được giữ lại và gửi ngay khi điện thoại nối lại.
 *
 * Sơ đồ nối dây: xem WIRING.md cùng thư mục.
 * Thư viện: NimBLE-Arduino (h2zero) 2.x. Board: ESP32 Dev Module.
 *
 * Thử không cần linh kiện: mở Serial Monitor 115200, gõ ? để xem lệnh.
 * Thiếu linh kiện nào thì tắt nó ở phần CẤU HÌNH bên dưới.
 */

#include <NimBLEDevice.h>
#include <Wire.h>
#include <math.h>

// ======================= CẤU HÌNH =======================
#define USE_HEAD_SENSOR   1   // có cảm biến siêu âm thứ 2 (ngang đầu)
#define USE_BUZZER        1   // có còi chủ động (active buzzer)
#define USE_IMU           1   // có MPU6050 để phát hiện té ngã
#define USE_BATTERY_SENSE 1   // có cầu chia áp đo pin vào GPIO34

// Chân nối (ESP32 DevKit V1 30/38 chân)
const int PIN_FRONT_TRIG = 5;
const int PIN_FRONT_ECHO = 18;
const int PIN_HEAD_TRIG  = 19;
const int PIN_HEAD_ECHO  = 23;
const int PIN_MOTOR      = 25;   // qua transistor/MOSFET, có PWM
const int PIN_BUZZER     = 26;   // qua transistor
const int PIN_BUTTON     = 27;   // nút nối xuống GND, dùng pull-up trong
const int PIN_LED        = 2;    // LED trên board: sáng = đã nối điện thoại
const int PIN_BATTERY    = 34;   // chỉ đọc ADC1 (ADC2 không dùng được khi bật BLE)
const int PIN_SDA        = 21;
const int PIN_SCL        = 22;
const int PIN_BOOT       = 0;    // nút BOOT trên board, dùng như nút SOS dự phòng

// Ngưỡng khoảng cách (cm)
const int FRONT_NEAR_CM = 60;    // rung liên tục
const int FRONT_MID_CM  = 120;   // rung nhanh
const int FRONT_FAR_CM  = 200;   // rung chậm
const int HEAD_NEAR_CM  = 50;    // bíp liên tục
const int HEAD_FAR_CM   = 110;   // bíp ngắt quãng

const uint8_t MOTOR_DUTY = 200;  // độ mạnh rung 0–255

// Thời gian (ms)
const uint32_t SOS_HOLD_MS        = 2000;
const uint32_t FALL_CANCEL_MS     = 20000;
const uint32_t STATUS_PERIOD_MS   = 5000;
const uint32_t BATTERY_PERIOD_MS  = 10000;
const uint32_t PENDING_SOS_MAX_MS = 15UL * 60 * 1000;  // SOS chờ gửi tối đa 15 phút
const uint32_t SENSOR_ERR_REPEAT  = 5UL * 60 * 1000;

// Pin: cầu chia 100k/100k → điện áp đo = điện áp pin / 2
const float BATTERY_DIVIDER = 2.0f;
const uint8_t LOW_BATTERY_PCT = 20;

// Té ngã (đơn vị g)
const float FREEFALL_G      = 0.45f;  // rơi tự do
const uint32_t FREEFALL_MS  = 60;
const float IMPACT_G        = 2.5f;   // va chạm sau khi rơi
const float HARD_IMPACT_G   = 3.5f;   // va chạm rất mạnh, không cần thấy rơi
const float STILL_TOL_G     = 0.20f;  // nằm yên: |a| gần 1 g

// ======================= GIAO THỨC BLE =======================
#define DEVICE_NAME  "SmartCap"
#define SERVICE_UUID "6e400001-5c3a-4f1b-9d2e-a1b2c3d4e5f6"
#define CHAR_UUID    "6e400002-5c3a-4f1b-9d2e-a1b2c3d4e5f6"

enum : uint8_t { TYPE_STATUS = 0x01, TYPE_EVENT = 0x02 };
enum : uint8_t { STATE_RUN = 0x00, STATE_PAUSE = 0x01, STATE_FALL_SUSPECT = 0x02, STATE_SOS = 0x03 };
enum : uint8_t {
  EVENT_SOS = 0x01, EVENT_LOW_BATTERY = 0x02, EVENT_SENSOR_ERROR = 0x03,
  EVENT_FALL_SUSPECT = 0x04, EVENT_FALL_CANCEL = 0x05, EVENT_FALL_TIMEOUT = 0x06
};

NimBLEServer* server = nullptr;
NimBLECharacteristic* bleChar = nullptr;

uint8_t state = STATE_RUN;
uint8_t battery = 100;
bool debugDistances = false;

// ======================= ĐẦU RA: RUNG + CÒI =======================
void motorInit() {
#if ESP_ARDUINO_VERSION_MAJOR >= 3
  ledcAttach(PIN_MOTOR, 5000, 8);
#else
  ledcSetup(0, 5000, 8);
  ledcAttachPin(PIN_MOTOR, 0);
#endif
}

void motorWrite(uint8_t duty) {
#if ESP_ARDUINO_VERSION_MAJOR >= 3
  ledcWrite(PIN_MOTOR, duty);
#else
  ledcWrite(0, duty);
#endif
}

void buzzerWrite(bool on) {
#if USE_BUZZER
  digitalWrite(PIN_BUZZER, on ? HIGH : LOW);
#else
  (void)on;
#endif
}

// "Cue" = chuỗi rung/bíp báo hiệu (xác nhận SOS, tạm dừng, té ngã...).
// Khi cue đang phát, cảnh báo vật cản tạm nhường.
struct Step { uint8_t motor; bool buzz; uint16_t ms; };

const Step CUE_START[]     = { {MOTOR_DUTY, true, 150}, {0, false, 0} };
const Step CUE_CONNECT[]   = { {0, true, 80}, {0, false, 80}, {0, true, 80} };
const Step CUE_DISCONNECT[] = { {MOTOR_DUTY, false, 600} };
const Step CUE_PAUSE[]     = { {MOTOR_DUTY, true, 100}, {0, false, 120}, {MOTOR_DUTY, true, 100} };
const Step CUE_RESUME[]    = { {MOTOR_DUTY, true, 250} };
const Step CUE_SOS[]       = { {255, true, 1000}, {0, false, 200}, {255, true, 300} };
const Step CUE_SOS_SENT[]  = { {0, true, 60}, {0, false, 60}, {0, true, 60}, {0, false, 60}, {0, true, 60} };
const Step CUE_FALL[]      = { {255, true, 400}, {0, false, 400} };   // lặp
const Step CUE_CANCEL[]    = { {MOTOR_DUTY, false, 150}, {0, false, 100}, {MOTOR_DUTY, false, 150} };
const Step CUE_ERROR[]     = { {0, true, 500}, {0, false, 200}, {0, true, 500}, {0, false, 200}, {0, true, 500} };
const Step CUE_LOWBATT[]   = { {0, true, 120}, {0, false, 300}, {0, true, 120} };

#define CUE(arr) arr, (uint8_t)(sizeof(arr) / sizeof(arr[0]))

const Step* cueSteps = nullptr;
uint8_t cueLen = 0, cueIdx = 0;
uint32_t cueStepAt = 0;
bool cueLoop = false;

void playCue(const Step* steps, uint8_t len, bool loop = false) {
  cueSteps = steps; cueLen = len; cueIdx = 0; cueLoop = loop; cueStepAt = millis();
  motorWrite(steps[0].motor);
  buzzerWrite(steps[0].buzz);
}

void stopCue() {
  cueSteps = nullptr;
  motorWrite(0);
  buzzerWrite(false);
}

// Trả về true nếu cue còn đang phát.
bool updateCue() {
  if (!cueSteps) return false;
  if (millis() - cueStepAt < cueSteps[cueIdx].ms) return true;
  cueStepAt = millis();
  if (++cueIdx >= cueLen) {
    if (!cueLoop) { stopCue(); return false; }
    cueIdx = 0;
  }
  motorWrite(cueSteps[cueIdx].motor);
  buzzerWrite(cueSteps[cueIdx].buzz);
  return true;
}

// Nhịp cảnh báo vật cản: onMs = 0 → tắt; offMs = 0 → liên tục.
struct Pulser {
  uint16_t onMs = 0, offMs = 0;
  bool level = false;
  uint32_t t0 = 0;

  void set(uint16_t on, uint16_t off) {
    if (on == onMs && off == offMs) return;
    onMs = on; offMs = off;
    // Chuyển sang nhịp mới thì bật ngay để phản ứng nhanh khi vật cản tới gần.
    level = on > 0; t0 = millis();
  }

  bool update() {
    if (onMs == 0) return false;
    if (offMs == 0) return true;
    uint32_t dt = millis() - t0;
    if (level && dt >= onMs) { level = false; t0 = millis(); }
    else if (!level && dt >= offMs) { level = true; t0 = millis(); }
    return level;
  }
};

Pulser motorPulse, buzzPulse;

// ======================= CẢM BIẾN SIÊU ÂM =======================
const uint32_t ECHO_TIMEOUT_US = 25000;   // ~4,3 m
const int NO_OBSTACLE = 9999;

struct Sonar {
  int trig, echo;
  int hist[3] = { NO_OBSTACLE, NO_OBSTACLE, NO_OBSTACLE };
  uint8_t idx = 0;
  int stuckCount = 0;
  int cm = NO_OBSTACLE;   // đã lọc trung vị 3 lần đo

  void begin() {
    pinMode(trig, OUTPUT);
    digitalWrite(trig, LOW);
    pinMode(echo, INPUT);
  }

  void measure() {
    int raw;
    if (digitalRead(echo) == HIGH) {
      // Chân ECHO kẹt mức cao: đứt dây, cảm biến hỏng hoặc chưa kịp hết xung trước.
      stuckCount++;
      raw = NO_OBSTACLE;
    } else {
      stuckCount = 0;
      digitalWrite(trig, HIGH);
      delayMicroseconds(10);
      digitalWrite(trig, LOW);
      unsigned long us = pulseIn(echo, HIGH, ECHO_TIMEOUT_US);
      raw = (us == 0) ? NO_OBSTACLE : (int)(us / 58);
      if (raw < 3) raw = NO_OBSTACLE;   // nhiễu
    }
    hist[idx] = raw;
    idx = (idx + 1) % 3;
    int a = hist[0], b = hist[1], c = hist[2];
    cm = max(min(a, b), min(max(a, b), c));   // trung vị
  }

  bool faulty() const { return stuckCount >= 20; }   // ~2 giây liên tục
};

Sonar front{ PIN_FRONT_TRIG, PIN_FRONT_ECHO };
#if USE_HEAD_SENSOR
Sonar head{ PIN_HEAD_TRIG, PIN_HEAD_ECHO };
#endif

// ======================= MPU6050 =======================
const uint8_t IMU_ADDR = 0x68;
bool imuOk = false;
uint8_t imuFailCount = 0;

bool imuWrite(uint8_t reg, uint8_t val) {
  Wire.beginTransmission(IMU_ADDR);
  Wire.write(reg);
  Wire.write(val);
  return Wire.endTransmission() == 0;
}

bool imuInit() {
  Wire.begin(PIN_SDA, PIN_SCL);
  Wire.setClock(400000);
  if (!imuWrite(0x6B, 0x00)) return false;   // thức dậy
  imuWrite(0x1C, 0x10);                       // thang ±8 g → 4096 LSB/g
  imuWrite(0x1A, 0x03);                       // lọc thông thấp ~44 Hz
  Wire.beginTransmission(IMU_ADDR);
  Wire.write(0x75);                            // WHO_AM_I
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom(IMU_ADDR, (uint8_t)1) != 1) return false;
  uint8_t id = Wire.read();
  // MPU6050 = 0x68; các bản clone/MPU6500/9250 trả 0x70, 0x71, 0x73, 0x98...
  return id != 0x00 && id != 0xFF;
}

// Độ lớn gia tốc tổng (g). Trả false nếu đọc lỗi.
bool imuReadG(float& g) {
  Wire.beginTransmission(IMU_ADDR);
  Wire.write(0x3B);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom(IMU_ADDR, (uint8_t)6) != 6) return false;
  int16_t ax = (Wire.read() << 8) | Wire.read();
  int16_t ay = (Wire.read() << 8) | Wire.read();
  int16_t az = (Wire.read() << 8) | Wire.read();
  g = sqrtf((float)ax * ax + (float)ay * ay + (float)az * az) / 4096.0f;
  return true;
}

// ======================= BLE =======================
bool connected = false;

void sendPacket(uint8_t type, uint8_t code) {
  if (!bleChar) return;   // BLE chưa khởi tạo xong
  uint8_t pkt[3] = { type, code, battery };
  bleChar->setValue(pkt, sizeof(pkt));
  if (connected) bleChar->notify();
}

void sendStatus() { sendPacket(TYPE_STATUS, state); }

// SOS / té ngã quá hạn: nếu chưa nối điện thoại thì giữ lại để gửi sau.
uint8_t pendingEvent = 0;
uint32_t pendingSince = 0;
// Gửi lặp SOS thêm 2 lần (3 s, 10 s) cho chắc; app tự bỏ trùng trong 60 s.
uint8_t resendCode = 0;
uint32_t resendAt[2];
uint8_t resendLeft = 0;

void sendEvent(uint8_t code, const char* name) {
  Serial.printf("Sự kiện: %s%s\n", name, connected ? "" : " (chưa nối điện thoại)");
  sendPacket(TYPE_EVENT, code);
  if (code == EVENT_SOS || code == EVENT_FALL_TIMEOUT) {
    if (connected) {
      resendCode = code;
      resendAt[0] = millis() + 3000;
      resendAt[1] = millis() + 10000;
      resendLeft = 2;
    } else {
      pendingEvent = code;
      pendingSince = millis();
    }
  }
}

void updateBle() {
  bool now = server->getConnectedCount() > 0;
  if (now != connected) {
    connected = now;
    digitalWrite(PIN_LED, connected ? HIGH : LOW);
    if (connected) {
      Serial.println("Điện thoại đã kết nối.");
      delay(500);   // chờ app bật notify
      sendStatus();
      playCue(CUE(CUE_CONNECT));
      if (pendingEvent && millis() - pendingSince < PENDING_SOS_MAX_MS) {
        uint8_t code = pendingEvent;
        pendingEvent = 0;
        sendEvent(code, "SOS đang chờ");
        playCue(CUE(CUE_SOS_SENT));
      }
      pendingEvent = 0;
    } else {
      Serial.println("Mất kết nối, quảng bá lại...");
      playCue(CUE(CUE_DISCONNECT));
      if (!NimBLEDevice::getAdvertising()->isAdvertising()) NimBLEDevice::startAdvertising();
    }
  }

  while (resendLeft && connected && (int32_t)(millis() - resendAt[2 - resendLeft]) >= 0) {
    sendPacket(TYPE_EVENT, resendCode);
    resendLeft--;
  }

  static uint32_t lastStatus = 0;
  if (millis() - lastStatus >= STATUS_PERIOD_MS) {
    lastStatus = millis();
    sendStatus();
  }
}

// ======================= TRẠNG THÁI =======================
uint32_t fallSince = 0;

void setState(uint8_t s) {
  state = s;
  sendStatus();
}

void triggerSos() {
  setState(STATE_SOS);
  playCue(CUE(CUE_SOS));
  sendEvent(EVENT_SOS, "SOS");
}

void togglePause() {
  if (state == STATE_PAUSE) {
    setState(STATE_RUN);
    playCue(CUE(CUE_RESUME));
    Serial.println("Chạy lại cảnh báo vật cản");
  } else {
    setState(STATE_PAUSE);
    playCue(CUE(CUE_PAUSE));
    Serial.println("Tạm dừng cảnh báo vật cản");
  }
}

void fallSuspected() {
  if (state == STATE_FALL_SUSPECT || state == STATE_SOS) return;
  fallSince = millis();
  setState(STATE_FALL_SUSPECT);
  sendEvent(EVENT_FALL_SUSPECT, "Nghi té ngã");
  playCue(CUE(CUE_FALL), true);
}

void cancelFall() {
  setState(STATE_RUN);
  sendEvent(EVENT_FALL_CANCEL, "Hủy té ngã");
  playCue(CUE(CUE_CANCEL));
}

void updateFallTimeout() {
  if (state == STATE_FALL_SUSPECT && millis() - fallSince >= FALL_CANCEL_MS) {
    setState(STATE_SOS);
    sendEvent(EVENT_FALL_TIMEOUT, "Té ngã không được hủy");
    playCue(CUE(CUE_SOS));
  }
}

// ======================= NÚT BẤM =======================
// Nhấn nhanh: Tạm dừng/Chạy; khi nghi té ngã: hủy; khi đang SOS: về Chạy.
// Giữ 2 giây: SOS.
void updateButton() {
  static bool lastDown = false;
  static uint32_t downAt = 0, lastChange = 0;
  static bool longFired = false;

  bool down = digitalRead(PIN_BUTTON) == LOW || digitalRead(PIN_BOOT) == LOW;
  if (down != lastDown && millis() - lastChange > 30) {   // chống dội 30 ms
    lastChange = millis();
    lastDown = down;
    if (down) {
      downAt = millis();
      longFired = false;
      if (state == STATE_FALL_SUSPECT) { cancelFall(); longFired = true; }
    } else if (!longFired) {
      if (state == STATE_SOS) {
        setState(STATE_RUN);
        playCue(CUE(CUE_RESUME));
        Serial.println("Thoát SOS, chạy lại");
      } else {
        togglePause();
      }
    }
  }
  if (down && !longFired && millis() - downAt >= SOS_HOLD_MS) {
    longFired = true;
    triggerSos();
  }
}

// ======================= VẬT CẢN =======================
void updateSonars() {
  static uint32_t lastPing = 0;
  static bool turnHead = false;
  if (millis() - lastPing < 50) return;   // 2 cảm biến luân phiên, mỗi cái 100 ms
  lastPing = millis();
#if USE_HEAD_SENSOR
  if (turnHead) head.measure(); else front.measure();
  turnHead = !turnHead;
#else
  front.measure();
#endif

  if (debugDistances) {
#if USE_HEAD_SENSOR
    Serial.printf("Trước: %4d cm   Đầu: %4d cm\n", front.cm, head.cm);
#else
    Serial.printf("Trước: %4d cm\n", front.cm);
#endif
  }
}

void updateObstacleAlerts() {
  if (state != STATE_RUN) {
    motorPulse.set(0, 0);
    buzzPulse.set(0, 0);
    return;
  }
  int f = front.cm;
#if USE_HEAD_SENSOR
  int h = head.cm;
#else
  int h = NO_OBSTACLE;
#endif
#if !USE_BUZZER
  f = min(f, h);   // không có còi thì vật cản ngang đầu cũng báo bằng rung
  h = NO_OBSTACLE;
#endif

  if (f <= FRONT_NEAR_CM)     motorPulse.set(1, 0);
  else if (f <= FRONT_MID_CM) motorPulse.set(100, 150);
  else if (f <= FRONT_FAR_CM) motorPulse.set(100, 500);
  else                        motorPulse.set(0, 0);

  if (h <= HEAD_NEAR_CM)      buzzPulse.set(1, 0);
  else if (h <= HEAD_FAR_CM)  buzzPulse.set(60, 200);
  else                        buzzPulse.set(0, 0);
}

void applyOutputs() {
  bool m = motorPulse.update();
  bool b = buzzPulse.update();
  if (updateCue()) return;   // cue đang phát thì nhường
  motorWrite(m ? MOTOR_DUTY : 0);
  buzzerWrite(b);
}

// ======================= TÉ NGÃ =======================
void updateFallDetect() {
#if USE_IMU
  static uint32_t lastSample = 0;
  static uint32_t freefallStart = 0;
  static uint32_t impactWindowUntil = 0;
  static uint32_t stillFrom = 0, stillUntil = 0;
  static uint16_t stillN = 0, stillOk = 0;

  if (!imuOk || millis() - lastSample < 10) return;
  lastSample = millis();

  float g;
  if (!imuReadG(g)) {
    if (++imuFailCount >= 50) imuOk = false;   // báo lỗi ở updateSensorHealth
    return;
  }
  imuFailCount = 0;
  if (state == STATE_FALL_SUSPECT || state == STATE_SOS) return;
  uint32_t now = millis();

  // 1. Rơi tự do ≥ 60 ms → mở cửa sổ 1 giây chờ va chạm
  if (g < FREEFALL_G) {
    if (!freefallStart) freefallStart = now;
  } else {
    if (freefallStart && now - freefallStart >= FREEFALL_MS) impactWindowUntil = now + 1000;
    freefallStart = 0;
  }

  // 2. Va chạm → sau 1 giây kiểm tra 2 giây xem có nằm yên không
  if (!stillUntil && (g > HARD_IMPACT_G || (g > IMPACT_G && (int32_t)(impactWindowUntil - now) > 0))) {
    impactWindowUntil = 0;
    stillFrom = now + 1000;
    stillUntil = stillFrom + 2000;
    stillN = stillOk = 0;
    Serial.printf("Va chạm %.1f g, kiểm tra nằm yên...\n", g);
  }

  // 3. Nằm yên ≥ 80% thời gian → nghi té ngã
  if (stillUntil && (int32_t)(now - stillFrom) >= 0) {
    stillN++;
    if (fabsf(g - 1.0f) < STILL_TOL_G) stillOk++;
    if ((int32_t)(now - stillUntil) >= 0) {
      stillUntil = 0;
      if (stillOk * 10 >= stillN * 8) fallSuspected();
      else Serial.println("Đã cử động lại, bỏ qua.");
    }
  }
#endif
}

// ======================= PIN =======================
uint8_t voltageToPercent(float v) {
  // Đường xả gần đúng của cell Li-ion
  static const float V[] = { 3.30f, 3.50f, 3.60f, 3.70f, 3.75f, 3.80f, 3.85f, 3.95f, 4.05f, 4.20f };
  static const uint8_t P[] = { 0, 5, 10, 25, 40, 50, 60, 75, 90, 100 };
  if (v <= V[0]) return 0;
  for (int i = 1; i < 10; i++) {
    if (v <= V[i]) return P[i - 1] + (uint8_t)((v - V[i - 1]) / (V[i] - V[i - 1]) * (P[i] - P[i - 1]));
  }
  return 100;
}

void updateBattery(bool force = false) {
#if USE_BATTERY_SENSE
  static uint32_t last = 0;
  static bool lowSent = false;
  if (!force && millis() - last < BATTERY_PERIOD_MS) return;
  last = millis();

  uint32_t mv = 0;
  for (int i = 0; i < 16; i++) mv += analogReadMilliVolts(PIN_BATTERY);
  float v = mv / 16.0f / 1000.0f * BATTERY_DIVIDER;
  uint8_t pct = voltageToPercent(v);
  // Lọc để % không nhảy lung tung khi rung/bíp làm sụt áp
  battery = force ? pct : (uint8_t)((battery * 3 + pct) / 4);

  if (!lowSent && battery <= LOW_BATTERY_PCT) {
    lowSent = true;
    sendEvent(EVENT_LOW_BATTERY, "Pin yếu");
    playCue(CUE(CUE_LOWBATT));
  } else if (lowSent && battery >= LOW_BATTERY_PCT + 10) {
    lowSent = false;   // đã sạc
  }
#else
  (void)force;
#endif
}

// ======================= LỖI CẢM BIẾN =======================
void updateSensorHealth() {
  static uint32_t lastReport = 0;
  static bool wasBad = false;
  static uint32_t lastImuRetry = 0;

#if USE_IMU
  if (!imuOk && millis() - lastImuRetry > 5000) {   // thử nối lại MPU6050
    lastImuRetry = millis();
    imuOk = imuInit();
    if (imuOk) { imuFailCount = 0; Serial.println("MPU6050 hoạt động lại."); }
  }
  bool imuBad = !imuOk;
#else
  bool imuBad = false;
#endif
  bool frontBad = front.faulty();
#if USE_HEAD_SENSOR
  bool headBad = head.faulty();
#else
  bool headBad = false;
#endif
  bool bad = frontBad || headBad || imuBad;

  if (bad && (!wasBad || millis() - lastReport >= SENSOR_ERR_REPEAT)) {
    lastReport = millis();
    Serial.printf("Lỗi cảm biến:%s%s%s\n", frontBad ? " siêu âm trước" : "",
                  headBad ? " siêu âm đầu" : "", imuBad ? " MPU6050" : "");
    sendEvent(EVENT_SENSOR_ERROR, "Lỗi cảm biến");
    playCue(CUE(CUE_ERROR));
  }
  if (!bad && wasBad) Serial.println("Cảm biến bình thường trở lại.");
  wasBad = bad;
}

// ======================= SERIAL (thử nghiệm) =======================
void printHelp() {
  Serial.println();
  Serial.println("=== SmartCap ===");
  Serial.println("s=SOS  p=Tạm dừng/Chạy  f=giả lập té ngã  c=hủy té ngã");
  Serial.println("d=bật/tắt in khoảng cách  b=in pin  ?=trợ giúp");
  Serial.println("Nút: nhấn nhanh=Tạm dừng/Chạy, giữ 2s=SOS, nhấn khi té ngã=hủy");
  Serial.println();
}

void handleCommand(char c) {
  switch (c) {
    case 's': triggerSos(); break;
    case 'p': togglePause(); break;
    case 'f': fallSuspected(); break;
    case 'c': if (state == STATE_FALL_SUSPECT) cancelFall(); break;
    case 'd': debugDistances = !debugDistances; break;
    case 'b': Serial.printf("Pin: %u%%\n", battery); break;
    case '?': printHelp(); break;
    case '\r': case '\n': case ' ': break;
    default: Serial.printf("Lệnh không rõ: '%c' (gõ ? để xem trợ giúp)\n", c);
  }
}

// ======================= SETUP / LOOP =======================
void setup() {
  Serial.begin(115200);
  pinMode(PIN_LED, OUTPUT);
  digitalWrite(PIN_LED, LOW);
  pinMode(PIN_BUTTON, INPUT_PULLUP);
  pinMode(PIN_BOOT, INPUT_PULLUP);
#if USE_BUZZER
  pinMode(PIN_BUZZER, OUTPUT);
  digitalWrite(PIN_BUZZER, LOW);
#endif
  motorInit();
  motorWrite(0);

  front.begin();
#if USE_HEAD_SENSOR
  head.begin();
#endif
#if USE_IMU
  imuOk = imuInit();
  Serial.println(imuOk ? "MPU6050: OK" : "MPU6050: KHÔNG thấy (kiểm tra dây SDA/SCL)");
#endif
#if USE_BATTERY_SENSE
  analogSetPinAttenuation(PIN_BATTERY, ADC_11db);
  updateBattery(true);
#endif

  NimBLEDevice::init(DEVICE_NAME);
  NimBLEDevice::setPower(9);   // dBm, tối đa để giữ kết nối khi điện thoại trong túi
  server = NimBLEDevice::createServer();
  server->advertiseOnDisconnect(true);
  NimBLEService* svc = server->createService(SERVICE_UUID);
  bleChar = svc->createCharacteristic(CHAR_UUID, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(SERVICE_UUID);
  adv->setName(DEVICE_NAME);
  adv->start();

  printHelp();
  Serial.printf("Pin: %u%%. Đang quảng bá BLE tên \"%s\".\n", battery, DEVICE_NAME);
  sendStatus();
  playCue(CUE(CUE_START));
}

void loop() {
  while (Serial.available()) handleCommand((char)Serial.read());
  updateButton();
  updateSonars();
  updateFallDetect();
  updateFallTimeout();
  updateObstacleAlerts();
  applyOutputs();
  updateBattery();
  updateSensorHealth();
  updateBle();
  delay(2);
}
