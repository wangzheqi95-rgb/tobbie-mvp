package tw.neara.core

import kotlin.math.abs
import kotlin.math.hypot

/** 畫面上的一塊範圍（0–1 的比例座標）。 */
data class Box(val l: Double, val t: Double, val r: Double, val b: Double) {
    val w get() = r - l
    val h get() = b - t
}

/**
 * 確認「這副骨架真的是人」（實機回報：椅子、外套常被姿勢辨識湊成一副假骨架）。
 * 只在「確認是不是人」的那幾秒用；確認之後跟蹤中不再要求，免得長輩跌倒時頭被擋住反而漏掉。
 *
 *  第一關 plausible：骨架比例像人（肩在髖上面、肩寬不會比軀幹長很多、看得到鼻子時鼻子在肩膀上面）
 *  第二關 segmentOk：用「多類別人像分割」模型（每個點分成 背景／頭髮／身體皮膚／臉／衣服／其他）
 *           檢查：頭的位置要有頭髮或臉（正面背面都行），身體的位置要有衣服或皮膚。
 * 分割模型是為「自拍距離」訓練的，所以先把骨架附近裁下來再給它看（人看起來就夠大）。
 */
object PersonCheck {
    const val BG = 0; const val HAIR = 1; const val BODY_SKIN = 2; const val FACE_SKIN = 3; const val CLOTHES = 4

    /** 第一關：骨架比例像不像人（人站著或坐著的時候）。 */
    fun plausible(p: Pose, aspect: Double, minVis: Float = 0.6f): Boolean {
        if (p.size < 25 || intArrayOf(11, 12, 23, 24).any { p[it].visibility < minVis }) return false
        val shY = (p[11].y + p[12].y) / 2.0; val hpY = (p[23].y + p[24].y) / 2.0
        val shX = (p[11].x + p[12].x) / 2.0; val hpX = (p[23].x + p[24].x) / 2.0
        val torso = hypot((hpX - shX) * aspect, hpY - shY)
        if (torso < 0.03) return false                                  // 小到看不清楚
        if (shY >= hpY) return false                                    // 肩膀要在髖部上面
        val shoulderW = hypot((p[11].x - p[12].x) * aspect.toDouble(), (p[11].y - p[12].y).toDouble())
        if (shoulderW > torso * 1.5) return false                       // 肩寬不會是軀幹的 1.5 倍以上（側身很窄沒關係）
        val hipW = hypot((p[23].x - p[24].x) * aspect.toDouble(), (p[23].y - p[24].y).toDouble())
        if (hipW > torso * 1.5) return false
        if (p[0].visibility >= minVis && p[0].y >= shY) return false   // 看得到鼻子時，鼻子要在肩膀上面
        return true
    }

    /** 要裁下來給分割模型看的範圍：骨架外框往外多留一點，上面多留一個頭的高度。 */
    fun cropBox(p: Pose, minVis: Float = 0.3f): Box? {
        val pts = p.filter { it.visibility >= minVis }
        if (pts.size < 4) return null
        val torso = torsoLen(p) ?: return null
        var l = pts.minOf { it.x }.toDouble(); var r = pts.maxOf { it.x }.toDouble()
        var t = pts.minOf { it.y }.toDouble(); var b = pts.maxOf { it.y }.toDouble()
        t = minOf(t, headCenterY(p, torso) - torso * 0.35)
        val padX = (r - l) * 0.25 + torso * 0.2; val padY = (b - t) * 0.1
        l -= padX; r += padX; t -= padY; b += padY
        return Box(l.coerceIn(0.0, 1.0), t.coerceIn(0.0, 1.0), r.coerceIn(0.0, 1.0), b.coerceIn(0.0, 1.0)).takeIf { it.w > 0.02 && it.h > 0.02 }
    }

    /**
     * 第二關：分割結果像不像人。
     * @param mask 分割模型輸出的類別（每個點一個數字），大小 mw×mh，對應的是 crop 那塊範圍
     */
    fun segmentOk(mask: ByteArray, mw: Int, mh: Int, p: Pose, crop: Box): Boolean =
        segmentScores(mask, mw, mh, p, crop)?.let { (head, body) -> head >= HEAD_MIN && body >= BODY_MIN } ?: false

    /** （頭的位置是頭髮或臉的比例, 身體的位置是衣服或皮膚的比例），給日誌看為什麼沒通過。 */
    fun segmentScores(mask: ByteArray, mw: Int, mh: Int, p: Pose, crop: Box): Pair<Double, Double>? {
        val torso = torsoLen(p) ?: return null
        val shX = (p[11].x + p[12].x) / 2.0; val hpX = (p[23].x + p[24].x) / 2.0
        val shY = (p[11].y + p[12].y) / 2.0; val hpY = (p[23].y + p[24].y) / 2.0
        // 頭：鼻子／耳朵的位置，看不到就用「肩膀上方約 0.35 個軀幹」
        val hx = headCenterX(p) ?: shX
        val hy = headCenterY(p, torso)
        val half = torso * 0.22
        val head = frac(mask, mw, mh, crop, Box(hx - half, hy - half, hx + half, hy + half), setOf(HAIR, FACE_SKIN))
        // 身體：肩膀到髖部中間那一塊
        val bw = maxOf(abs(p[11].x - p[12].x).toDouble(), torso * 0.3) / 2
        val bx = (shX + hpX) / 2
        val body = frac(mask, mw, mh, crop, Box(bx - bw, shY + (hpY - shY) * 0.15, bx + bw, hpY - (hpY - shY) * 0.1), setOf(CLOTHES, BODY_SKIN))
        return head to body
    }
    const val HEAD_MIN = 0.15 // 頭的位置至少 15% 是頭髮或臉
    const val BODY_MIN = 0.40 // 身體的位置至少 40% 是衣服或皮膚

