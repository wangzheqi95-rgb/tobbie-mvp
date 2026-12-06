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

    /** 從 AI 回傳的動作新增（reminder_add）。手機上先存（沒網路也能用），再排隊傳上雲端。 */
    fun addFrom(a: JSONObject): Reminder {
        val r = Reminder("r" + System.currentTimeMillis().toString(36), a.optString("text").take(30), a.optInt("hour"), a.optInt("minute"),
            if (a.optString("repeat") == "once") "once" else "daily", a.optString("date").takeIf { it.isNotBlank() && it != "null" })
        save(ReminderBook.add(all(), r))
        enqueue(JSONObject().put("op", "add").put("reminder", JSONObject(r.toJson())))
        return r
    }

    fun cancel(text: String): Int {
        val (left, n) = ReminderBook.cancel(all(), text); save(left)
        if (n > 0) enqueue(JSONObject().put("op", "cancel").put("text", text))
        return n
    }
    fun remove(id: String) { save(all().filterNot { it.id == id }); enqueue(JSONObject().put("op", "remove").put("id", id)) }

    // ---- 跟雲端同步（家屬 App 也能新增、刪除）
    private fun pending(): JSONArray = runCatching { JSONArray(prefs.remindersPendingJson) }.getOrDefault(JSONArray())
    private fun enqueue(op: JSONObject) { val p = pending(); p.put(op); prefs.remindersPendingJson = p.toString() }

    /**
     * 每次心跳後呼叫：
     *  1. 雲端還沒有提醒欄位（第一次升級）→ 把手機上原有的提醒傳上去
     *  2. 有還沒傳上去的變動 → 先傳；成功就用雲端回來的整份
     *  3. 沒有待傳的變動 → 直接用雲端那份（家屬在 App 改的就會同步過來）
     * 連不上雲端就什麼都不動，照手機上的提醒。
     */
    suspend fun sync(cloud: Cloud, beat: Cloud.Beat) {
        if (!beat.ok) return
        if (beat.reminders == null && !prefs.remindersMigrated) {
            all().forEach { enqueue(JSONObject().put("op", "add").put("reminder", JSONObject(it.toJson()))) }
            prefs.remindersMigrated = true
        }
        val p = pending()
        if (p.length() > 0) {
            val fresh = cloud.postReminders(p) ?: return
            prefs.remindersPendingJson = "[]"
            prefs.remindersJson = fresh.toString()
        } else if (beat.reminders != null) {
            prefs.remindersMigrated = true
            prefs.remindersJson = beat.reminders.toString()
        }
    }
    /** 清掉過期的一次性提醒（雲端那份也一起刪）。 */
    fun cleanup(now: Long) {
        val before = all()
        val after = ReminderBook.cleanup(before, now, fired())
        if (after.size == before.size) return
        save(after)
        val keep = after.map { it.id }.toSet()
        before.filter { it.id !in keep }.forEach { enqueue(JSONObject().put("op", "remove").put("id", it.id)) }
    }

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
