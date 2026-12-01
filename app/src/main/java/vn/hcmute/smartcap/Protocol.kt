package vn.hcmute.smartcap

import java.util.UUID

/** Giao thức BLE với mũ. Phải khớp với firmware, xem BLE_PROTOCOL.md. */
object Protocol {
    const val DEVICE_NAME = "SmartCap"
    val SERVICE_UUID: UUID = UUID.fromString("6e400001-5c3a-4f1b-9d2e-a1b2c3d4e5f6")
    val CHAR_UUID: UUID = UUID.fromString("6e400002-5c3a-4f1b-9d2e-a1b2c3d4e5f6")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val TYPE_STATUS = 0x01
    const val TYPE_EVENT = 0x02

    const val STATE_RUN = 0x00
    const val STATE_PAUSE = 0x01
    const val STATE_FALL_SUSPECT = 0x02
    const val STATE_SOS = 0x03

    const val EVENT_SOS = 0x01
    const val EVENT_LOW_BATTERY = 0x02
    const val EVENT_SENSOR_ERROR = 0x03
    const val EVENT_FALL_SUSPECT = 0x04
    const val EVENT_FALL_CANCEL = 0x05
    const val EVENT_FALL_TIMEOUT = 0x06

    sealed interface Packet
    data class Status(val state: Int, val battery: Int) : Packet
    data class Event(val code: Int, val battery: Int) : Packet

    fun parse(bytes: ByteArray?): Packet? {
        if (bytes == null || bytes.size < 3) return null
        val type = bytes[0].toInt() and 0xFF
        val code = bytes[1].toInt() and 0xFF
        val battery = (bytes[2].toInt() and 0xFF).coerceIn(0, 100)
        return when (type) {
            TYPE_STATUS -> Status(code, battery)
            TYPE_EVENT -> Event(code, battery)
            else -> null
        }
    }

    fun stateLabel(state: Int?): String = when (state) {
        STATE_RUN -> "Đang cảnh báo vật cản"
        STATE_PAUSE -> "Tạm dừng"
        STATE_FALL_SUSPECT -> "Nghi té ngã"
        STATE_SOS -> "SOS"
        null -> "Chưa rõ"
        else -> "Không xác định ($state)"
    }

    fun eventLabel(code: Int): String = when (code) {
        EVENT_SOS -> "SOS"
        EVENT_LOW_BATTERY -> "Pin mũ yếu"
        EVENT_SENSOR_ERROR -> "Lỗi cảm biến"
        EVENT_FALL_SUSPECT -> "Nghi té ngã"
        EVENT_FALL_CANCEL -> "Đã hủy cảnh báo té ngã"
        EVENT_FALL_TIMEOUT -> "Té ngã không được hủy"
        else -> "Sự kiện lạ ($code)"
    }
}
