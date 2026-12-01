package vn.hcmute.smartcap

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("smartcap", Context.MODE_PRIVATE)

    /** Tối đa 3 số; trả về cả ô trống để giữ đúng vị trí trên giao diện. */
    fun contactSlots(): List<String> = (0 until MAX_CONTACTS).map { sp.getString("contact$it", "") ?: "" }

    fun contacts(): List<String> = contactSlots().filter { it.isNotBlank() }

    fun setContacts(slots: List<String>) {
        val editor = sp.edit()
        for (i in 0 until MAX_CONTACTS) editor.putString("contact$i", slots.getOrNull(i)?.trim() ?: "")
        editor.apply()
    }

    /** Địa chỉ MAC của mũ đã ghép, để tự kết nối lại mà không cần quét. */
    var deviceAddress: String?
        get() = sp.getString("device", null)
        set(value) = sp.edit().putString("device", value).apply()

    /** Token của bot Telegram do BotFather cấp. Đổi token thì xóa danh sách người nhận cũ. */
    var tgToken: String
        get() = sp.getString("tg_token", "") ?: ""
        set(value) {
            if (value != tgToken) sp.edit().putString("tg_token", value).remove("tg_chats").apply()
        }

    /** Username của bot (không có @), để hướng dẫn người thân tìm bot. */
    var tgBot: String
        get() = sp.getString("tg_bot", "") ?: ""
        set(value) = sp.edit().putString("tg_bot", value).apply()

    /** Người thân nhận SOS qua Telegram. */
    var tgChats: List<Telegram.Chat>
        get() {
            val arr = try {
                JSONArray(sp.getString("tg_chats", "[]"))
            } catch (_: Exception) {
                JSONArray()
            }
            return (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Telegram.Chat(o.getLong("id"), o.optString("name"))
            }
        }
        set(value) {
            val arr = JSONArray()
            value.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
            sp.edit().putString("tg_chats", arr.toString()).apply()
        }

    companion object {
        const val MAX_CONTACTS = 3
    }
}
