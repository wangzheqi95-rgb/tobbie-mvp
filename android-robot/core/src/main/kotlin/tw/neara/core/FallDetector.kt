package tw.neara.core

import kotlin.math.abs
import kotlin.math.atan2

/** 一個關節點（座標為 0–1 的畫面比例）。 */
data class Landmark(val x: Float, val y: Float, val visibility: Float = 1f)

/** 一個人的 33 個關節點（MediaPipe Pose 格式）。 */
typealias Pose = List<Landmark>

data class DetectorConfig(
    val uprightDeg: Double = 35.0,     // 軀幹與垂直線夾角 < 35° → 直立（站或坐）
    val lyingDeg: Double = 60.0,       // > 60° → 躺平
    val fastFallSec: Double = 4.0,     // 從直立到躺平要在 4 秒內才算「快速倒下」
    val requireFastFall: Boolean = true,
    val confirmSec: Double = 3.0,      // 躺平持續幾秒才確認
    val minVisibility: Float = 0.6f,   // 肩膀、髖部都要清楚（可信度 60%）才算人（之前 30% 會把椅子、衣服當人）
    val confirmPersonMs: Long = 2000,  // 要先看到這個人站著或坐著穩定 2 秒，才開始判斷跌倒（東西不會「站起來」）
    val forgetPersonMs: Long = 10_000, // 畫面中 10 秒都沒有人 → 要重新確認
    val samePlace: Double = 0.35,      // 倒下或消失的位置要在最後站著的位置附近（畫面寬度 35% 內），避免人走掉後把旁邊的東西當成倒下
    val vanishSec: Double = 3.0,       // 疑似跌倒後人不見：等（找）幾秒還找不到 → 用聲音問（底座會動時由 App 調長，先轉身找）
    val dropRatio: Double = 0.08,      // 1 秒內髖部下降超過畫面 8% → 算往下掉
    val lyingAskSec: Double = 5.0,     // 看到人躺著（沒看到倒下的過程）超過幾秒 → 問
    val pendingLyingSec: Double = 1.0, // 剛疑似跌倒又不見，之後找到人躺著 → 幾秒就問（去掉一兩張誤判）
    val rememberPersonMs: Long = 60_000, // 確認過是人後 60 秒內，找到躺著的骨架算同一個人（跌倒後常常要找一陣子）
)

/** 偵測器每一幀的觀察結果。 */
sealed class Observation {
    object NoPerson : Observation()
    data class Upright(val deg: Double, val persons: Int) : Observation()
    data class Leaning(val deg: Double, val persons: Int) : Observation()
    data class LyingSlow(val deg: Double, val sinceUprightSec: Double?) : Observation()
    /** 看到像人的形狀，但還沒確認是人（沒看過它站著或坐著穩定幾秒），不判斷跌倒。 */
    data class Unconfirmed(val deg: Double) : Observation()
    data class Suspect(val held: Double, val need: Double) : Observation()
    data class VanishWaiting(val gone: Double, val need: Double) : Observation()
    /** 判定跌倒（躺平確認，或往下掉後消失）。px 是長者在畫面中的水平位置（0 左、1 右）。 */
    data class Fall(val px: Double, val reason: FallReason) : Observation()
}

enum class FallReason(val label: String, val byElder: Boolean = false) {
    LYING("偵測到疑似跌倒"),
    LYING_FOUND("看到長者躺著超過幾秒"),
    VANISH("長者往下掉後消失在畫面中"),
    CHAT("聊天中提到緊急狀況", byElder = true),
    RADAR("毫米波雷達偵測到跌倒"),
    BUTTON("長輩按下「我需要幫忙」", byElder = true),
    AMBULANCE("長輩喊「救護車」", byElder = true),
    TEST("（測試）模擬跌倒"),
    /** 展示用：家屬 App 按「模擬跌倒」。照常通知家人（推播、LINE），但機器人不打電話、不通報 119；事件報告標「展示」。 */
    DEMO("偵測到疑似跌倒"),
    ;

