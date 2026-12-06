package tw.neara.robot

import org.json.JSONArray
import org.json.JSONObject
import tw.neara.core.Contact
import tw.neara.core.Json
import tw.neara.core.Reminder
import tw.neara.core.ReminderBook

/**
 * 提醒存在機器人手機的設定裡（JSON）。規則（什麼時候提醒、重複、取消）在 core 的 ReminderBook，這裡只負責讀寫。
 */
class ReminderStore(private val prefs: Prefs) {
    fun all(): List<Reminder> = runCatching {
        val a = JSONArray(prefs.remindersJson)
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Reminder(o.getString("id"), o.getString("text"), o.getInt("hour"), o.getInt("minute"),
                o.optString("repeat", "daily"), o.optString("date").takeIf { it.isNotBlank() && it != "null" })
        }
    }.getOrDefault(emptyList())

    private fun save(list: List<Reminder>) { prefs.remindersJson = Json.value(list.map { JsonRaw(it.toJson()) }) }

    fun fired(): Map<String, String> = runCatching {
        val o = JSONObject(prefs.remindersFiredJson); o.keys().asSequence().associateWith { o.getString(it) }
    }.getOrDefault(emptyMap())

    fun markFired(id: String, date: String) {
        val m = fired().toMutableMap(); m[id] = date
        val keep = all().map { it.id }.toSet()
        prefs.remindersFiredJson = Json.value(m.filterKeys { it in keep || it == id })
    }

    /** 從 AI 回傳的動作新增（reminder_add）。 */
    fun addFrom(a: JSONObject): Reminder {
        val r = Reminder("r" + System.currentTimeMillis().toString(36), a.optString("text").take(30), a.optInt("hour"), a.optInt("minute"),
            if (a.optString("repeat") == "once") "once" else "daily", a.optString("date").takeIf { it.isNotBlank() && it != "null" })
        save(ReminderBook.add(all(), r))
        return r
    }

    fun cancel(text: String): Int { val (left, n) = ReminderBook.cancel(all(), text); save(left); return n }
    fun remove(id: String) = save(all().filterNot { it.id == id })
    fun cleanup(now: Long) = save(ReminderBook.cleanup(all(), now, fired()))

    /** 原樣放進 JSON 的字串（Reminder 自己輸出 JSON）。 */
    private class JsonRaw(val s: String) : tw.neara.core.JsonWritable { override fun toJson() = s }

    companion object {
        /** 家人電話（心跳帶來）。 */
        fun contacts(prefs: Prefs): List<Contact> = runCatching {
            val a = JSONArray(prefs.contactsJson)
            List(a.length()) { a.getJSONObject(it).let { o -> Contact(o.optString("name"), o.optString("relation"), o.optString("phone")) } }
        }.getOrDefault(emptyList())
    }
}
