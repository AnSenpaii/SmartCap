package vn.hcmute.smartcap

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class Conn { STOPPED, SCANNING, CONNECTING, CONNECTED, DISCONNECTED }

data class UiState(
    val conn: Conn = Conn.STOPPED,
    val connDetail: String? = null,
    val capState: Int? = null,
    val battery: Int? = null,
    val lastEvent: String? = null,
    /** Kết quả gửi SMS lần SOS gần nhất: số điện thoại -> trạng thái. */
    val sosResult: Map<String, String> = emptyMap(),
    val sosInfo: String? = null,
)

/** Trạng thái dùng chung giữa CapService và MainActivity (cùng tiến trình). */
object AppState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    fun update(f: (UiState) -> UiState) = _state.update(f)
}