    /**
     * 這個事件要不要當成測試（照樣記錄，但不通知家人、不自動撥號）：
     *  - 維護面板的「模擬跌倒」一律是測試
     *  - 暫停底盤時，鏡頭／雷達自動偵測的跌倒是測試；長輩自己求救（按鈕、喊救命、聊天說要幫忙）照常通知
     */
    fun isTest(chassisPaused: Boolean): Boolean = this == TEST || (chassisPaused && !byElder)
}

/**
 * 量一個姿勢的軀幹角度（肩膀中點 → 髖部中點 與垂直線的夾角）。
 * lyingLike：角度看不出來、但其他線索像躺在地上（頭或腳朝鏡頭躺時，畫面上軀幹還是直的）：
 *  - 整個人的外框寬度 > 高度 × 1.2，或
 *  - 頭（鼻子）比髖部高出不到全身外框高度的 25%（站著、坐著時頭都會高出一大段）。
 * 2026-12-23 用公開資料集測過：UR Fall 躺著的畫面認出率 29% → 49%、GMDCSA 跌倒片段 82% → 95%，
 * 日常動作誤認 3 秒以上 2/67 → 3/67。
 */
data class Measure(val deg: Double, val hipX: Double, val hipY: Double, val lyingLike: Boolean = false) {
    /** 跌倒判斷用的角度：像躺著時至少算 LYING_LIKE_DEG（活動統計仍用原本的 deg）。 */
    val fallDeg: Double get() = if (lyingLike) maxOf(deg, LYING_LIKE_DEG) else deg
}

const val LYING_LIKE_DEG = 75.0
const val LYING_BOX_RATIO = 1.2
const val HEAD_ABOVE_HIP_MIN = 0.25

private fun lyingLike(pose: Pose, aspect: Double, hipY: Double): Boolean {
    val vis = pose.filter { it.visibility >= 0.5f }
    if (vis.size < 4) return false
    val bw = (vis.maxOf { it.x } - vis.minOf { it.x }) * aspect
    val bh = (vis.maxOf { it.y } - vis.minOf { it.y }).toDouble()
    if (bh <= 0.0) return false
    if (bw > LYING_BOX_RATIO * bh) return true
    val nose = pose[0]
    return nose.visibility >= 0.5f && hipY - nose.y < HEAD_ABOVE_HIP_MIN * bh
}

fun measure(pose: Pose, aspect: Double, minVis: Float): Measure? {
    if (pose.size < 25) return null
    val idx = intArrayOf(11, 12, 23, 24) // 左右肩、左右髖
    if (idx.any { pose[it].visibility < minVis }) return null
    val shX = (pose[11].x + pose[12].x) / 2.0; val shY = (pose[11].y + pose[12].y) / 2.0
    val hpX = (pose[23].x + pose[24].x) / 2.0; val hpY = (pose[23].y + pose[24].y) / 2.0
    val dx = (shX - hpX) * aspect; val dy = hpY - shY
    return Measure(Math.toDegrees(atan2(abs(dx), abs(dy))), hpX, hpY, lyingLike(pose, aspect, hpY))
}

/**
 * 跌倒偵測（規則式，對應提案 4.3-A）：
 *  規則一（躺平）：快速從直立變躺平，且躺著超過 confirmSec → 跌倒。
 *  規則二（疑似跌倒後不見）：看到往下掉或躺平後人不見（被擋住、掉出畫面）→ 記住「疑似跌倒」，
 *    機器人自己轉動也不會忘；之後找到人躺著 pendingLyingSec 就問、找到人站著就算了、vanishSec 內都找不到 → 用聲音問。
 *  規則三（看到人躺著）：就算沒看到倒下的過程，看到人躺著超過 lyingAskSec 就問（躺太久本身就危險）。
 *  單純走出畫面（沒往下掉、沒躺）不問。
 *  同時看最多兩個人（鏡子倒影也算），取最平躺的那一個判斷。
 * 純邏輯、不碰相機，方便單元測試；時間一律用毫秒，由呼叫端傳入。
 */
