# Mũ thông minh hỗ trợ người khiếm thị (SmartCap)

Đồ án gồm 2 phần:

- **Mũ (ESP32):** cảm biến siêu âm cảnh báo vật cản bằng rung/bíp, nút SOS, phát hiện té ngã (MPU6050), đo pin.
- **Ứng dụng Android:** nhận sự kiện từ mũ qua BLE. Khi có SOS, app lấy vị trí GPS rồi gửi **SMS** và **Telegram** (kèm link Google Maps và ghim bản đồ) cho người thân.

Giao thức BLE giữa mũ và app: [BLE_PROTOCOL.md](BLE_PROTOCOL.md).

## Cấu trúc thư mục

| Thư mục | Nội dung |
|---|---|
| `app/` | Ứng dụng Android (Kotlin, Material 3) |
| `firmware/SmartCap/` | Firmware thật cho mũ, sơ đồ nối dây trong [WIRING.md](firmware/SmartCap/WIRING.md) |
| `firmware/SmartCapSim/` | Firmware giả lập, chỉ cần board ESP32, dùng để thử app khi chưa lắp cảm biến |

## Ứng dụng Android

### Yêu cầu

- Android Studio (bản Ladybug 2024.2 trở lên).
- Điện thoại Android 8.0 (API 26) trở lên, có Bluetooth LE, GPS và SIM.
- Nên dùng máy Xiaomi **ROM quốc tế**. ROM Trung Quốc bắt bấm xác nhận mỗi lần gửi SMS.

### Build và cài

1. Android Studio → **File → Open** → chọn thư mục dự án.
2. Chờ Gradle sync xong.
3. Bật *USB debugging* trên điện thoại, cắm cáp, bấm **Run ▶**.

Nên để dự án ở đường dẫn không dấu, ví dụ `D:\SmartCap`.

### Mã nguồn

| File | Vai trò |
|---|---|
| `Protocol.kt` | UUID, mã trạng thái/sự kiện, giải mã gói 3 byte |
| `CapService.kt` | Foreground service: quét, kết nối, autoConnect, nhận notify, gọi SOS |
| `SosSender.kt` | Lấy vị trí GPS chính xác cao (tối đa 20 s), gửi SMS và Telegram, tự thử lại |
| `Telegram.kt` | Gọi Telegram Bot API: kiểm tra bot, tìm người nhận, gửi tin và vị trí |
| `MainActivity.kt` | Màn hình chính: trạng thái, pin, nút SOS, người nhận SMS/Telegram |
| `Prefs.kt` | Lưu số người thân, token bot, người nhận Telegram, địa chỉ MAC của mũ |
| `Notifs.kt` | Kênh thông báo |
| `AppState.kt` | Trạng thái dùng chung giữa service và giao diện |

### Cài Telegram

1. Trên Telegram, nhắn **@BotFather** lệnh `/newbot` để tạo bot và lấy token.
2. Mỗi người thân mở bot và bấm **Start**.
3. Trong app, dán token rồi bấm **Lưu và tìm người nhận**.

Token chỉ lưu trong điện thoại, không có trong mã nguồn.

## Firmware ESP32

- Board: **ESP32 Dev Module** (core esp32 3.x).
- Thư viện: **NimBLE-Arduino** (h2zero) 2.x, cài trong Arduino IDE → Library Manager.
- Nối dây và cách dùng: [firmware/SmartCap/WIRING.md](firmware/SmartCap/WIRING.md).

### Thử app khi chưa có mũ

Nạp `firmware/SmartCapSim` vào board ESP32. Mở Serial Monitor (115200), gõ `s` để gửi SOS, gõ `?` để xem các lệnh khác.

---

Đây chỉ là thiết bị hỗ trợ, không thay thế gậy trắng.
