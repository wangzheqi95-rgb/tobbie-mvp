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
    val searchTurnMs: Int = 500,          // 找人每次轉 0.5 秒（約 45°）：轉小一點比較不會轉過頭
    val maxSearch: Int = 8,               // 最多 8 次（約一圈），轉完就停在原地等
    val searchPauseMs: Long = 1200,       // 每轉一下，停 1.2 秒看清楚再轉下一下
    val candidateWaitMs: Long = 6000,     // 看到像人的骨架（還沒確認）就先停下等確認，最多 6 秒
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
    private var candidateSince: Long? = null // 看到像人的骨架（還沒確認是人）從什麼時候開始
    /** 現在是不是因為看到像人的骨架而停下來等確認（給辨識紀錄看）。 */
    var waitingCandidate = false; private set

    /**
     * @param px 人的水平位置（0–1），看不到人傳 null
     * @param torso 軀幹長度佔畫面高度的比例（判斷遠近），看不到傳 null
     * @param lying 人躺著時不靠近（跌倒流程另外處理）
     * @param candidate 畫面裡有像人的骨架、但還沒確認是人：找人時先停下來等確認（最多 candidateWaitMs），不繼續轉
     */
    fun update(px: Double?, torso: Double?, lying: Boolean, now: Long, candidate: Boolean = false): FollowMove? {
        if (px == null && candidate) { if (candidateSince == null) candidateSince = now } else candidateSince = null
        waitingCandidate = candidateSince?.let { now - it < cfg.candidateWaitMs } == true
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
            px == null && !waitingCandidate && lastSeenAt > 0 && now - lastSeenAt >= cfg.lostAfterMs && searches < cfg.maxSearch &&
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

/**
 * 邊轉邊看（閉環控制）：看得到人時每 0.4 秒用最新的位置決定這一小段要怎麼動。
 *  - 轉向：偏離中間超過 startZone（15%）才開始轉；轉的時候偏越多轉越快，進到 stopZone（8%）以內就停
 *  - 距離：人轉正了（偏離不到 15%）才前進或後退；太遠（軀幹 < far）往前，到 farStop 停；太近（> back）往後，到 backStop 停
 *  - 看不到人、人躺著：馬上停（躺著時不靠近，交給跌倒流程）
 * rot：每秒幾度，正＝往人在畫面左邊的方向轉、負＝往右；velocity：公尺／秒，正＝前進。
 */
data class Drive(val rot: Double, val velocity: Double) {
    val still get() = rot == 0.0 && velocity == 0.0
    companion object { val STOP = Drive(0.0, 0.0) }
}

data class ServoConfig(
    val startZone: Double = 0.15,
    val stopZone: Double = 0.08,
    val degPerUnit: Double = 250.0,   // 偏離 0.1（畫面寬度 10%）→ 每秒轉 25 度
    val minRot: Double = 20.0, val maxRot: Double = 90.0,
    val far: Double = 0.20, val farStop: Double = 0.28,
    val back: Double = 0.40, val backStop: Double = 0.35,
    val backEnabled: Boolean = true,
    val forwardV: Double = 0.12, val backV: Double = 0.08,
)

class FollowServo(var cfg: ServoConfig = ServoConfig()) {
    private var turning = false
    private var linear = 0 // 1 前進中、-1 後退中、0 沒有

    /** px：人的水平位置（0–1，null＝看不到）；torso：軀幹佔畫面高度比例。回傳這一小段要怎麼動（STOP＝停）。 */
    fun update(px: Double?, torso: Double?, lying: Boolean): Drive {
        if (px == null) { turning = false; linear = 0; return Drive.STOP }
        val e = px - 0.5
        val off = abs(e)
        turning = if (turning) off > cfg.stopZone else off > cfg.startZone
        val rot = if (!turning) 0.0 else {
            val speed = (off * cfg.degPerUnit).coerceIn(cfg.minRot, cfg.maxRot)
            if (e < 0) speed else -speed // 人在畫面左邊 → 往左轉（正）
        }
        // 距離：沒轉正、躺著、看不到軀幹就不前後動
        linear = when {
            lying || torso == null || off > cfg.startZone -> 0
            linear == 1 -> if (torso < cfg.farStop) 1 else 0
            linear == -1 -> if (cfg.backEnabled && torso > cfg.backStop) -1 else 0
            torso < cfg.far -> 1
            cfg.backEnabled && torso > cfg.back -> -1
            else -> 0
        }
        val v = when (linear) { 1 -> cfg.forwardV; -1 -> -cfg.backV; else -> 0.0 }
        return Drive(rot, v)
    }

    fun reset() { turning = false; linear = 0 }
}