class FallDetector(var cfg: DetectorConfig = DetectorConfig()) {
    var lastUprightMs = 0L; private set
    /** 最後一次正常活動（有人直立）的時間，給事件報告用。 */
    var lastWellMs = 0L; private set
    var lastPx = 0.5; private set
    private var lyingSince: Long? = null
    private var fastFall = false
    private var lastSeenMs = 0L
    /** 疑似跌倒（看到往下掉或躺平）的時間；0＝沒有。機器人轉動不會清掉，看到人站好才清。 */
    private var pendingSince = 0L
    private var pendingSeenAgain = false
    private var lastConfirmedMs = 0L
    private var lastSeenPrevMs = 0L
    private var motionUntil = 0L
    /** 長輩剛回答「沒事」：這段時間內「消失」不再觸發詢問（躺平、緊急詞照常）。 */
    var vanishMutedUntil = 0L
    /** 長輩剛回答「沒事」：這段時間內「看到人躺著」不再問（例如躺沙發）；快速倒下、疑似跌倒後找到躺著照常問。 */
    var lyingFoundMutedUntil = 0L

    /**
     * 機器人自己在動（轉向、前進、後退）時呼叫，until＝動作結束再加 2 秒。
     * 這段時間畫面會晃，人也可能因為機器人轉開而離開畫面，所以不算「往下掉」也不算「消失」，
     * 之前記的髖部軌跡清掉，避免動完後拿晃動時的位置比較。
     */
    fun cameraMoving(until: Long) {
        motionUntil = maxOf(motionUntil, until); hipTrail.clear()
    }
    private val hipTrail = ArrayDeque<Pair<Long, Double>>()
    private var uprightStreakFrom: Long? = null
    private var lastUprightFrameMs = 0L
    private var lastUprightPx = 0.5
    /** 呼叫端（App）用分割模型確認過「這真的是人」；純邏輯測試預設 true。 */
    @Volatile var verifiedPerson = true
    /** 已確認畫面裡是真的人（看過站著或坐著穩定 confirmPersonMs）。 */
    var confirmed = false; private set

    fun reset() {
        lastUprightMs = 0; lyingSince = null; fastFall = false
        lastSeenMs = 0; pendingSince = 0; pendingSeenAgain = false; hipTrail.clear()
        uprightStreakFrom = null; lastUprightFrameMs = 0; confirmed = false; lastConfirmedMs = 0
    }

    /** 跟最後站著的位置差不多（畫面座標）。機器人在那之後轉動過，畫面座標就不能比了 → 一律算附近。 */
    private fun near(px: Double) = motionUntil > lastUprightMs || abs(px - lastUprightPx) <= cfg.samePlace

