# Giao thức BLE giữa mũ (ESP32) và ứng dụng Android

Firmware và ứng dụng phải dùng đúng các giá trị dưới đây.
Phía ứng dụng, các giá trị này nằm trong `app/src/main/java/vn/hcmute/smartcap/Protocol.kt`.

## Vai trò

- ESP32: thiết bị ngoại vi (peripheral), quảng bá tên **`SmartCap`** và Service UUID bên dưới.
- Android: thiết bị trung tâm (central). Lần đầu ứng dụng quét theo tên/UUID, sau đó lưu địa chỉ MAC và tự kết nối lại bằng `autoConnect`.

## UUID

| Thành phần | UUID |
|---|---|
| Service | `6e400001-5c3a-4f1b-9d2e-a1b2c3d4e5f6` |
| Characteristic (Notify) | `6e400002-5c3a-4f1b-9d2e-a1b2c3d4e5f6` |
| CCCD (chuẩn) | `00002902-0000-1000-8000-00805f9b34fb` |

Dữ liệu chỉ đi **một chiều** từ mũ lên điện thoại qua notify.

## Định dạng gói tin (3 byte)

| Byte | Ý nghĩa |
|---|---|
| 0 | Loại gói: `0x01` = Trạng thái, `0x02` = Sự kiện |
| 1 | Mã trạng thái hoặc mã sự kiện (bảng dưới) |
| 2 | Phần trăm pin, 0–100 |

### Gói Trạng thái (`0x01`), gửi 5–10 giây một lần

| Mã | Trạng thái |
|---|---|
| `0x00` | Chạy |
| `0x01` | Tạm dừng |
| `0x02` | Nghi té ngã (mở rộng) |
| `0x03` | SOS |

### Gói Sự kiện (`0x02`), gửi ngay khi xảy ra

| Mã | Sự kiện | Ứng dụng làm gì |
|---|---|---|
| `0x01` | SOS (giữ nút 2 giây) | Lấy GPS, gửi SMS cho người thân |
| `0x02` | Pin yếu | Hiện thông báo |
| `0x03` | Lỗi cảm biến | Hiện thông báo |
| `0x04` | Nghi té ngã (mở rộng) | Hiện thông báo |
| `0x05` | Hủy té ngã (mở rộng) | Hiện thông báo |
| `0x06` | Té ngã quá hạn hủy (mở rộng) | Như SOS |

Ứng dụng bỏ qua các sự kiện SOS lặp lại trong vòng 60 giây, nên firmware có thể gửi
lại sự kiện SOS vài lần cho chắc mà không làm ứng dụng gửi SMS nhiều lần.

## Ví dụ cho firmware (NimBLE-Arduino)

```cpp
#include <NimBLEDevice.h>

#define SERVICE_UUID "6e400001-5c3a-4f1b-9d2e-a1b2c3d4e5f6"
#define CHAR_UUID    "6e400002-5c3a-4f1b-9d2e-a1b2c3d4e5f6"

NimBLECharacteristic* pChar;

void bleInit() {
  NimBLEDevice::init("SmartCap");
  NimBLEServer* server = NimBLEDevice::createServer();
  NimBLEService* svc = server->createService(SERVICE_UUID);
  pChar = svc->createCharacteristic(CHAR_UUID, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  svc->start();
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(SERVICE_UUID);
  adv->start();
}

void bleSend(uint8_t type, uint8_t code, uint8_t battery) {
  uint8_t pkt[3] = { type, code, battery };
  pChar->setValue(pkt, 3);
  pChar->notify();
}

// bleSend(0x01, 0x00, 87);  // Trạng thái: Chạy, pin 87%
// bleSend(0x02, 0x01, 87);  // Sự kiện: SOS
```

Lưu ý: theo mặc định NimBLE tự quảng bá lại sau khi mất kết nối. Nếu không, gọi
`NimBLEDevice::startAdvertising()` trong callback `onDisconnect`.
