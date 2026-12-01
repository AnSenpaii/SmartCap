# Sơ đồ nối dây – SmartCap (ESP32 DevKit V1)

## Linh kiện cần mua

| Linh kiện | Số lượng | Ghi chú |
|---|---|---|
| ESP32 DevKit V1 (WROOM-32) | 1 | Đã có |
| Cảm biến siêu âm **HC-SR04P** (chạy 3,3 V) | 2 | Nếu mua HC-SR04 thường (5 V) thì phải thêm cầu chia áp ở chân ECHO, xem bên dưới |
| Động cơ rung đồng xu 3 V (coin motor) | 1–2 | Dán phía trán, bên trong vành mũ |
| Còi chủ động 3–5 V (active buzzer) | 1 | Loại tự kêu khi cấp điện, không phải loại passive |
| Transistor NPN **2N2222** hoặc **S8050** | 2 | Một cho động cơ, một cho còi |
| Điện trở 1 kΩ | 2 | Nối chân ESP32 vào cực B của transistor |
| Diode **1N4148** hoặc 1N4007 | 1 | Mắc ngược song song với động cơ, chống xung ngược |
| Nút nhấn to (16 mm) | 1 | Nút SOS, gắn chỗ dễ sờ thấy |
| Cảm biến **MPU6050** (GY-521) | 1 | Phát hiện té ngã |
| Pin Li-ion **18650** + đế pin | 1 | Hoặc pin LiPo 1 cell từ 1000 mAh trở lên |
| Mạch sạc **TP4056** (loại có bảo vệ) | 1 | Sạc pin qua cổng USB-C |
| Mạch tăng áp lên 5 V (MT3608 hoặc mạch boost 5 V 1 A) | 1 | Cấp nguồn cho ESP32 qua chân VIN/5V |
| Điện trở 100 kΩ | 2 | Cầu chia áp để đo pin |
| Công tắc gạt | 1 | Bật/tắt nguồn |

## Bảng nối chân

| Linh kiện | Chân linh kiện | Chân ESP32 |
|---|---|---|
| Siêu âm TRƯỚC | VCC / GND | 3V3 / GND |
| | TRIG | **GPIO 5** |
| | ECHO | **GPIO 18** |
| Siêu âm ĐẦU | VCC / GND | 3V3 / GND |
| | TRIG | **GPIO 19** |
| | ECHO | **GPIO 23** |
| Động cơ rung | qua transistor | **GPIO 25** |
| Còi | qua transistor | **GPIO 26** |
| Nút SOS | một chân | **GPIO 27** |
| | chân còn lại | GND |
| MPU6050 | VCC / GND | 3V3 / GND |
| | SDA | **GPIO 21** |
| | SCL | **GPIO 22** |
| Đo pin | điểm giữa cầu chia | **GPIO 34** |
| LED trên board | (có sẵn) | GPIO 2 |

## Mạch transistor cho động cơ rung và còi

Chân ESP32 chỉ chịu được khoảng 12 mA, không đủ để chạy động cơ. Vì vậy phải dùng transistor làm công tắc:

```
GPIO 25 ──[1kΩ]── B (2N2222)
                  E ── GND
                  C ──┬── (−) động cơ ──(+)── 3V3
                      └── diode: cực có vạch nối 3V3, cực kia nối C
```

Còi nối giống hệt nhưng dùng **GPIO 26** và không cần diode. Cực (+) của còi nối **3V3**, hoặc **5V** nếu còi kêu nhỏ.

## Nếu dùng HC-SR04 loại 5 V

- Nối VCC của cảm biến vào **5V/VIN**.
- Chân ECHO ra mức 5 V, sẽ làm hỏng ESP32. Phải qua cầu chia áp như sau:

```
ECHO ──[1kΩ]──┬── GPIO 18
              └──[2kΩ]── GND
```

## Đo pin

```
(+) pin ──[100kΩ]──┬── GPIO 34
                   └──[100kΩ]── GND
```

Firmware nhân đôi điện áp đo được để ra điện áp pin, rồi đổi sang phần trăm.

## Nguồn

```
Pin 18650 ── TP4056 (B+/B−) ── OUT+/OUT− ── công tắc ── boost 5V ── VIN/5V và GND của ESP32
```

## Vị trí lắp trên mũ

- **Siêu âm TRƯỚC**: lắp ở lưỡi trai, chúc xuống khoảng 15–20° để thấy vật cản ngang ngực và bụng.
- **Siêu âm ĐẦU**: lắp ở lưỡi trai, hướng thẳng hoặc hơi ngước lên để thấy cành cây, biển hiệu, mép cửa thấp.
- **Động cơ rung**: dán phía trong vành mũ, sát trán.
- **Nút SOS**: gắn bên hông mũ, dùng nút to có gờ để dễ sờ thấy.
- **MPU6050**: bắt vít chặt vào thân mũ. Nếu để lỏng, mạch sẽ báo té ngã nhầm.

## Cách dùng

| Thao tác | Kết quả |
|---|---|
| Vật cản phía trước | Rung: ≤ 2 m rung chậm, ≤ 1,2 m rung nhanh, ≤ 60 cm rung liên tục |
| Vật cản ngang đầu | Bíp: ≤ 1,1 m bíp ngắt quãng, ≤ 50 cm bíp liên tục |
| Nhấn nhanh nút | Tạm dừng / chạy lại cảnh báo (rung 2 lần = dừng, rung 1 lần dài = chạy) |
| Giữ nút 2 giây | SOS: rung mạnh 1 giây, app gửi SMS + Telegram |
| Té ngã | Rung + bíp liên tục 20 giây. Nhấn nút để hủy, không hủy thì gửi SOS |
| Nhấn nút khi đang SOS | Về chế độ chạy bình thường |
| Mất kết nối điện thoại | Rung 1 lần dài. Cảnh báo vật cản vẫn chạy |
| Nối lại điện thoại | Bíp 2 lần ngắn. Nếu có SOS lúc mất kết nối thì gửi lại ngay |

## Thử từng phần khi mới lắp

1. Nạp firmware, mở Serial Monitor (115200), gõ `d` để in khoảng cách. Đưa tay lại gần từng cảm biến xem số có đổi không.
2. Gõ `s` để thử SOS, `f` để thử té ngã, `p` để thử tạm dừng.
3. Thiếu linh kiện nào thì đặt `USE_... 0` ở đầu file `SmartCap.ino`. Nếu không, mũ sẽ báo "Lỗi cảm biến".
4. Chỉnh ngưỡng khoảng cách và độ mạnh rung ở phần **CẤU HÌNH** đầu file.
