package tw.neara.core

import kotlin.math.abs

/**
 * 跟著長輩移動（底盤會轉、會前進時才用）：
 *  - 人偏離畫面中間 → 轉過去，讓人回到中間（死區內不動，避免一直抖）
 *  - 人看起來太小（離太遠）→ 慢慢往前一小段；有點近就不前進；太近（約 1 公尺內）→ 慢慢往後退一小段
 *  - 人不見了 → 朝最後看到的那一側轉一點找人，每轉一下停 2 秒看清楚，最多轉一圈就停在原地等
 *    （要連續看到人 1 秒以上才算找到、次數才歸零；轉頭時一閃而過的誤判不算，避免一直轉）
 * 只回傳「要做什麼」，真正動底盤由呼叫端做；每個動作之間至少隔 minGapMs，不會連續狂動。
 * 方向用畫面座標（0 左、1 右）；前鏡頭左右相反、底盤左右對調，由呼叫端換算。
 */
data class FollowConfig(
    val deadZone: Double = 0.15,          // 離中間 ±15% 以內不轉
    val hfovDeg: Double = 60.0,           // 鏡頭水平視角（手機前鏡頭大約 60–70°）
    val turnDegPerSec: Double = 90.0,     // 底盤轉速（S6 遙控 90°/秒，要跟 RoborockS6.TURN_DEG_PER_SEC 一樣）
    val minTurnMs: Int = 150, val maxTurnMs: Int = 1500,
    val farTorso: Double = 0.20,          // 軀幹（肩到髖）不到畫面高度 20% → 離超過約 2 公尺，往前（設定頁可調）
    val nearTorso: Double = 0.30,         // 超過 30% → 很近，不再前進
    val approachMs: Int = 2000,           // 每次往前 2 秒（0.15 m/s ≈ 30 公分）
    val backTorso: Double = 0.40,         // 超過 40% → 太近（約 1 公尺內），往後退
    val backMs: Int = 1500,               // 每次後退 1.5 秒（0.1 m/s ≈ 15 公分）
    val backEnabled: Boolean = true,      // 設定頁可關
    val turnGapMs: Long = 1500,           // 轉向：上一個動作之後至少隔 1.5 秒
    val minGapMs: Long = 4000,            // 前進／後退：跟上一次前進／後退至少隔 4 秒
    val lostAfterMs: Long = 3000,         // 人不見 3 秒才開始找
    val searchTurnMs: Int = 800,          // 找人每次轉 0.8 秒（約 72°）
    val maxSearch: Int = 5,               // 最多 5 次（約一圈），轉完就停在原地等
    val searchPauseMs: Long = 2000,       // 每轉一下，停 2 秒看清楚再轉下一下
    val stableSeeMs: Long = 1000,         // 連續看到人 1 秒以上才算「找到了」（找人次數歸零）
)

sealed class FollowMove {
    /** side：'L' 往畫面左邊轉、'R' 往畫面右邊轉。 */
    data class Turn(val side: Char, val ms: Int) : FollowMove()
    data class Forward(val ms: Int) : FollowMove()
    data class Backward(val ms: Int) : FollowMove()
}

class FollowPlanner(var cfg: FollowConfig = FollowConfig()) {
    private var lastMoveAt = 0L      // 任何動作
    private var lastLinearAt = 0L    // 前進或後退
    private var lastSeenAt = 0L
    private var lastSide = 'L'
    private var seeingSince: Long? = null  // 這次連續看到人從什麼時候開始
    /** 找人第幾次（0＝沒在找；看到人就歸零），給辨識紀錄看。 */
    var searches = 0; private set

    /**
     * @param px 人的水平位置（0–1），看不到人傳 null
     * @param torso 軀幹長度佔畫面高度的比例（判斷遠近），看不到傳 null
     * @param lying 人躺著時不靠近（跌倒流程另外處理）
     */
    fun update(px: Double?, torso: Double?, lying: Boolean, now: Long): FollowMove? {
        if (px != null) {
            if (seeingSince == null) seeingSince = now
            if (now - seeingSince!! >= cfg.stableSeeMs) searches = 0 // 穩定看到才算找到
            lastSeenAt = now
            lastSide = if (px < 0.5) 'L' else 'R'
        } else seeingSince = null
        if (now - lastMoveAt < cfg.turnGapMs) return null
        val linearOk = now - lastLinearAt >= cfg.minGapMs
        val move = when {
            px != null && abs(px - 0.5) > cfg.deadZone -> {
                val deg = (px - 0.5) * cfg.hfovDeg
                val ms = (abs(deg) / cfg.turnDegPerSec * 1000).toInt().coerceIn(cfg.minTurnMs, cfg.maxTurnMs)
                FollowMove.Turn(if (px < 0.5) 'L' else 'R', ms)
            }
            linearOk && px != null && torso != null && !lying && torso < cfg.farTorso -> FollowMove.Forward(cfg.approachMs)
            linearOk && cfg.backEnabled && px != null && torso != null && !lying && torso > cfg.backTorso -> FollowMove.Backward(cfg.backMs)
            px == null && lastSeenAt > 0 && now - lastSeenAt >= cfg.lostAfterMs && searches < cfg.maxSearch &&
                (searches == 0 || now - lastMoveAt >= cfg.searchTurnMs + cfg.searchPauseMs) -> {
                searches++; FollowMove.Turn(lastSide, cfg.searchTurnMs)
            }
            else -> null
        }
        if (move != null) {
            lastMoveAt = now
            if (move is FollowMove.Forward || move is FollowMove.Backward) lastLinearAt = now
        }
        return move
    }

    /** 底盤被別的流程用了（跌倒詢問、警報），之後至少再等 minGapMs 才跟。 */
    fun pause(now: Long) { lastMoveAt = now + cfg.minGapMs - cfg.turnGapMs; lastLinearAt = now }
}

/** 軀幹長度（肩膀中點到髖部中點）佔畫面高度的比例；看不到回傳 null。 */
fun torsoRatio(p: Pose, minVis: Float = 0.3f): Double? {
    if (p.size < 25 || intArrayOf(11, 12, 23, 24).any { p[it].visibility < minVis }) return null
    val shY = (p[11].y + p[12].y) / 2.0; val hpY = (p[23].y + p[24].y) / 2.0
    val shX = (p[11].x + p[12].x) / 2.0; val hpX = (p[23].x + p[24].x) / 2.0
    return kotlin.math.hypot(hpX - shX, hpY - shY)
}

/**
 * 要跟的人：肩膀和髖部都看得很清楚（可信度 ≥ minVis）的才算，避免把椅子、衣服、海報當成人；
 * 好幾個人的時候跟最近的（軀幹最大）。都不夠清楚就回傳 null（當作沒看到人）。
 */
fun followTarget(poses: List<Pose>, minVis: Float = 0.6f): Pose? =
    poses.mapNotNull { p -> torsoRatio(p, minVis)?.let { p to it } }.maxByOrNull { it.second }?.first
