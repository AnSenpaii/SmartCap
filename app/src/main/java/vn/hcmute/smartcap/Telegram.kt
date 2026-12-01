package vn.hcmute.smartcap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException

/**
 * Gửi tin qua Telegram Bot API (HTTPS). Không cần thư viện ngoài.
 * Người thân phải mở bot và bấm Start một lần thì bot mới nhắn được cho họ.
 */
object Telegram {

    data class Chat(val id: Long, val name: String)

    class TgException(message: String) : Exception(message)

    /** Kiểm tra token, trả về username của bot (không có @). */
    suspend fun botUsername(token: String): String {
        val r = call(token, "getMe", emptyMap())
        return r.getJSONObject("result").optString("username")
    }

    /** Lấy những người đã nhắn cho bot (bấm Start) trong 24 giờ gần đây. */
    suspend fun findChats(token: String): List<Chat> {
        val r = call(token, "getUpdates", mapOf("allowed_updates" to "[\"message\"]"))
        val arr = r.getJSONArray("result")
        val chats = LinkedHashMap<Long, Chat>()
        for (i in 0 until arr.length()) {
            val msg = arr.getJSONObject(i).optJSONObject("message") ?: continue
            val chat = msg.optJSONObject("chat") ?: continue
            if (chat.optString("type") != "private") continue
            val id = chat.getLong("id")
            val name = listOf(chat.optString("first_name"), chat.optString("last_name"))
                .filter { it.isNotBlank() }.joinToString(" ")
                .ifBlank { chat.optString("username").ifBlank { id.toString() } }
            chats[id] = Chat(id, name)
        }
        return chats.values.toList()
    }

    suspend fun sendMessage(token: String, chatId: Long, text: String) {
        call(token, "sendMessage", mapOf("chat_id" to chatId.toString(), "text" to text))
    }

    suspend fun sendLocation(token: String, chatId: Long, lat: Double, lng: Double, accuracy: Float?) {
        val params = mutableMapOf(
            "chat_id" to chatId.toString(),
            "latitude" to lat.toString(),
            "longitude" to lng.toString(),
        )
        // Telegram chỉ nhận sai số 0..1500 m
        if (accuracy != null) params["horizontal_accuracy"] = accuracy.coerceIn(0f, 1500f).toString()
        call(token, "sendLocation", params)
    }

    /** Diễn giải lỗi cho người dùng. */
    fun errorText(e: Exception): String = when (e) {
        is UnknownHostException -> "không có mạng"
        is java.net.SocketTimeoutException -> "mạng chậm, hết thời gian chờ"
        is TgException -> e.message ?: "lỗi Telegram"
        is IOException -> "lỗi mạng"
        else -> e.message ?: "lỗi không rõ"
    }

    private suspend fun call(token: String, method: String, params: Map<String, String>): JSONObject =
        withContext(Dispatchers.IO) {
            val body = params.entries.joinToString("&") { (k, v) ->
                URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
            }
            val conn = URL("https://api.telegram.org/bot${token.trim()}/$method").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    throw TgException("phản hồi lạ từ Telegram (HTTP $code)")
                }
                if (!json.optBoolean("ok")) {
                    throw TgException(
                        when (code) {
                            401, 404 -> "token bot không đúng"
                            403 -> "người nhận đã chặn bot hoặc chưa bấm Start"
                            400 -> if (json.optString("description").contains("chat not found")) "người nhận chưa bấm Start với bot"
                            else json.optString("description", "yêu cầu không hợp lệ")
                            429 -> "gửi quá nhanh, Telegram tạm chặn"
                            else -> json.optString("description", "lỗi Telegram $code")
                        }
                    )
                }
                json
            } finally {
                conn.disconnect()
            }
        }
}
