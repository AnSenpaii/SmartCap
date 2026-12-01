/*
 * SmartCapSim – giả lập mũ để thử ứng dụng Android khi chưa lắp cảm biến.
 *
 * Chỉ cần board ESP32 DevKit cắm USB. Board quảng bá BLE tên "SmartCap" đúng
 * giao thức trong BLE_PROTOCOL.md, gửi gói Trạng thái mỗi 5 giây, và gửi gói
 * Sự kiện khi bạn gõ lệnh trong Serial Monitor (115200 baud) hoặc bấm nút BOOT.
 *
 * Lệnh Serial Monitor:
 *   s  SOS                      b  pin yếu (đặt pin 15%)
 *   e  lỗi cảm biến             p  đổi Chạy / Tạm dừng
 *   f  nghi té ngã              c  hủy té ngã
 *   t  té ngã quá hạn hủy (app sẽ gửi SMS như SOS)
 *   +  pin +10%                 -  pin -10%
 *   ?  in trợ giúp
 *
 * Nút BOOT (GPIO 0) trên board: giữ 2 giây = SOS, giống nút SOS thật.
 *
 * Thư viện cần cài: NimBLE-Arduino (h2zero), bản 1.4.x hoặc 2.x đều được.
 */

#include <NimBLEDevice.h>

// ---- Giao thức (phải khớp Protocol.kt trong app) ----
#define DEVICE_NAME  "SmartCap"
#define SERVICE_UUID "6e400001-5c3a-4f1b-9d2e-a1b2c3d4e5f6"
#define CHAR_UUID    "6e400002-5c3a-4f1b-9d2e-a1b2c3d4e5f6"

enum : uint8_t { TYPE_STATUS = 0x01, TYPE_EVENT = 0x02 };
enum : uint8_t { STATE_RUN = 0x00, STATE_PAUSE = 0x01, STATE_FALL_SUSPECT = 0x02, STATE_SOS = 0x03 };
enum : uint8_t {
  EVENT_SOS = 0x01, EVENT_LOW_BATTERY = 0x02, EVENT_SENSOR_ERROR = 0x03,
  EVENT_FALL_SUSPECT = 0x04, EVENT_FALL_CANCEL = 0x05, EVENT_FALL_TIMEOUT = 0x06
};

// ---- Phần cứng ----
const int PIN_BOOT = 0;    // nút BOOT có sẵn trên DevKit, nhấn = LOW
const int PIN_LED  = 2;    // LED xanh trên đa số DevKit (sáng khi đã kết nối)
const uint32_t STATUS_PERIOD_MS = 5000;
const uint32_t SOS_HOLD_MS = 2000;

NimBLEServer* server = nullptr;
NimBLECharacteristic* ch = nullptr;

uint8_t state = STATE_RUN;
uint8_t battery = 80;
bool wasConnected = false;

void sendPacket(uint8_t type, uint8_t code, bool log) {
  uint8_t pkt[3] = { type, code, battery };
  ch->setValue(pkt, sizeof(pkt));
  bool connected = server->getConnectedCount() > 0;
  if (connected) ch->notify();
  if (log) {
    Serial.printf("-> gửi %02X %02X %02X%s\n", type, code, battery,
                  connected ? "" : "  (chưa có điện thoại kết nối)");
  }
}

void sendStatus() { sendPacket(TYPE_STATUS, state, true); }

void sendStatusQuiet() { sendPacket(TYPE_STATUS, state, false); }

void sendEvent(uint8_t code, const char* name) {
  Serial.printf("Sự kiện: %s\n", name);
  sendPacket(TYPE_EVENT, code, true);
}

void printHelp() {
  Serial.println();
  Serial.println("=== SmartCapSim ===");
  Serial.println("s=SOS  b=pin yếu  e=lỗi cảm biến  p=Chạy/Tạm dừng");
  Serial.println("f=nghi té ngã  c=hủy té ngã  t=té ngã quá hạn");
  Serial.println("+/- = pin ±10%   ?=trợ giúp   Nút BOOT giữ 2s = SOS");
  Serial.println();
}

