package vn.hcmute.smartcap

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service giữ kết nối BLE với mũ, nhận trạng thái/sự kiện,
 * và kích hoạt luồng SOS. Chạy cả khi màn hình tắt.
 */
@SuppressLint("MissingPermission") // quyền được kiểm tra trong hasBtPermission() trước mọi lệnh BLE
class CapService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: Prefs
    private lateinit var sos: SosSender

    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var stopped = false
    private var everConnected = false
    private var lostConnection = false

    private val retryRunnable = Runnable { connectOrScan() }
    private val scanTimeout = Runnable {
        stopScan()
        setConn(Conn.DISCONNECTED, "Không tìm thấy mũ, sẽ quét lại")
        scheduleRetry(15_000)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        Notifs.createChannels(this)
        sos = SosSender(this, scope).also { it.register() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!ensureForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        stopped = false

        when (intent?.action) {
            ACTION_TEST_SOS -> sos.trigger("gui thu", force = true)
            ACTION_RESCAN -> {
                prefs.deviceAddress = null
                stopScan()
                closeGatt()
                connectOrScan()
            }
            else -> if (gatt == null && !scanning) connectOrScan()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        shutdown()
        sos.unregister()
        scope.cancel()
        super.onDestroy()
    }

    private fun shutdown() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        stopScan()
        closeGatt()
        AppState.update { UiState(conn = Conn.STOPPED, sosResult = it.sosResult, sosInfo = it.sosInfo) }
    }

    /** Trả về false nếu không thể chạy foreground (thiếu quyền). */
    private fun ensureForeground(): Boolean {
        val notif = Notifs.service(this, connText())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(Notifs.ID_SERVICE, notif)
            return true
        }
        val device = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val withLocation = device or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        return try {
            // Loại "location" chỉ được phép khi app đang mở; nếu service bị hệ thống
            // khởi động lại ở chế độ nền thì rơi xuống chỉ dùng "connectedDevice".
            ServiceCompat.startForeground(this, Notifs.ID_SERVICE, notif, if (hasLocationPermission()) withLocation else device)
            true
        } catch (e: Exception) {
            try {
                ServiceCompat.startForeground(this, Notifs.ID_SERVICE, notif, device)
                true
            } catch (e2: Exception) {
                setConn(Conn.STOPPED, "Không chạy được dịch vụ: thiếu quyền Bluetooth")
                false
            }
        }
    }

    // ---------------------------------------------------------------- BLE

    private fun adapter(): BluetoothAdapter? = getSystemService(BluetoothManager::class.java)?.adapter

    private fun connectOrScan() {
        if (stopped) return
        handler.removeCallbacks(retryRunnable)
        if (!hasBtPermission()) {
            setConn(Conn.DISCONNECTED, "Chưa cấp quyền Bluetooth")
            return
        }
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            setConn(Conn.DISCONNECTED, "Bluetooth đang tắt")
            scheduleRetry(5_000)
            return
        }
        val addr = prefs.deviceAddress
        if (addr != null && BluetoothAdapter.checkBluetoothAddress(addr)) {
            connect(adapter.getRemoteDevice(addr), autoConnect = everConnected)
        } else {
            startScan(adapter)
        }
    }

    private fun scheduleRetry(delayMs: Long) {
        if (stopped) return
        handler.removeCallbacks(retryRunnable)
        handler.postDelayed(retryRunnable, delayMs)
    }

    private fun startScan(adapter: BluetoothAdapter) {
        val scanner = adapter.bluetoothLeScanner ?: run {
            scheduleRetry(5_000)
            return
        }
        // Các filter được OR với nhau: khớp UUID dịch vụ hoặc khớp tên.
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE_UUID)).build(),
            ScanFilter.Builder().setDeviceName(Protocol.DEVICE_NAME).build(),
        )
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(filters, settings, scanCallback)
        } catch (e: Exception) {
            setConn(Conn.DISCONNECTED, "Không quét được: ${e.message}")
            scheduleRetry(10_000)
            return
        }
        scanning = true
        setConn(Conn.SCANNING, "Đang tìm mũ \"${Protocol.DEVICE_NAME}\"")
        handler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        if (!scanning) return
        scanning = false
        if (!hasBtPermission()) return
        try {
            adapter()?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post {
                if (!scanning) return@post
                stopScan()
                prefs.deviceAddress = result.device.address
                connect(result.device, autoConnect = false)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                handler.removeCallbacks(scanTimeout)
                setConn(Conn.DISCONNECTED, "Quét lỗi (mã $errorCode)")
                scheduleRetry(10_000)
            }
        }
    }

    /**
     * Lần đầu kết nối trực tiếp (nhanh). Sau khi đã từng kết nối, dùng autoConnect
     * để Android tự nối lại khi mũ bật lên hoặc quay lại vùng phủ sóng.
     */
    private fun connect(device: BluetoothDevice, autoConnect: Boolean) {
        closeGatt()
        setConn(Conn.CONNECTING, if (autoConnect) "Chờ mũ trong vùng phủ sóng" else "Đang kết nối")
        gatt = device.connectGatt(this, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        if (!autoConnect) {
            // Kết nối trực tiếp có thể treo lâu; quá 20 giây thì chuyển sang autoConnect.
            handler.postDelayed(directConnectTimeout, 20_000)
        }
    }

    private val directConnectTimeout = Runnable {
        if (AppState.state.value.conn == Conn.CONNECTING) {
            val addr = gatt?.device?.address ?: prefs.deviceAddress
            closeGatt()
            val adapter = adapter()
            if (addr != null && adapter != null && adapter.isEnabled) {
                everConnected = true
                connect(adapter.getRemoteDevice(addr), autoConnect = true)
            } else {
                scheduleRetry(5_000)
            }
        }
    }

    private fun closeGatt() {
        handler.removeCallbacks(directConnectTimeout)
        val g = gatt ?: return
        gatt = null
        if (!hasBtPermission()) return
        try {
            g.disconnect()
            g.close()
        } catch (_: Exception) {
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post { onConnState(g, status, newState) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { onServices(g, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g != gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    onReady()
                } else {
                    setConn(Conn.CONNECTING, "Không bật được notify (mã $status)")
                    g.disconnect()
                }
            }
        }

        // Android 13+
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            handler.post { onPacket(copy) }
        }

        // Android 12 trở xuống
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val copy = ch.value?.copyOf() ?: return
            handler.post { onPacket(copy) }
        }
    }

    private fun onConnState(g: BluetoothGatt, status: Int, newState: Int) {
        if (g != gatt) {
            // Callback của một kết nối cũ đã bị thay thế
            try { g.close() } catch (_: Exception) {}
            return
        }
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            handler.removeCallbacks(directConnectTimeout)
            everConnected = true
            setConn(Conn.CONNECTING, "Đã kết nối, đang đọc dịch vụ")
            g.discoverServices()
            return
        }
        // Mất kết nối hoặc kết nối lỗi (ví dụ mã 133)
        val wasConnected = AppState.state.value.conn == Conn.CONNECTED
        closeGatt()
        if (wasConnected) {
            lostConnection = true
            Notifs.alert(this, "Mất kết nối với mũ", "Mũ vẫn cảnh báo vật cản. Ứng dụng đang tự kết nối lại.")
        }
        setConn(Conn.DISCONNECTED, "Mất kết nối (mã $status), đang thử lại")
        if (!stopped) scheduleRetry(if (wasConnected) 500 else 3_000)
    }

    private fun onServices(g: BluetoothGatt, status: Int) {
        if (g != gatt) return
        val ch = g.getService(Protocol.SERVICE_UUID)?.getCharacteristic(Protocol.CHAR_UUID)
        if (status != BluetoothGatt.GATT_SUCCESS || ch == null) {
            setConn(Conn.DISCONNECTED, "Thiết bị không có dịch vụ SmartCap")
            g.disconnect()
            return
        }
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(Protocol.CCCD_UUID)
        if (cccd == null) {
            // Một số stack vẫn gửi notify khi không có CCCD
            onReady()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    private fun onReady() {
        setConn(Conn.CONNECTED, null)
        if (lostConnection) {
            lostConnection = false
            Notifs.alert(this, "Đã kết nối lại với mũ", "Kết nối với mũ đã được khôi phục.")
        }
    }

    private fun onPacket(bytes: ByteArray) {
        when (val p = Protocol.parse(bytes)) {
            is Protocol.Status -> {
                AppState.update { it.copy(capState = p.state, battery = p.battery) }
                Notifs.updateService(this, connText())
            }
            is Protocol.Event -> {
                val label = Protocol.eventLabel(p.code)
                AppState.update { it.copy(battery = p.battery, lastEvent = "${time()}: $label") }
                when (p.code) {
                    Protocol.EVENT_SOS -> sos.trigger("bam nut SOS")
                    Protocol.EVENT_FALL_TIMEOUT -> sos.trigger("te nga, khong huy")
                    Protocol.EVENT_LOW_BATTERY -> Notifs.alert(this, label, "Pin mũ còn ${p.battery}%. Hãy sạc sớm.")
                    else -> Notifs.alert(this, label, "Sự kiện từ mũ lúc ${time()}.")
                }
                Notifs.updateService(this, connText())
            }
            null -> Unit // gói không hợp lệ, bỏ qua
        }
    }

    // ---------------------------------------------------------------- tiện ích

    private fun setConn(conn: Conn, detail: String?) {
        AppState.update { it.copy(conn = conn, connDetail = detail) }
        if (conn != Conn.STOPPED && !stopped) Notifs.updateService(this, connText())
    }

    private fun connText(): String {
        val s = AppState.state.value
        return when (s.conn) {
            Conn.CONNECTED -> "Đã kết nối" + (s.battery?.let { " · Pin mũ $it%" } ?: "")
            Conn.SCANNING -> "Đang tìm mũ…"
            Conn.CONNECTING -> "Đang kết nối với mũ…"
            Conn.DISCONNECTED -> "Chưa kết nối với mũ"
            Conn.STOPPED -> "Đang khởi động…"
        }
    }

    private fun hasBtPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(Manifest.permission.BLUETOOTH_CONNECT) && granted(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            granted(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasLocationPermission() =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun time() = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    companion object {
        private const val ACTION_STOP = "vn.hcmute.smartcap.STOP"
        private const val ACTION_RESCAN = "vn.hcmute.smartcap.RESCAN"
        private const val ACTION_TEST_SOS = "vn.hcmute.smartcap.TEST_SOS"
        private const val SCAN_TIMEOUT_MS = 20_000L

        fun start(ctx: Context) = send(ctx, null)
        fun rescan(ctx: Context) = send(ctx, ACTION_RESCAN)
        fun testSos(ctx: Context) = send(ctx, ACTION_TEST_SOS)

        fun stop(ctx: Context) {
            if (AppState.state.value.conn == Conn.STOPPED) return
            ctx.startService(Intent(ctx, CapService::class.java).setAction(ACTION_STOP))
        }

        private fun send(ctx: Context, action: String?) {
            val i = Intent(ctx, CapService::class.java).setAction(action)
            ContextCompat.startForegroundService(ctx, i)
        }
    }
}
