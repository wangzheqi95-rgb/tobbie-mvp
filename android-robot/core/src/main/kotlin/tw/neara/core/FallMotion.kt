package tw.neara.core

import kotlin.math.abs

/**
 * 從事件前後的骨架推測「怎麼跌的」（給 AI 判斷原因用的線索，也是 AI 連不上時的備案）。
 *
 * 分類參考 Robinovitch 等人（Lancet 2012）分析 227 段長照機構真實跌倒影片的原因：
 * 重心轉移不當 41%、絆倒 21%、撞到 11%、扶東西沒扶穩 11%、軟倒／昏倒 11%、滑倒 3%；另外加「腿沒力慢慢滑坐」。
 * 「撞到」「扶東西沒扶穩」光看骨架分不出來，要靠 AI 看畫面。
 *
 * 骨架座標是畫面比例（0–1，y 往下變大）；deg＝軀幹跟垂直線的夾角（0＝站直、90＝躺平）。
 */
object FallMotion {
    /** 原因類別（key 跟後端、家屬 App 一樣）。 */
    val CATEGORIES = linkedMapOf(
        "weight_shift" to "重心不穩（轉身、起身、彎腰時）",
        "trip" to "絆倒",
        "hit" to "撞到東西",
        "support" to "扶東西沒扶穩",
        "collapse" to "突然軟倒（可能暈倒）",
        "slip" to "滑倒",
        "weak" to "腿沒力，慢慢滑坐",
        "unknown" to "看不出來",
    )
    val BEFORE = linkedMapOf(
        "walking" to "走路", "standing_up" to "起身", "bending" to "彎腰", "turning" to "轉身",
        "standing" to "站著", "unknown" to "看不出來",
    )

    data class Cues(
        val fallStart: Long,       // 最後一次站直的時間
        val fallAt: Long,          // 倒下（軀幹超過 60 度或人往下掉出畫面）的時間
        val before: String,        // BEFORE 的 key
        val pattern: String,       // tilt_first 上身先倒／drop_first 先往下坐（滑倒、軟倒、腿沒力常見）
        val speedMs: Long,         // 從站直到倒下花多久
        val speed: String,         // sudden 突然（<0.7 秒）／normal／slow 慢慢（>2 秒）
        val movedAfter: Boolean?,  // 倒下後 1–15 秒有沒有在動（資料不夠＝null）
        val guess: String,         // 只看骨架的推測類別（CATEGORIES 的 key）
    ) : JsonWritable {
        override fun toJson(): String = Json.value(linkedMapOf(
            "fallStart" to fallStart, "fallAt" to fallAt, "before" to before, "pattern" to pattern,
            "speedMs" to speedMs, "speed" to speed, "movedAfter" to movedAfter, "guess" to guess,
        ))
    }

    private const val STRAIGHT = 15
    private const val UPRIGHT = 35
    private const val DOWN = 60

    private fun hipY(f: PoseFrame): Double? = f.p?.let { if (it.size > 24) (it[23].second + it[24].second) / 2.0 else null }
    private fun hipX(f: PoseFrame): Double? = f.p?.let { if (it.size > 24) (it[23].first + it[24].first) / 2.0 else null }
    private fun shoulderW(f: PoseFrame): Double? = f.p?.let { if (it.size > 12) abs(it[11].first - it[12].first).toDouble() else null }