void handleCommand(char c) {
  switch (c) {
    case 's': state = STATE_SOS; sendEvent(EVENT_SOS, "SOS"); sendStatus(); break;
    case 'b': battery = 15; sendEvent(EVENT_LOW_BATTERY, "Pin yếu"); break;
    case 'e': sendEvent(EVENT_SENSOR_ERROR, "Lỗi cảm biến"); break;
    case 'p':
      state = (state == STATE_PAUSE) ? STATE_RUN : STATE_PAUSE;
      Serial.println(state == STATE_PAUSE ? "Tạm dừng" : "Chạy");
      sendStatus();
      break;
    case 'f': state = STATE_FALL_SUSPECT; sendEvent(EVENT_FALL_SUSPECT, "Nghi té ngã"); sendStatus(); break;
    case 'c': state = STATE_RUN; sendEvent(EVENT_FALL_CANCEL, "Hủy té ngã"); sendStatus(); break;
    case 't': state = STATE_SOS; sendEvent(EVENT_FALL_TIMEOUT, "Té ngã quá hạn hủy"); sendStatus(); break;
    case '+': battery = min(100, battery + 10); sendStatus(); break;
    case '-': battery = max(0, battery - 10); sendStatus(); break;
    case '?': printHelp(); break;
    case '\r': case '\n': case ' ': break;
    default: Serial.printf("Lệnh không rõ: '%c' (gõ ? để xem trợ giúp)\n", c);
  }
}

void setup() {
  Serial.begin(115200);
  pinMode(PIN_BOOT, INPUT_PULLUP);
  pinMode(PIN_LED, OUTPUT);
  digitalWrite(PIN_LED, LOW);

  NimBLEDevice::init(DEVICE_NAME);
  server = NimBLEDevice::createServer();
  NimBLEService* svc = server->createService(SERVICE_UUID);
  ch = svc->createCharacteristic(CHAR_UUID, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  svc->start();

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(SERVICE_UUID);
  adv->setName(DEVICE_NAME);
  adv->start();

  printHelp();
  Serial.println("Đang quảng bá BLE với tên \"" DEVICE_NAME "\". Mở app trên điện thoại để kết nối.");
  sendStatus();
}

void loop() {
  static uint32_t lastStatus = 0;
  static uint32_t bootPressedAt = 0;
  static bool sosFired = false;

  // Phát hiện điện thoại kết nối / ngắt kết nối
  bool connected = server->getConnectedCount() > 0;
  if (connected != wasConnected) {
    wasConnected = connected;
    digitalWrite(PIN_LED, connected ? HIGH : LOW);
    if (connected) {
      Serial.println("Điện thoại đã kết nối.");
      delay(500);          // chờ app bật notify xong
      sendStatus();
    } else {
      Serial.println("Mất kết nối với điện thoại, quảng bá lại...");
      if (!NimBLEDevice::getAdvertising()->isAdvertising()) NimBLEDevice::startAdvertising();
    }
  }

  // Lệnh từ Serial Monitor
  while (Serial.available()) handleCommand((char)Serial.read());

  // Nút BOOT: giữ 2 giây = SOS (chống dội đơn giản bằng thời gian giữ)
  if (digitalRead(PIN_BOOT) == LOW) {
    if (bootPressedAt == 0) bootPressedAt = millis();
    if (!sosFired && millis() - bootPressedAt >= SOS_HOLD_MS) {
      sosFired = true;
      handleCommand('s');
    }
  } else {
    bootPressedAt = 0;
    sosFired = false;
  }

  // Gói trạng thái định kỳ
  if (millis() - lastStatus >= STATUS_PERIOD_MS) {
    lastStatus = millis();
    sendStatusQuiet();   // không in ra để Serial Monitor đỡ rối
  }

  delay(20);
}
