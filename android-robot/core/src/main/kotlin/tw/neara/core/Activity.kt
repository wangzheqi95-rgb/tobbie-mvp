package tw.neara.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * 看懂長輩在做什麼（規則式，從骨架判斷，不存影像）：
 *  - 五種狀態：不在畫面、站著、走動、坐著、躺著
 *  - 什麼時候需要主動關心（平常安靜，只有這些情況才開口或通知家人）
 *  - 每小時各狀態幾分鐘（上傳給家屬 App 的「今天的活動」）
 * 時間一律用毫秒、由呼叫端傳入；台灣時間用 UTC+8 換算（台灣沒有日光節約）。純邏輯，方便單元測試。
 */
enum class Activity(val label: String) {
    ABSENT("不在畫面"), STANDING("站著"), WALKING("走動"), SITTING("坐著"), LYING("躺著");
}

/** 需要主動關心的情況。 */
sealed class CareTrigger {
    /** 早上（5–12 點）第一次看到長輩（說一聲早安，一天一次）。 */
    object MorningGreeting : CareTrigger()
    /** 白天坐著或躺著，很久完全沒動（輕聲問一句；問兩次沒回應 → 一般通知家人）。 */
    data class InactiveTooLong(val activity: Activity, val minutes: Int) : CareTrigger()
    /** 半夜起來走動很久（提醒小心腳步）。 */
    data class NightWandering(val minutes: Int) : CareTrigger()
    /** 白天很久都沒看到長輩（不說話，一般通知家人）。 */
    data class NotSeenLong(val hours: Int) : CareTrigger()
}

data class CareConfig(
    val dayStartHour: Int = 8, val dayEndHour: Int = 20,          // 「白天」＝ 8:00–20:00
    val inactiveMs: Long = 2 * 3600_000L,                         // 白天不動 2 小時
    val nightStartHour: Int = 23, val nightEndHour: Int = 6,      // 「半夜」＝ 23:00–6:00
    val nightWanderMs: Long = 15 * 60_000L,                       // 半夜走動 15 分鐘
    val nightResetMs: Long = 5 * 60_000L,                         // 回去坐／躺／離開 5 分鐘才算結束這一段走動
    val notSeenMs: Long = 6 * 3600_000L,                          // 白天 6 小時沒看到
    val morningHour: Int = 5, val morningEndHour: Int = 12,       // 5:00–12:00 第一次看到才說早安（中午後第一次看到就不打擾）
    val moveThreshold: Double = 0.04,                             // 身體中心移動超過畫面 4% 才算「有動」
    val walkWindowMs: Long = 2000, val walkDistance: Double = 0.06, // 2 秒內髖部移動超過 6% → 走動
    val debounceMs: Long = 3000,                                  // 新狀態要持續 3 秒才換，避免一直跳
    val standLegRatio: Double = 0.55,                             // 大腿垂直長度 / 軀幹長度 ≥ 0.55 → 站著
)

/** 一小時的活動摘要（hourStart 是那個小時開始的毫秒時間；minutes 依 Activity 名稱）。 */
data class HourSummary(val hourStart: Long, val minutes: Map<Activity, Int>)

const val TAIPEI_OFFSET_MS = 8 * 3600_000L
fun taipeiHour(t: Long) = (((t + TAIPEI_OFFSET_MS) / 3600_000L) % 24).toInt()
fun taipeiDay(t: Long) = (t + TAIPEI_OFFSET_MS) / 86_400_000L

/** 從一幀骨架判斷「站／坐／躺」（不含走動，走動要看前後幀）；看不到肩膀髖部 → null。 */
fun postureOf(p: Pose, aspect: Double, cfg: CareConfig = CareConfig(), minVis: Float = 0.3f): Activity? {
    val m = measure(p, aspect, minVis) ?: return null
    if (m.deg > 60) return Activity.LYING
    // 大腿的「垂直長度」跟軀幹長度比：站著時大腿往下伸得長；坐著時大腿是水平的（或朝鏡頭），看起來很短
    val shY = (p[11].y + p[12].y) / 2.0; val hpY = (p[23].y + p[24].y) / 2.0
    val torso = abs(hpY - shY)
    val kneesSeen = p.size > 26 && p[25].visibility >= minVis && p[26].visibility >= minVis
    if (!kneesSeen || torso < 0.02) return Activity.SITTING // 看不到膝蓋：在家多半是坐著
    val knY = (p[25].y + p[26].y) / 2.0
    return if ((knY - hpY) / torso >= cfg.standLegRatio) Activity.STANDING else Activity.SITTING
}

class ActivityTracker(var cfg: CareConfig = CareConfig(), startMs: Long) {
    var activity = Activity.ABSENT; private set
    var since = startMs; private set
    var lastSeenMs = startMs; private set
    var lastMoveMs = startMs; private set

    private var candidate: Activity? = null
    private var candidateSince = 0L
    private var ref: Pair<Double, Double>? = null
    private val hipTrail = ArrayDeque<Triple<Long, Double, Double>>()

    private var inactiveFired = false
    private var nightActiveSince: Long? = null
    private var nightQuietSince: Long? = null
    private var nightFired = false
    private var greetedDay = -1L
    private var notSeenFiredDay = -1L

