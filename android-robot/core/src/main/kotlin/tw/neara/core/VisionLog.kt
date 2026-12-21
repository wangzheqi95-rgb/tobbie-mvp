package tw.neara.core

/**
 * 辨識紀錄（除錯用，設定頁開關，預設關）：每一幀模型看到什麼、跟隨決定怎麼動，存成手機上的 CSV。
 * 用來找「找人時一直擺頭」的原因：是「確認是人」一下有一下沒有，還是轉過頭。
 * 只存在手機，不上傳；用 scripts/pull-vision-log.sh 抓到 Mac。
 */
data class VisionRow(
    val t: Long,                 // 毫秒時間戳
    val state: String,           // 照護流程狀態（MONITOR、CHAT…）
    val poses: Int,              // 畫面裡幾副骨架
    val bestPx: Double?,         // 最清楚那副骨架的水平位置（0 左、1 右）
    val torso: Double?,          // 軀幹佔畫面高度比例（遠近）
    val deg: Double?,            // 軀幹傾斜角度（0＝直立）
    val visSh: Float?,           // 兩肩可信度較低的那個
    val visHip: Float?,          // 兩髖可信度較低的那個
    val plausible: Boolean?,     // 骨架比例像人
    val segHead: Double?,        // 最近一次分割：頭的位置是頭髮或臉的比例
    val segBody: Double?,        // 最近一次分割：身體的位置是衣服或皮膚的比例
    val segOk: Boolean?,         // 最近一次分割有沒有通過
    val segAgeMs: Long?,         // 最近一次分割距今幾毫秒
    val verified: Boolean,       // 分割「最近 3 次 2 次通過」
    val confirmed: Boolean,      // 跌倒偵測認定「確認是人」
    val target: Boolean,         // 跟隨有沒有目標（確認是人＋看得清楚）
    val activity: String,        // 活動判斷（站、坐、躺…）
    val move: String,            // 跟隨決定：TURN_L／TURN_R／FWD／BACK／空白
    val moveMs: Int?,            // 動作幾毫秒
    val search: Int,             // 找人第幾次（0＝沒在找）
    val moving: Boolean,         // 底盤正在動（前一個動作還沒做完）
    val skipped: String,         // 有決定但沒執行的原因（例如 busy＝底盤還在動）
    val shW: Double? = null,     // 肩寬佔畫面高度比例（遠近）
    val ankY: Double? = null,    // 腳踝在畫面的高度（0 上、1 下；看不到留白）
    val sizeF: Double? = null,   // 跟隨實際用的大小（濾波後）
) {
    fun csv(): String = listOf(
        isoTime(t), state, poses, n(bestPx), n(torso), n(deg, 0), n(visSh), n(visHip), b(plausible),
        n(segHead), n(segBody), b(segOk), segAgeMs ?: "", b(verified), b(confirmed), b(target),
        activity, move, moveMs ?: "", search, b(moving), skipped, n(shW), n(ankY), n(sizeF),
    ).joinToString(",") { esc(it.toString()) }

    companion object {
        const val HEADER = "time,state,poses,px,torso,deg,vis_shoulder,vis_hip,plausible," +
            "seg_head,seg_body,seg_ok,seg_age_ms,verified,confirmed,target,activity,move,move_ms,search,moving,skipped,shoulder_w,ankle_y,size_f"
        private fun n(v: Number?, digits: Int = 3): String = v?.let { "%.${digits}f".format(it.toDouble()) } ?: ""
        private fun b(v: Boolean?): String = when (v) { true -> "1"; false -> "0"; null -> "" }
        private fun esc(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
        /** 台灣時間 2026-12-14 22:05:31.204 */
        fun isoTime(t: Long): String {
            val ms = t + 8 * 3600_000L
            val days = Math.floorDiv(ms, 86_400_000L); val rem = Math.floorMod(ms, 86_400_000L)
            val (y, m, d) = civil(days)
            return "%04d-%02d-%02d %02d:%02d:%02d.%03d".format(y, m, d, rem / 3600_000, rem / 60_000 % 60, rem / 1000 % 60, rem % 1000)
        }
        /** 台灣日期 2026-12-14（檔名用） */
        fun day(t: Long): String = isoTime(t).substring(0, 10)
        private fun civil(z0: Long): Triple<Int, Int, Int> { // 1970-01-01 起算的天數 → 年月日
            val z = z0 + 719468; val era = Math.floorDiv(z, 146097L); val doe = z - era * 146097
            val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100); val mp = (5 * doy + 2) / 153
            val d = (doy - (153 * mp + 2) / 5 + 1).toInt(); val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
            return Triple((yoe + era * 400 + if (m <= 2) 1 else 0).toInt(), m, d)
        }
    }
}

object VisionLogRules {
    const val MIN_GAP_MS = 200L      // 每秒最多 5 筆
    const val SNAP_GAP_MS = 2000L    // 同一種狀態改變，2 秒最多存一張小圖
    const val KEEP_DAYS = 3

    /** 檔名開頭是 vision-YYYY-MM-DD 的，超過 keepDays 天的要刪（今天算第 1 天）。 */
    fun expired(names: List<String>, today: String, keepDays: Int = KEEP_DAYS): List<String> {
        val cut = shiftDay(today, -(keepDays - 1))
        return names.filter { n ->
            val d = Regex("^vision-(\\d{4}-\\d{2}-\\d{2})").find(n)?.groupValues?.get(1) ?: return@filter false
            d < cut
        }
    }
    private fun shiftDay(day: String, delta: Int): String {
        val (y0, m, d) = day.split("-").map { it.toInt() }
        // 年月日 → 1970-01-01 起算的天數（不用 java.time，舊 Android 也能跑）
        val y = if (m <= 2) y0 - 1 else y0
        val era = Math.floorDiv(y, 400); val yoe = y - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val days = era * 146097L + doe - 719468 + delta
        return VisionRow.day(days * 86_400_000L)
    }

    /** 要不要存小圖：確認是人改變、或開始找人（第 1 次找人轉頭）。回傳事件名稱或 null。 */
    fun snapEvent(prevConfirmed: Boolean?, row: VisionRow): String? = when {
        prevConfirmed != null && prevConfirmed != row.confirmed -> if (row.confirmed) "confirmed" else "lost-confirm"
        row.search == 1 && row.move.startsWith("TURN") && !row.target -> "search"
        else -> null
    }
}
