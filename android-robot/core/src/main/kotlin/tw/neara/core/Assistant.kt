package tw.neara.core

/**
 * 第 4 批：聽懂指令的機器人端邏輯（不需要 Android，可以直接測）。
 *  - 提醒：存在機器人手機上，到時間就開口提醒（每天或只有一次）
 *  - 長輩回答「好／不要」：打電話、傳 LINE 之前要確認
 *  - 來電號碼：跟家人的電話比對，認得就說是誰打來，不認得就提醒小心詐騙
 */
data class Reminder(
    val id: String,
    val text: String,
    val hour: Int,
    val minute: Int,
    val repeat: String,          // "daily" 每天；"once" 只有一次
    val date: String? = null,    // 只有一次時的日期 yyyy-MM-dd（台灣時間）
) {
    /** 給 Gemini 看的樣子（後端用）。 */
    fun toJson(): String = Json.value(linkedMapOf<String, Any?>("id" to id, "text" to text, "hour" to hour, "minute" to minute, "repeat" to repeat, "date" to date))
}

object ReminderBook {
    /** 到時間後多久內還會提醒（機器人在忙、剛好在聊天的話，最多晚 30 分鐘）。 */
    const val GRACE_MIN = 30
    const val MAX = 20

    /** 台灣日期 yyyy-MM-dd。 */
    fun taipeiDate(t: Long): String {
        val days = taipeiDay(t)
        // 1970-01-01 起算的天數 → 年月日（公曆）
        val z = days + 719468
        val era = (if (z >= 0) z else z - 146096) / 146097
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        val y = yoe + era * 400 + if (m <= 2) 1 else 0
        return "%04d-%02d-%02d".format(y, m, d)
    }

    private fun minuteOfDay(t: Long) = (((t + TAIPEI_OFFSET_MS) / 60_000L) % 1440).toInt()

    /**
     * 現在要提醒哪些（每則一天最多提醒一次）。
     * @param fired 每則提醒上次提醒的台灣日期（id → yyyy-MM-dd）
     */
    fun due(list: List<Reminder>, now: Long, fired: Map<String, String>): List<Reminder> {
        val today = taipeiDate(now)
        val m = minuteOfDay(now)
        return list.filter { r ->
            val at = r.hour * 60 + r.minute
            fired[r.id] != today && m >= at && m - at <= GRACE_MIN && (r.repeat == "daily" || r.date == null || r.date == today)
        }
    }

    /** 新增：同樣內容、同樣時間的就不重複；最多 20 則（滿了丟掉最舊的）。 */
    fun add(list: List<Reminder>, r: Reminder): List<Reminder> {
        val rest = list.filterNot { it.text == r.text && it.hour == r.hour && it.minute == r.minute && it.repeat == r.repeat && it.date == r.date }
        return (rest + r).takeLast(MAX)
    }

    /** 取消：內容互相包含就算（「吃藥」可以取消「吃血壓藥」）。回傳（剩下的, 刪掉幾則）。 */
    fun cancel(list: List<Reminder>, text: String): Pair<List<Reminder>, Int> {
        val t = text.trim()
        if (t.isEmpty()) return list to 0
        val keep = list.filterNot { it.text.contains(t) || t.contains(it.text) }
        return keep to (list.size - keep.size)
    }

    /** 清掉已經過期的一次性提醒（日期在今天以前，或今天已經提醒過）。 */
    fun cleanup(list: List<Reminder>, now: Long, fired: Map<String, String>): List<Reminder> {
        val today = taipeiDate(now)
        return list.filterNot { it.repeat == "once" && it.date != null && (it.date < today || (it.date == today && fired[it.id] == today)) }
    }

    /** 「早上8點」「下午2點30分」。 */
    fun timeText(hour: Int, minute: Int): String {
        val part = when { hour < 5 -> "凌晨"; hour < 12 -> "早上"; hour < 18 -> "下午"; else -> "晚上" }
        val h = if (hour % 12 == 0) 12 else hour % 12
        return "$part${h}點" + if (minute > 0) "${minute}分" else ""
    }

    fun line(name: String, r: Reminder) = "${name}，${timeText(r.hour, r.minute)}了，記得${r.text}喔。"
    fun describe(r: Reminder) = (if (r.repeat == "daily") "每天" else r.date?.let { "$it " } ?: "") + timeText(r.hour, r.minute) + " " + r.text
}

/** 長輩回答「要不要」。 */
enum class YesNo { YES, NO, UNKNOWN }

object Confirm {
    private val NO = listOf("不要", "不用", "不對", "算了", "不行", "不是", "不接", "先不要", "取消", "等一下", "不打", "不傳",
        "免", "毋")  // 台語：免（不用）、毋（不）
    private val YES = listOf("好", "要", "對", "可以", "嗯", "是", "打", "傳", "接", "沒錯", "OK", "ok",
        "恩", "嘿", "欸", "好啦", "對啦", "著")  // 「嗯／恩」和台語「嘿、著」都當作要

    fun parse(text: String?): YesNo {
        if (text.isNullOrBlank()) return YesNo.UNKNOWN
        if (NO.any { text.contains(it) }) return YesNo.NO
        if (YES.any { text.contains(it) }) return YesNo.YES
        return YesNo.UNKNOWN
    }
}

/** 一位家人（後端心跳帶來；辨認來電用）。 */
data class Contact(val name: String, val relation: String, val phone: String)

object Phones {
    /** 只留數字；+886 9xx 換成 09xx。 */
    fun digits(p: String?): String {
        val d = (p ?: "").filter { it.isDigit() }
        return if (d.startsWith("886") && d.length >= 11) "0" + d.substring(3) else d
    }

    /** 同一支電話：去掉格式後一樣，或末 9 碼一樣（市話、手機都夠分辨）。 */
    fun same(a: String?, b: String?): Boolean {
        val x = digits(a); val y = digits(b)
        if (x.length < 6 || y.length < 6) return false
        return x == y || (x.length >= 9 && y.length >= 9 && x.takeLast(9) == y.takeLast(9))
    }

    fun who(number: String?, contacts: List<Contact>): Contact? = contacts.firstOrNull { same(it.phone, number) }

    /** 來電時說的話：認得的家人說是誰；不認得的提醒小心詐騙；看不到號碼的也提醒。 */
    fun ringLine(name: String, caller: Contact?, number: String?): String = when {
        caller != null -> "${name}，${caller.name}打電話來了，要接嗎？"
        digits(number).isEmpty() -> "${name}，有電話打來，看不到號碼，要小心詐騙喔。要接嗎？"
        else -> "${name}，有不認識的號碼打來，要小心詐騙喔。要接嗎？"
    }
}