    /**
     * @param armed false 時只更新內部狀態（例如正在詢問或冷卻中），不會回報 Fall。
     */
    fun update(poses: List<Pose>, nowMs: Long, aspect: Double, armed: Boolean): Observation {
        val ms = poses.mapNotNull { measure(it, aspect, cfg.minVisibility) }
        if (confirmed && lastSeenMs > 0 && nowMs - lastSeenMs > cfg.forgetPersonMs) { confirmed = false; uprightStreakFrom = null }
        if (ms.isEmpty()) return noPerson(nowMs, armed)

        val primary = ms.maxByOrNull { it.fallDeg }!!
        val deg = primary.fallDeg
        lastPx = primary.hipX
        lastSeenPrevMs = lastSeenMs
        lastSeenMs = nowMs
        hipTrail.addLast(nowMs to primary.hipY)
        while (hipTrail.isNotEmpty() && nowMs - hipTrail.first().first > 1500) hipTrail.removeFirst()
        val old = hipTrail.firstOrNull { nowMs - it.first >= 800 } ?: hipTrail.first()
        val camMoving = nowMs < motionUntil
        if (camMoving) hipTrail.clear()
        val dropping = !camMoving && primary.hipY - old.second > cfg.dropRatio
        // 還沒確認是人時，直立的骨架還要比例像人（椅子、外套湊出來的假骨架常常比例怪怪的）
        val up = poses.mapNotNull { p -> measure(p, aspect, cfg.minVisibility)?.let { p to it } }
            .filter { (p, m) -> m.fallDeg < cfg.uprightDeg && (confirmed || PersonCheck.plausible(p, aspect, cfg.minVisibility)) }
            .minByOrNull { it.second.fallDeg }?.second
        if (up != null) {
            // 連續看到直立（中間斷不到 0.5 秒）滿 confirmPersonMs，而且分割模型也確認過（verifiedPerson）→ 確認是人
            if (uprightStreakFrom == null || nowMs - lastUprightFrameMs > 500) uprightStreakFrom = nowMs
            lastUprightFrameMs = nowMs
            if (nowMs - uprightStreakFrom!! >= cfg.confirmPersonMs && verifiedPerson) confirmed = true
            if (confirmed) {
                lastUprightMs = nowMs
                lastWellMs = nowMs
                lastUprightPx = up.hipX
                // 疑似跌倒後看到人直立（站著或坐著）超過 1.5 秒：沒事，清掉
                if (deg < cfg.uprightDeg && pendingSince > 0 && nowMs - pendingSince > 1500 && nowMs - uprightStreakFrom!! > 1000) { pendingSince = 0; pendingSeenAgain = false }
            }
            if (deg < cfg.uprightDeg) { lyingSince = null; fastFall = false }
        }
        if (confirmed) lastConfirmedMs = nowMs
        // 疑似跌倒：確認過的人往下掉、或躺平（機器人自己在動時畫面會晃，往下掉不算）
        if (pendingSince > 0 && nowMs - lastSeenPrevMs > 500) pendingSeenAgain = true // 疑似跌倒、不見之後又看到人
        if (confirmed && near(primary.hipX) && ((dropping && !camMoving) || deg > cfg.lyingDeg) && pendingSince == 0L) pendingSince = nowMs

        // 躺著的骨架算不算人：確認過，或剛確認過不久（跌倒後常常要找一陣子才找到）
        val trusted = confirmed || (lastConfirmedMs > 0 && nowMs - lastConfirmedMs <= cfg.rememberPersonMs)
        if (!trusted) {
            lyingSince = null; fastFall = false
            return if (deg < cfg.uprightDeg) Observation.Upright(deg, ms.size) else Observation.Unconfirmed(deg)
        }

        if (lyingSince != null && nowMs - lastSeenPrevMs > 1500) { lyingSince = null; fastFall = false } // 中間不見太久：重新計時
        if (deg > cfg.lyingDeg) {
            if (lyingSince == null) {
                lyingSince = nowMs
                fastFall = lastUprightMs > 0 && (nowMs - lastUprightMs) <= cfg.fastFallSec * 1000 && near(primary.hipX)
            }
            val held = (nowMs - lyingSince!!) / 1000.0
            // 剛疑似跌倒、人不見、找回來時躺著 → 很快就問；快速倒下 → confirmSec；其他（沒看到倒下過程）→ lyingAskSec
            val (need, reason) = when {
                pendingSince > 0 && pendingSeenAgain -> cfg.pendingLyingSec to FallReason.LYING
                fastFall -> cfg.confirmSec to FallReason.LYING
                nowMs < lyingFoundMutedUntil -> return Observation.LyingSlow(deg, if (lastUprightMs > 0) (nowMs - lastUprightMs) / 1000.0 else null)
                else -> cfg.lyingAskSec to FallReason.LYING_FOUND
            }
            if (armed && held >= need) {
                lyingSince = null; fastFall = false; pendingSince = 0; pendingSeenAgain = false
                return Observation.Fall(primary.hipX, reason)
            }
            return Observation.Suspect(held, need)
        }
        if (deg >= cfg.uprightDeg) lyingSince = null
        return if (deg < cfg.uprightDeg) Observation.Upright(deg, ms.size) else Observation.Leaning(deg, ms.size)
    }

    private fun noPerson(nowMs: Long, armed: Boolean): Observation {
        if (nowMs < vanishMutedUntil) pendingSince = 0 // 剛回答沒事：看不到人不再問（看到躺著照常）
        if (pendingSince > 0 && lastSeenMs > 0) {
            val gone = (nowMs - lastSeenMs) / 1000.0
            if (armed && gone >= cfg.vanishSec) {
                lastSeenMs = 0; pendingSince = 0; confirmed = false; uprightStreakFrom = null
                return Observation.Fall(lastPx, FallReason.VANISH)
            }
            return Observation.VanishWaiting(gone, cfg.vanishSec)
        }
        return Observation.NoPerson
    }
}