    /** 範圍 area（畫面座標）裡，屬於 cats 類別的比例。 */
    fun frac(mask: ByteArray, mw: Int, mh: Int, crop: Box, area: Box, cats: Set<Int>): Double {
        fun mx(x: Double) = (((x - crop.l) / crop.w) * mw).toInt().coerceIn(0, mw - 1)
        fun my(y: Double) = (((y - crop.t) / crop.h) * mh).toInt().coerceIn(0, mh - 1)
        val x0 = mx(area.l); val x1 = mx(area.r); val y0 = my(area.t); val y1 = my(area.b)
        var hit = 0; var all = 0
        for (y in y0..y1) for (x in x0..x1) { all++; if (mask[y * mw + x].toInt() in cats) hit++ }
        return if (all == 0) 0.0 else hit.toDouble() / all
    }

    private fun torsoLen(p: Pose): Double? {
        if (p.size < 25) return null
        val shX = (p[11].x + p[12].x) / 2.0; val shY = (p[11].y + p[12].y) / 2.0
        val hpX = (p[23].x + p[24].x) / 2.0; val hpY = (p[23].y + p[24].y) / 2.0
        return hypot(hpX - shX, hpY - shY).takeIf { it > 0.01 }
    }
    private fun headPts(p: Pose) = listOf(0, 7, 8).map { p[it] }.filter { it.visibility >= 0.3f }
    private fun headCenterX(p: Pose) = headPts(p).takeIf { it.isNotEmpty() }?.map { it.x.toDouble() }?.average()
    private fun headCenterY(p: Pose, torso: Double): Double {
        val shY = (p[11].y + p[12].y) / 2.0
        val pts = headPts(p)
        return if (pts.isNotEmpty()) pts.map { it.y.toDouble() }.average() else shY - torso * 0.35
    }
}

/**
 * 分割模型的結果要穩定：最近 3 次裡至少 2 次通過才算「確認是人」；一陣子沒通過就失效。
 */
class PersonVerifier(private val needOf3: Int = 2, private val validMs: Long = 8000) {
    private val recent = ArrayDeque<Pair<Long, Boolean>>()
    fun record(pass: Boolean, now: Long) {
        recent.addLast(now to pass)
        while (recent.size > 3) recent.removeFirst()
    }
    fun verified(now: Long): Boolean {
        val fresh = recent.filter { now - it.first <= validMs }
        return fresh.count { it.second } >= needOf3
    }
    fun reset() = recent.clear()
}

/**
 * 遠處的人用「會動」確認是人：人太小（軀幹 < farTorso）時分割模型看不清楚，
 * 改看 10 秒內骨架有沒有自然的動作——身體中心移動超過半個軀幹長，或手腕、頭移動超過一個軀幹長。
 * 衣服、椅子、海報這類靜止的東西只會小小地抖，不會通過。機器人自己在動（畫面在晃）的那幾幀不算。
 * 缺點：電視畫面裡在動的人也可能通過。
 */
class MotionVerifier(private val windowMs: Long = 10_000, val farTorso: Double = 0.22) {
    private data class S(val t: Long, val cx: Double, val cy: Double, val torso: Double, val pts: List<Pair<Double, Double>?>)
    private val hist = ArrayDeque<S>()
    private var passedAt = 0L

    /** 加一幀（候選人的骨架）。cameraMoving＝底盤在動，這幀不算。 */
    fun add(p: Pose, t: Long, cameraMoving: Boolean) {
        while (hist.isNotEmpty() && t - hist.first().t > windowMs) hist.removeFirst()
        if (cameraMoving) { hist.clear(); return }
        val torso = torsoRatio(p, 0.3f) ?: return
        val cx = (p[11].x + p[12].x + p[23].x + p[24].x) / 4.0
        val cy = (p[11].y + p[12].y + p[23].y + p[24].y) / 4.0
        // 頭（鼻子 0）、手腕（15、16）：看得到才算
        val pts = listOf(0, 15, 16).map { i -> p[i].takeIf { it.visibility >= 0.5f }?.let { it.x.toDouble() to it.y.toDouble() } }
        // 換了一個人（位置跳很遠或大小差很多）：重新累積
        hist.lastOrNull()?.let { last ->
            if (kotlin.math.hypot(cx - last.cx, cy - last.cy) > 3 * last.torso || torso / last.torso !in 0.6..1.6) hist.clear()
        }
        hist.addLast(S(t, cx, cy, torso, pts))
        if (moved()) passedAt = t
    }

    private fun moved(): Boolean {
        if (hist.size < 5) return false
        val torso = hist.map { it.torso }.sorted()[hist.size / 2]
        fun range(xs: List<Double>) = if (xs.isEmpty()) 0.0 else xs.max() - xs.min()
        val body = maxOf(range(hist.map { it.cx }), range(hist.map { it.cy }))
        if (body >= 0.5 * torso) return true
        for (k in 0 until 3) {
            val ps = hist.mapNotNull { it.pts[k] }
            if (ps.size >= 3 && maxOf(range(ps.map { it.first }), range(ps.map { it.second })) >= 1.0 * torso) return true
        }
        return false
    }

    /** 最近 windowMs 內有通過、而且這個人在遠處（近的人交給分割模型）。 */
    fun verified(now: Long, torso: Double?): Boolean = torso != null && torso < farTorso && passedAt > 0 && now - passedAt <= windowMs
    fun reset() { hist.clear(); passedAt = 0 }
}
