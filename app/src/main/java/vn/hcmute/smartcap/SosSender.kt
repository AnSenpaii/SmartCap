package vn.hcmute.smartcap

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.location.LocationManagerCompat
import android.os.Build
import android.os.SystemClock
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import android.os.Looper
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Luồng SOS: lấy vị trí (tối đa vài giây, quá thì dùng vị trí gần nhất),
 * soạn SMS theo mẫu kèm link Google Maps, gửi cho 1-3 người thân,
 * thử lại 1 lần với số nào gửi thất bại.
 */
class SosSender(private val ctx: Context, private val scope: CoroutineScope) {

    private val fused = LocationServices.getFusedLocationProviderClient(ctx)
    private val requestCode = AtomicInteger(1)
    private val retried = mutableSetOf<String>()
    private var lastSosAt = 0L
    private var sosId = 0

    private val sentReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val id = intent.getIntExtra(EXTRA_SOS_ID, -1)
            if (id != sosId) return // kết quả của lần SOS cũ
            val number = intent.getStringExtra(EXTRA_NUMBER) ?: return
            val text = intent.getStringExtra(EXTRA_TEXT) ?: return
            val attempt = intent.getIntExtra(EXTRA_ATTEMPT, 0)

            if (resultCode == Activity.RESULT_OK) {
                setResult(number, "Đã gửi")
            } else if (attempt == 0) {
                // Tin dài bị chia nhiều phần: chỉ thử lại một lần cho mỗi số.
                if (retried.add(number)) {
                    setResult(number, "Lỗi, đang thử lại…")
                    sendSms(number, text, attempt = 1)
                }
            } else {
                val reason = smsErrorText(resultCode)
                setResult(number, "Gửi thất bại: $reason")
                Notifs.alert(ctx, "Không gửi được SMS SOS", "Không gửi được tới $number: $reason")
            }
        }
    }

    private fun smsErrorText(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_NO_SERVICE -> "không có sóng di động"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "đang bật chế độ máy bay hoặc tắt sóng"
        SmsManager.RESULT_ERROR_NULL_PDU -> "lỗi nội dung tin nhắn"
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "lỗi chung (kiểm tra SIM và tài khoản)"
        else -> "mã lỗi $code"
    }

    /** Trả về lý do không gửi được nếu máy không có SIM sẵn sàng, ngược lại null. */
    private fun simProblem(): String? {
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return "Máy không hỗ trợ SMS"
        return when (tm.simState) {
            TelephonyManager.SIM_STATE_READY -> null
            TelephonyManager.SIM_STATE_ABSENT -> "Máy không có SIM"
            TelephonyManager.SIM_STATE_PIN_REQUIRED,
            TelephonyManager.SIM_STATE_PUK_REQUIRED -> "SIM đang bị khóa PIN"
            else -> "SIM chưa sẵn sàng"
        }
    }

    fun register() {
        ContextCompat.registerReceiver(
            ctx, sentReceiver, IntentFilter(ACTION_SENT), ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun unregister() {
        try {
            ctx.unregisterReceiver(sentReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    /**
     * @param reason lý do, đưa vào nội dung SMS (không dấu để SMS ngắn).
     * @param force bỏ qua chống lặp 60 giây (dùng cho nút Gửi thử).
     */
    fun trigger(reason: String, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && lastSosAt != 0L && now - lastSosAt < DEDUPE_MS) return
        lastSosAt = now

        val prefs = Prefs(ctx)
        val contacts = prefs.contacts()
        val token = prefs.tgToken
        val chats = if (token.isBlank()) emptyList() else prefs.tgChats
        if (contacts.isEmpty() && chats.isEmpty()) {
            AppState.update { it.copy(sosInfo = "${time()}: SOS nhưng chưa có người thân nào", sosResult = emptyMap()) }
            Notifs.alert(ctx, "SOS", "Có SOS nhưng chưa lưu số điện thoại hay Telegram của người thân nào.")
            return
        }

        val id = ++sosId
        retried.clear()
        AppState.update {
            it.copy(
                sosInfo = "${time()}: SOS ($reason), đang lấy vị trí…",
                sosResult = contacts.associateWith { "Đang chờ" } + chats.associate { tgKey(it) to "Đang chờ" },
            )
        }
        Notifs.alert(ctx, "SOS đang gửi", "Đang lấy vị trí và gửi SOS cho người thân.")

        scope.launch {
            val loc = getLocation()
            val text = buildMessage(reason, loc)
            val noLocWhy = when {
                loc != null -> null
                !locationEnabled() -> "định vị trên điện thoại đang tắt"
                else -> "chưa bắt được GPS"
            }
            AppState.update {
                it.copy(sosInfo = "${time()}: SOS ($reason), " + (noLocWhy?.let { w -> "không có vị trí: $w" } ?: "đã có vị trí"))
            }
            if (noLocWhy != null && !locationEnabled()) {
                Notifs.alert(ctx, "SOS gửi không kèm vị trí", "Định vị đang tắt. Hãy bật Vị trí (GPS) trên điện thoại.")
            }
            // Telegram (qua mạng) và SMS (qua sóng di động) chạy song song, kênh nào được thì người thân nhận.
            chats.forEach { chat -> scope.launch { sendTelegram(id, token, chat, reason, loc) } }

            if (contacts.isEmpty()) return@launch
            val sim = simProblem()
            if (sim != null) {
                AppState.update { s -> s.copy(sosResult = s.sosResult + contacts.associateWith { "Không gửi được SMS: $sim" }) }
                if (chats.isEmpty()) Notifs.alert(ctx, "Không gửi được SMS SOS", "$sim. Mũ vẫn kêu còi tại chỗ.")
                return@launch
            }
            contacts.forEach { sendSms(it, text, attempt = 0) }
        }
    }

    private fun tgKey(chat: Telegram.Chat) = "Telegram ${chat.name}"

    /** Gửi SOS qua Telegram; mất mạng thì thử lại trong khoảng 3 phút (mạng có thể có lại). */
    private suspend fun sendTelegram(id: Int, token: String, chat: Telegram.Chat, reason: String, loc: Location?) {
        val key = tgKey(chat)
        val text = buildString {
            append("🆘 SOS! Người đội mũ hỗ trợ khiếm thị cần giúp đỡ ($reason).\n")
            if (loc != null) {
                val lat = String.format(Locale.US, "%.6f", loc.latitude)
                val lng = String.format(Locale.US, "%.6f", loc.longitude)
                append("📍 Vị trí: https://maps.google.com/?q=$lat,$lng\n")
                if (loc.hasAccuracy()) append("Sai số khoảng ${loc.accuracy.toInt()} m, ")
                append("lúc ${SimpleDateFormat("HH:mm dd/MM", Locale.US).format(Date(loc.time))}")
            } else {
                append("Không lấy được vị trí.")
            }
        }
        var lastError = ""
        for ((attempt, wait) in TG_RETRY_DELAYS_MS.withIndex()) {
            if (wait > 0) {
                setResult(key, "Lỗi: $lastError, thử lại lần ${attempt + 1}…")
                delay(wait)
            }
            if (id != sosId) return // đã có SOS mới hơn
            try {
                Telegram.sendMessage(token, chat.id, text)
                if (loc != null) {
                    // Ghim vị trí trên bản đồ; lỗi phần này không quan trọng vì tin đã có link.
                    try {
                        Telegram.sendLocation(token, chat.id, loc.latitude, loc.longitude,
                            if (loc.hasAccuracy()) loc.accuracy else null)
                    } catch (_: Exception) {
                    }
                }
                setResult(key, "Đã gửi")
                return
            } catch (e: Exception) {
                lastError = Telegram.errorText(e)
                // Sai token hoặc người nhận chặn bot thì thử lại cũng vô ích.
                if (e is Telegram.TgException && !lastError.startsWith("gửi quá nhanh")) break
            }
        }
        setResult(key, "Gửi thất bại: $lastError")
        Notifs.alert(ctx, "Không gửi được SOS Telegram", "Tới ${chat.name}: $lastError")
    }

    private fun locationEnabled(): Boolean {
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return false
        return LocationManagerCompat.isLocationEnabled(lm)
    }

    @SuppressLint("MissingPermission")
    private suspend fun getLocation(): Location? {
        val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) return null

        // Nghe GPS liên tục, giữ điểm có sai số nhỏ nhất; đủ tốt thì dừng sớm,
        // hết thời gian thì dùng điểm tốt nhất đã có (GPS cần vài giây để hội tụ).
        val best = AtomicReference<Location?>(null)
        val good = CompletableDeferred<Unit>()
        val cb = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                for (l in result.locations) {
                    val cur = best.get()
                    if (cur == null || !cur.hasAccuracy() || (l.hasAccuracy() && l.accuracy < cur.accuracy)) best.set(l)
                }
                val b = best.get()
                if (b != null && b.hasAccuracy() && b.accuracy <= GOOD_ACCURACY_M) good.complete(Unit)
            }
        }
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(500L)
            .build()
        return try {
            fused.requestLocationUpdates(req, cb, Looper.getMainLooper()).await()
            try {
                withTimeoutOrNull(LOCATION_TIMEOUT_MS) { good.await() }
            } finally {
                fused.removeLocationUpdates(cb)
            }
            best.get() ?: fused.lastLocation.await()
        } catch (e: Exception) {
            try {
                fused.lastLocation.await()
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun buildMessage(reason: String, loc: Location?): String {
        val sb = StringBuilder("SOS! Nguoi deo mu ho tro khiem thi can giup do ($reason). ")
        if (loc != null) {
            val lat = String.format(Locale.US, "%.6f", loc.latitude)
            val lng = String.format(Locale.US, "%.6f", loc.longitude)
            sb.append("Vi tri: https://maps.google.com/?q=$lat,$lng")
            if (loc.hasAccuracy()) sb.append(" (sai so ~${loc.accuracy.toInt()}m")
            else sb.append(" (")
            sb.append(", luc ${SimpleDateFormat("HH:mm dd/MM", Locale.US).format(Date(loc.time))})")
        } else {
            sb.append("Khong lay duoc vi tri.")
        }
        return sb.toString()
    }

    private fun sendSms(number: String, text: String, attempt: Int) {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            setResult(number, "Chưa cấp quyền gửi SMS")
            return
        }
        val sms: SmsManager? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ctx.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
        if (sms == null) {
            setResult(number, "Máy không hỗ trợ SMS")
            return
        }

        val intent = Intent(ACTION_SENT)
            .setPackage(ctx.packageName)
            .putExtra(EXTRA_SOS_ID, sosId)
            .putExtra(EXTRA_NUMBER, number)
            .putExtra(EXTRA_TEXT, text)
            .putExtra(EXTRA_ATTEMPT, attempt)
        val pi = PendingIntent.getBroadcast(
            ctx, requestCode.incrementAndGet(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            val parts = sms.divideMessage(text)
            val sentIntents = ArrayList<PendingIntent>(parts.size).apply { repeat(parts.size) { add(pi) } }
            sms.sendMultipartTextMessage(number, null, parts, sentIntents, null)
        } catch (e: Exception) {
            if (attempt == 0 && retried.add(number)) {
                sendSms(number, text, attempt = 1)
            } else {
                setResult(number, "Gửi thất bại: ${e.message}")
            }
        }
    }

    private fun setResult(number: String, status: String) {
        AppState.update { it.copy(sosResult = it.sosResult + (number to status)) }
    }

    private fun time() = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    companion object {
        private const val ACTION_SENT = "vn.hcmute.smartcap.SMS_SENT"
        private const val EXTRA_SOS_ID = "sos_id"
        private const val EXTRA_NUMBER = "number"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_ATTEMPT = "attempt"
        private const val DEDUPE_MS = 60_000L
        private const val LOCATION_TIMEOUT_MS = 20_000L
        private const val GOOD_ACCURACY_M = 15f
        /** Chờ trước mỗi lần gửi Telegram: gửi ngay, rồi thử lại sau 5 s, 10 s, 20 s, 30 s, 60 s, 60 s. */
        private val TG_RETRY_DELAYS_MS = listOf(0L, 5_000L, 10_000L, 20_000L, 30_000L, 60_000L, 60_000L)
    }
}