    /**
     * 找出這次跌倒的過程並整理線索；沒拍到跌倒過程（例如長輩按按鈕求救）回傳 null。
     * frames＝事件前後的骨架（照時間排序，可以有看不到人的幀）。
     */
    fun analyze(frames: List<PoseFrame>): Cues? {
        val seen = frames.filter { it.p != null }
        if (seen.size < 4) return null
        var down = -1; var up = -1
        // 從最後往前找：軀幹從站直（≤35 度）在 3 秒內變成倒下（≥60 度）
        for (i in seen.indices.reversed()) {
            val d = seen[i].deg ?: continue
            if (d < DOWN) continue
            val prev = (i - 1 downTo 0).firstOrNull { seen[it].deg != null } ?: continue
            if ((seen[prev].deg ?: 0) >= DOWN) continue
            // 開始倒的時間：往前找最後一次「站得很直」（≤15 度）；沒有的話放寬到 35 度
            val within = (i - 1 downTo 0).takeWhile { seen[i].t - seen[it].t <= 4000 }
            val u = within.firstOrNull { (seen[it].deg ?: 99) <= STRAIGHT } ?: within.firstOrNull { (seen[it].deg ?: 99) <= UPRIGHT }
            if (u != null) { down = i; up = u; break }
        }
        // 備案：軀幹沒倒很平（例如往下坐倒、往下掉出畫面），看髖部 2 秒內往下掉超過畫面 15%
        if (down < 0) {
            for (i in seen.indices.reversed()) {
                val h = hipY(seen[i]) ?: continue
                val u = (i - 1 downTo 0).lastOrNull { j -> seen[i].t - seen[j].t <= 2000 && (hipY(seen[j])?.let { h - it >= 0.15 } == true) }
                if (u != null) { down = i; up = u; break }
            }
        }
        if (down < 0) return null
        val f0 = seen[up]; val f1 = seen[down]
        val speedMs = (f1.t - f0.t).coerceAtLeast(0)
        val speed = when { speedMs < 700 -> "sudden"; speedMs < 2000 -> "normal"; else -> "slow" }

        // 先往下坐還是上身先倒：軀幹剛過 45 度時，髖部已經掉了全程的六成以上＝先往下坐
        // 倒完的髖部高度：倒下後 1.5 秒內最低的位置（倒下那一刻可能還在往下掉）
        val h0 = hipY(f0)
        val h1 = seen.filter { it.t in f1.t..(f1.t + 1500) }.mapNotNull { hipY(it) }.maxOrNull()
        val pattern = if (h0 == null || h1 == null || h1 - h0 < 0.05) "tilt_first" else {
            val mid = seen.subList(up, down + 1).firstOrNull { (it.deg ?: 0) >= 45 } ?: f1
            val hm = hipY(mid) ?: h1
            if ((hm - h0) / (h1 - h0) > 0.6) "drop_first" else "tilt_first"
        }

        // 倒之前在做什麼（站直前 2.5 秒）
        val win = seen.filter { it.t in (f0.t - 2500)..f0.t }
        val before = run {
            val xs = win.mapNotNull { f -> hipX(f)?.let { f.t to it } }
            val walkSpeed = if (xs.size >= 2 && xs.last().first > xs.first().first)
                abs(xs.last().second - xs.first().second) / ((xs.last().first - xs.first().first) / 1000.0) else 0.0
            val rise = seen.filter { it.t in (f0.t - 3000)..f0.t }.mapNotNull { hipY(it) }
            val widths = win.mapNotNull { shoulderW(it) }.filter { it > 0.01 }
            when {
                walkSpeed > 0.08 -> "walking"
                rise.size >= 2 && rise.first() - rise.minOrNull()!! > 0.08 && rise.first() - rise.last() > 0.08 -> "standing_up"
                win.any { (it.deg ?: 0) in 30..59 } -> "bending"
                widths.size >= 2 && widths.maxOrNull()!! / widths.minOrNull()!! > 1.6 -> "turning"
                win.size >= 2 -> "standing"
                else -> "unknown"
            }
        }

        // 倒下後有沒有在動（1–15 秒）
        val after = frames.filter { it.t in (f1.t + 1000)..(f1.t + 15000) }.mapNotNull { f -> hipX(f)?.let { x -> x to (hipY(f) ?: 0.0) } }
        val movedAfter = if (after.size < 5) null else {
            val rx = after.maxOf { it.first } - after.minOf { it.first }
            val ry = after.maxOf { it.second } - after.minOf { it.second }
            rx > 0.05 || ry > 0.05
        }

        val guess = when {
            speed == "slow" -> "weak"
            speed == "sudden" && pattern == "drop_first" && before != "walking" -> "collapse"
            before == "walking" && pattern == "tilt_first" -> "trip"
            before == "walking" && pattern == "drop_first" -> "slip"
            before in setOf("standing_up", "turning", "bending") -> "weight_shift"
            else -> "unknown"
        }
        return Cues(f0.t, f1.t, before, pattern, speedMs, speed, movedAfter, guess)
    }
}

/**
 * 跌倒前的小張畫面（只在手機記憶體）：每 0.5 秒一張，保留最近 6 秒，沒事件就一直覆蓋，不存檔。
 * 事件發生時挑跌倒前後幾張給 AI 看環境（看完就丟）。
 */
class FrameRing(private val keepMs: Long = 6000, private val gapMs: Long = 500) {
    private val buf = ArrayDeque<Pair<Long, ByteArray>>()
    private var lastT = 0L
    /** 該不該存這一幀（先問再壓縮，省電）。 */
    fun due(t: Long): Boolean = t - lastT >= gapMs
    @Synchronized fun push(t: Long, jpeg: ByteArray) {
        lastT = t
        buf.addLast(t to jpeg)
        while (buf.isNotEmpty() && t - buf.first().first > keepMs) buf.removeFirst()
    }
    @Synchronized fun snapshot(): List<Pair<Long, ByteArray>> = buf.toList()

    companion object {
        /** 挑給 AI 看的畫面：開始倒前 2.5 秒到倒下後 0.5 秒，最多 max 張（平均挑）；沒有跌倒時間就挑最後幾張。 */
        fun pick(frames: List<Pair<Long, ByteArray>>, fallStart: Long?, fallAt: Long?, max: Int = 6): List<Pair<Long, ByteArray>> {
            val win = if (fallStart != null && fallAt != null) frames.filter { it.first in (fallStart - 2500)..(fallAt + 500) } else frames.takeLast(max)
            if (win.size <= max) return win
            return (0 until max).map { win[it * (win.size - 1) / (max - 1)] }
        }
    }
}