    private var lastT = startMs
    private var hourStart = startMs - startMs % 3600_000L
    private val acc = mutableMapOf<Activity, Long>()
    private val done = mutableListOf<HourSummary>()

    /** 餵一幀（沒看到人就傳 null）。回傳這一幀觸發的關心事件（通常是空的）。 */
    fun update(pose: Pose?, aspect: Double, now: Long): List<CareTrigger> {
        accumulate(now)
        val raw = pose?.let { classify(it, aspect, now) } ?: Activity.ABSENT
        if (raw != Activity.ABSENT) lastSeenMs = now
        settle(raw, now)
        return rules(now)
    }

    /** 拿走已經結束的小時摘要（上傳成功前呼叫端自己保管）。 */
    fun drainHours(): List<HourSummary> = done.toList().also { done.clear() }

    /** 長輩有回應或被關心過之後，重新開始計算「多久沒動」。 */
    fun markAttended(now: Long) { lastMoveMs = now; inactiveFired = false }

    private fun classify(p: Pose, aspect: Double, now: Long): Activity {
        val posture = postureOf(p, aspect, cfg) ?: return Activity.ABSENT
        val hx = (p[23].x + p[24].x) / 2.0; val hy = (p[23].y + p[24].y) / 2.0
        // 有沒有動：身體中心（肩＋髖）離上次參考點超過門檻
        val cx = (p[11].x + p[12].x + p[23].x + p[24].x) / 4.0
        val cy = (p[11].y + p[12].y + p[23].y + p[24].y) / 4.0
        val r = ref
        if (r == null || hypot(cx - r.first, cy - r.second) > cfg.moveThreshold) { ref = cx to cy; lastMoveMs = now; inactiveFired = false }
        // 走動：直立而且 2 秒內髖部移動夠遠
        hipTrail.addLast(Triple(now, hx, hy))
        while (hipTrail.isNotEmpty() && now - hipTrail.first().first > cfg.walkWindowMs) hipTrail.removeFirst()
        val first = hipTrail.first()
        val walking = posture != Activity.LYING && now - first.first >= cfg.walkWindowMs / 2 &&
            hypot(hx - first.second, hy - first.third) > cfg.walkDistance
        return if (walking) Activity.WALKING else posture
    }

    private fun settle(raw: Activity, now: Long) {
        if (raw == activity) { candidate = null; return }
        if (candidate != raw) { candidate = raw; candidateSince = now; return }
        if (now - candidateSince >= cfg.debounceMs) { activity = raw; since = candidateSince; candidate = null }
    }

    private fun isDay(h: Int) = h in cfg.dayStartHour until cfg.dayEndHour
    private fun isNight(h: Int) = if (cfg.nightStartHour > cfg.nightEndHour) h >= cfg.nightStartHour || h < cfg.nightEndHour else h in cfg.nightStartHour until cfg.nightEndHour

    private fun rules(now: Long): List<CareTrigger> {
        val out = mutableListOf<CareTrigger>()
        val h = taipeiHour(now); val day = taipeiDay(now)
        val seen = activity != Activity.ABSENT

        if (seen && activity != Activity.LYING && h >= cfg.morningHour && h < cfg.morningEndHour && greetedDay != day) {
            greetedDay = day; out += CareTrigger.MorningGreeting
        }
        if (seen && (activity == Activity.SITTING || activity == Activity.LYING) && isDay(h) &&
            now - lastMoveMs >= cfg.inactiveMs && !inactiveFired) {
            inactiveFired = true; out += CareTrigger.InactiveTooLong(activity, ((now - lastMoveMs) / 60_000).toInt())
        }
        // 半夜走動：站著或走動累積計時；回去坐、躺或離開超過 5 分鐘才重置
        val up = activity == Activity.STANDING || activity == Activity.WALKING
        if (isNight(h) && up) {
            nightQuietSince = null
            val s = nightActiveSince ?: now.also { nightActiveSince = it }
            if (!nightFired && now - s >= cfg.nightWanderMs) { nightFired = true; out += CareTrigger.NightWandering(((now - s) / 60_000).toInt()) }
        } else if (nightActiveSince != null) {
            val q = nightQuietSince ?: now.also { nightQuietSince = it }
            if (now - q >= cfg.nightResetMs || !isNight(h)) { nightActiveSince = null; nightQuietSince = null; nightFired = false }
        }
        if (!seen && isDay(h) && now - lastSeenMs >= cfg.notSeenMs && notSeenFiredDay != day) {
            notSeenFiredDay = day; out += CareTrigger.NotSeenLong(((now - lastSeenMs) / 3600_000).toInt())
        }
        return out
    }

    private fun accumulate(now: Long) {
        val dt = (now - lastT).coerceIn(0, 2000) // 相機停頓太久的空檔不算
        lastT = now
        val hs = now - now % 3600_000L
        if (hs != hourStart) {
            if (acc.isNotEmpty()) done += HourSummary(hourStart, acc.mapValues { ((it.value + 30_000) / 60_000).toInt() }.filterValues { it > 0 })
            acc.clear(); hourStart = hs
        }
        acc[activity] = (acc[activity] ?: 0L) + dt
    }
}
