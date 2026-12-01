package vn.hcmute.smartcap

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textfield.TextInputLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var tvConn: TextView
    private lateinit var tvConnDetail: TextView
    private lateinit var statusCircle: View
    private lateinit var ivStatus: ImageView
    private lateinit var tvCapState: TextView
    private lateinit var tvBattery: TextView
    private lateinit var pbBattery: CircularProgressIndicator
    private lateinit var tvEvent: TextView
    private lateinit var tvSos: TextView
    private lateinit var btnService: MaterialButton
    private lateinit var phones: List<EditText>
    private lateinit var phoneFields: List<TextInputLayout>
    private lateinit var etTgToken: EditText
    private lateinit var tilTgToken: TextInputLayout
    private lateinit var btnTgFind: MaterialButton
    private lateinit var tvTgChats: TextView
    private var sosPulse: AnimatorSet? = null

    /** Hành động chờ chạy sau khi người dùng cấp quyền. */
    private var afterPermission: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val missing = missingPermissions()
            if (missing.isEmpty()) {
                afterPermission?.invoke()
            } else {
                showPermissionHelp(missing)
            }
            afterPermission = null
        }

    private val enableBtLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            CapService.start(this)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        Notifs.createChannels(this)

        // targetSdk 35 bật edge-to-edge: chừa chỗ cho thanh trạng thái, thanh điều hướng và bàn phím
        // Phần đầu gradient tràn lên dưới thanh trạng thái.
        val root = findViewById<View>(R.id.root)
        val hero = findViewById<View>(R.id.hero)
        val heroTop = hero.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            hero.setPadding(hero.paddingLeft, heroTop + bars.top, hero.paddingRight, hero.paddingBottom)
            WindowInsetsCompat.CONSUMED
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false   // chữ trắng trên nền gradient
            isAppearanceLightNavigationBars = !night
        }

        tvConn = findViewById(R.id.tvConn)
        tvConnDetail = findViewById(R.id.tvConnDetail)
        statusCircle = findViewById(R.id.statusCircle)
        ivStatus = findViewById(R.id.ivStatus)
        tvCapState = findViewById(R.id.tvCapState)
        tvBattery = findViewById(R.id.tvBattery)
        pbBattery = findViewById(R.id.pbBattery)
        tvEvent = findViewById(R.id.tvEvent)
        tvSos = findViewById(R.id.tvSos)
        btnService = findViewById(R.id.btnService)
        phones = listOf(findViewById(R.id.etPhone1), findViewById(R.id.etPhone2), findViewById(R.id.etPhone3))
        phoneFields = listOf(findViewById(R.id.tilPhone1), findViewById(R.id.tilPhone2), findViewById(R.id.tilPhone3))

        prefs.contactSlots().forEachIndexed { i, number -> phones[i].setText(number) }

        findViewById<Button>(R.id.btnSave).setOnClickListener { saveContacts() }

        etTgToken = findViewById(R.id.etTgToken)
        tilTgToken = findViewById(R.id.tilTgToken)
        btnTgFind = findViewById(R.id.btnTgFind)
        tvTgChats = findViewById(R.id.tvTgChats)
        etTgToken.setText(prefs.tgToken)
        renderTelegram()
        btnTgFind.setOnClickListener { setupTelegram() }
        btnService.setOnClickListener {
            if (AppState.state.value.conn == Conn.STOPPED) withPermissions { startService() }
            else CapService.stop(this)
        }
        findViewById<Button>(R.id.btnRescan).setOnClickListener {
            withPermissions {
                CapService.rescan(this)
                announce("Đang tìm lại mũ")
            }
        }
        findViewById<View>(R.id.btnTestSos).setOnClickListener { confirmTestSos() }
        findViewById<View>(R.id.btnBattery).setOnClickListener { requestIgnoreBatteryOptimization() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppState.state.collect { render(it) }
            }
        }

        // Lần đầu mở app: xin quyền và tự bật dịch vụ.
        if (savedInstanceState == null) withPermissions { startService() }
    }

    override fun onStart() {
        super.onStart()
        startSosPulse()
    }

    override fun onStop() {
        sosPulse?.cancel()
        sosPulse = null
        super.onStop()
    }

    /** Hai vòng sóng đỏ lan ra quanh nút SOS. Tự tắt nếu người dùng tắt hiệu ứng động. */
    private fun startSosPulse() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val rings = listOf(findViewById<View>(R.id.sosRing1), findViewById<View>(R.id.sosRing2))
        val anims = rings.mapIndexed { i, ring ->
            fun prop(name: String, vararg v: Float) = ObjectAnimator.ofFloat(ring, name, *v).apply {
                duration = 2200
                startDelay = i * 1100L
                repeatCount = ValueAnimator.INFINITE
                interpolator = DecelerateInterpolator()
            }
            listOf(prop("scaleX", 1f, 1.4f), prop("scaleY", 1f, 1.4f), prop("alpha", 0.35f, 0f))
        }.flatten()
        sosPulse = AnimatorSet().apply { playTogether(anims); start() }
    }

    private fun render(s: UiState) {
        data class Look(val title: String, val hint: String, val color: Int, val icon: Int)

        val look = when (s.conn) {
            Conn.STOPPED -> Look("Đang tắt", "Bấm Bật kết nối để bắt đầu", R.color.status_off, R.drawable.ic_power)
            Conn.SCANNING -> Look("Đang tìm mũ…", "Hãy bật mũ và để gần điện thoại", R.color.status_busy, R.drawable.ic_search)
            Conn.CONNECTING -> Look("Đang kết nối…", "", R.color.status_busy, R.drawable.ic_bluetooth)
            Conn.CONNECTED -> Look("Đã kết nối", "Mũ đang gửi dữ liệu về điện thoại", R.color.status_ok, R.drawable.ic_bluetooth)
            Conn.DISCONNECTED -> Look("Chưa kết nối", "Mũ vẫn tự cảnh báo vật cản", R.color.status_warn, R.drawable.ic_bluetooth)
        }
        tvConn.text = look.title
        val detail = s.connDetail ?: look.hint
        tvConnDetail.text = detail
        tvConnDetail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
        statusCircle.backgroundTintList = ColorStateList.valueOf(getColor(look.color))
        ivStatus.setImageResource(look.icon)

        val connected = s.conn == Conn.CONNECTED
        tvCapState.text = if (connected) Protocol.stateLabel(s.capState) else "—"

        val battery = s.battery
        tvBattery.text = battery?.let { "$it%" } ?: "—"
        tvBattery.contentDescription = "Pin mũ " + (battery?.let { "$it phần trăm" } ?: "chưa rõ")
        pbBattery.setProgressCompat(battery ?: 0, true)
        pbBattery.setIndicatorColor(
            getColor(
                when {
                    battery == null -> R.color.status_off
                    battery <= 20 -> R.color.sos_red
                    battery <= 40 -> R.color.status_warn
                    else -> R.color.status_ok
                }
            )
        )

        tvEvent.text = "Sự kiện: " + (s.lastEvent ?: "chưa có")
        tvSos.text = buildString {
            append("SOS: ")
            append(s.sosInfo ?: "chưa có")
            s.sosResult.forEach { (number, status) -> append("\n• $number: $status") }
        }

        val off = s.conn == Conn.STOPPED
        btnService.text = if (off) "Bật kết nối" else "Tắt kết nối"
        btnService.contentDescription = if (off) "Bật kết nối với mũ" else "Tắt kết nối với mũ"
    }

    private fun startService() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter != null && !adapter.isEnabled) {
            @SuppressLint("MissingPermission") // đã kiểm tra trong withPermissions
            val req = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            try {
                enableBtLauncher.launch(req)
                return
            } catch (_: Exception) {
            }
        }
        CapService.start(this)
        checkLocationOn()
    }

    /** SOS cần định vị bật để gửi kèm vị trí; nhắc người dùng nếu đang tắt. */
    private fun checkLocationOn() {
        val lm = getSystemService(LocationManager::class.java) ?: return
        if (LocationManagerCompat.isLocationEnabled(lm)) return
        announce("Định vị đang tắt, tin nhắn SOS sẽ không có vị trí")
        AlertDialog.Builder(this)
            .setTitle("Định vị đang tắt")
            .setMessage("Tin nhắn SOS sẽ không kèm được vị trí. Hãy bật Vị trí (GPS) trên điện thoại.")
            .setPositiveButton("Bật định vị") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                } catch (_: Exception) {
                }
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun saveContacts() {
        val slots = phones.map { it.text.toString().replace(" ", "").replace(".", "").replace("-", "") }
        val invalid = slots.withIndex().filter { (_, n) -> n.isNotEmpty() && !PHONE_REGEX.matches(n) }
        phoneFields.forEach { it.error = null }
        if (invalid.isNotEmpty()) {
            val idx = invalid.first().index
            phoneFields[idx].error = "Số điện thoại không hợp lệ"
            phones[idx].requestFocus()
            announce("Số điện thoại thứ ${idx + 1} không hợp lệ")
            return
        }
        prefs.setContacts(slots)
        slots.forEachIndexed { i, n -> phones[i].setText(n) }
        val count = slots.count { it.isNotEmpty() }
        val msg = if (count == 0) "Chưa có số nào. SOS sẽ không gửi được SMS." else "Đã lưu $count số người thân"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        announce(msg)
    }

    // ------------------------------------------------------------- Telegram

    private fun renderTelegram() {
        val chats = prefs.tgChats
        val bot = prefs.tgBot
        tvTgChats.text = when {
            prefs.tgToken.isBlank() -> "Chưa cài. Cách cài:\n" +
                "1. Trên Telegram, nhắn @BotFather lệnh /newbot, đặt tên, rồi chép token vào ô trên.\n" +
                "2. Mỗi người thân mở bot đó và bấm Bắt đầu (Start).\n" +
                "3. Bấm \"Lưu và tìm người nhận\"."
            chats.isEmpty() -> "Chưa có người nhận. Mỗi người thân mở bot" +
                (if (bot.isNotBlank()) " @$bot" else "") +
                " trên Telegram, bấm Bắt đầu (Start), rồi bấm \"Lưu và tìm người nhận\"."
            else -> "Người nhận (${chats.size}):\n" + chats.joinToString("\n") { "• ${it.name}" } +
                (if (bot.isNotBlank()) "\n\nThêm người: họ mở @$bot, bấm Start, rồi bấm nút trên lần nữa." else "")
        }
    }

    private fun setupTelegram() {
        val token = etTgToken.text.toString().trim()
        tilTgToken.error = null
        if (token.isEmpty()) {
            prefs.tgToken = ""
            prefs.tgBot = ""
            renderTelegram()
            announce("Đã tắt gửi SOS qua Telegram")
            return
        }
        if (!TOKEN_REGEX.matches(token)) {
            tilTgToken.error = "Token không đúng dạng (ví dụ 123456789:AA...)"
            announce("Token không đúng dạng")
            return
        }
        btnTgFind.isEnabled = false
        tvTgChats.text = "Đang kết nối Telegram…"
        lifecycleScope.launch {
            try {
                val bot = Telegram.botUsername(token)
                prefs.tgToken = token
                prefs.tgBot = bot
                val old = prefs.tgChats
                val found = Telegram.findChats(token)
                val added = found.filter { f -> old.none { it.id == f.id } }
                prefs.tgChats = old.map { o -> found.firstOrNull { it.id == o.id } ?: o } + added
                added.forEach {
                    try {
                        Telegram.sendMessage(token, it.id,
                            "✅ Đã kết nối với ứng dụng Mũ hỗ trợ. Bạn sẽ nhận tin SOS kèm vị trí tại đây.")
                    } catch (_: Exception) {
                    }
                }
                renderTelegram()
                val msg = when {
                    added.isNotEmpty() -> "Đã thêm ${added.size} người nhận Telegram"
                    prefs.tgChats.isEmpty() -> "Chưa thấy ai bấm Start với bot @$bot"
                    else -> "Không có người nhận mới"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                announce(msg)
            } catch (e: Exception) {
                val err = Telegram.errorText(e)
                renderTelegram()
                tilTgToken.error = "Không kết nối được: $err"
                announce("Không kết nối được Telegram: $err")
            } finally {
                btnTgFind.isEnabled = true
            }
        }
    }

    private fun confirmTestSos() {
        val contacts = prefs.contacts()
        val chats = if (prefs.tgToken.isBlank()) emptyList() else prefs.tgChats
        if (contacts.isEmpty() && chats.isEmpty()) {
            val msg = "Hãy lưu ít nhất một số điện thoại hoặc người nhận Telegram trước."
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            announce(msg)
            return
        }
        val targets = buildList {
            if (contacts.isNotEmpty()) add("SMS tới: ${contacts.joinToString()}")
            if (chats.isNotEmpty()) add("Telegram tới: ${chats.joinToString { it.name }}")
        }
        AlertDialog.Builder(this)
            .setTitle("Gửi thử SOS?")
            .setMessage("Ứng dụng sẽ gửi tin SOS thật (có vị trí hiện tại):\n• ${targets.joinToString("\n• ")}")
            .setPositiveButton("Gửi") { _, _ -> withPermissions { CapService.testSos(this) } }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            val msg = "Ứng dụng đã được phép chạy nền không giới hạn"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            announce(msg)
            return
        }
        try {
            @SuppressLint("BatteryLife")
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            startActivity(i)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // ---------------------------------------------------------------- quyền

    private fun requiredPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Quyền bắt buộc còn thiếu. Thông báo không bắt buộc; vị trí chỉ cần một trong hai. */
    private fun missingPermissions(): List<String> {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }.toMutableList()
        missing.remove(Manifest.permission.POST_NOTIFICATIONS)
        val hasAnyLocation = Manifest.permission.ACCESS_FINE_LOCATION !in missing ||
            Manifest.permission.ACCESS_COARSE_LOCATION !in missing
        if (hasAnyLocation) {
            missing.remove(Manifest.permission.ACCESS_FINE_LOCATION)
            missing.remove(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        return missing
    }

    private fun withPermissions(action: () -> Unit) {
        if (missingPermissions().isEmpty()) {
            action()
            return
        }
        // Xin luôn cả quyền thông báo (không bắt buộc) trong cùng một lần hỏi.
        val notGranted = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        afterPermission = action
        permissionLauncher.launch(notGranted.toTypedArray())
    }

    private fun showPermissionHelp(missing: List<String>) {
        val names = missing.map {
            when (it) {
                Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT -> "Thiết bị ở gần (Bluetooth)"
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION -> "Vị trí"
                Manifest.permission.SEND_SMS -> "Gửi SMS"
                else -> it
            }
        }.distinct()
        AlertDialog.Builder(this)
            .setTitle("Thiếu quyền")
            .setMessage("Ứng dụng cần các quyền sau để kết nối mũ và gửi SOS:\n• ${names.joinToString("\n• ")}\n\nHãy cấp quyền trong Cài đặt.")
            .setPositiveButton("Mở Cài đặt") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun announce(text: String) {
        window.decorView.announceForAccessibility(text)
    }

    companion object {
        private val PHONE_REGEX = Regex("^\\+?[0-9]{9,15}$")
        private val TOKEN_REGEX = Regex("^[0-9]{5,15}:[A-Za-z0-9_-]{30,}$")
    }
}
