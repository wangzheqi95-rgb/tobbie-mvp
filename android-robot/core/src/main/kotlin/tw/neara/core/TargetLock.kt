package tw.neara.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 衣服顏色（上衣、褲子各一個顏色分布）：用來在很多人裡認出「要跟的那個人」。
 * 每個區塊把像素分成 15 格：彩色的照色相分 12 格（紅、橘、黃…），灰階的照亮度分 3 格（黑、灰、白）。
 */
class ColorSig(val upper: DoubleArray, val lower: DoubleArray?) {
    /** 像不像（0–1）：兩個分布重疊的比例（直方圖交集）；有褲子時上衣、褲子平均。 */
    fun similarity(o: ColorSig): Double {
        val u = overlap(upper, o.upper)
        val l = if (lower != null && o.lower != null) overlap(lower, o.lower) else null
        return if (l == null) u else (u + l) / 2
    }

    /** 跟新看到的慢慢混合（光線慢慢變化時跟得上）。 */
    fun blend(o: ColorSig, k: Double = 0.2) = ColorSig(mix(upper, o.upper, k), if (lower != null && o.lower != null) mix(lower, o.lower, k) else lower ?: o.lower)

    companion object {
        const val BINS = 15
        private fun overlap(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { min(a[it], b[it]) }
        private fun mix(a: DoubleArray, b: DoubleArray, k: Double) = DoubleArray(a.size) { a[it] * (1 - k) + b[it] * k }

        /** 一個區塊的像素（ARGB）→ 顏色分布；像素太少回傳 null。 */
        fun hist(pixels: IntArray): DoubleArray? {
            if (pixels.size < 8) return null
            val h = DoubleArray(BINS)
            for (c in pixels) {
                val r = (c shr 16 and 0xFF) / 255.0; val g = (c shr 8 and 0xFF) / 255.0; val b = (c and 0xFF) / 255.0
                val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                val sat = if (mx == 0.0) 0.0 else (mx - mn) / mx
                val bin = if (sat < 0.25 || mx < 0.2) {
                    12 + when { mx < 0.33 -> 0; mx < 0.7 -> 1; else -> 2 } // 灰階：黑、灰、白
                } else {
                    val d = mx - mn
                    var hue = when (mx) { r -> ((g - b) / d) % 6; g -> (b - r) / d + 2; else -> (r - g) / d + 4 } * 60
                    if (hue < 0) hue += 360
                    (hue / 30).toInt().coerceIn(0, 11)
                }
                h[bin] += 1.0
            }
            val total = pixels.size.toDouble()
            for (i in h.indices) h[i] = h[i] / total
            return h
        }
    }
}

/**
 * 只跟某一個人：人臉在近處認出他時「鎖定」並記下衣服顏色；之後每一幀在所有骨架裡挑衣服最像、位置接得上的那一個。
 * 都不夠像就回傳 null（當作沒看到他，照舊找人）。衣服顏色只在記憶體，App 關掉就沒了。
 */
class TargetLock(private val minSim: Double = 0.55, private val jumpPenalty: Double = 0.3) {
    data class Candidate(val px: Double, val sig: ColorSig?)

    var name: String? = null; private set
    private var sig: ColorSig? = null
    private var lastPx: Double? = null
    private var lastSeenAt = 0L
    val active get() = sig != null

    /** 人臉認出要跟的人：鎖定這個骨架的衣服顏色。 */
    fun lock(who: String, s: ColorSig, px: Double, now: Long) { name = who; sig = s; lastPx = px; lastSeenAt = now }

    /** 挑要跟的人；回傳 candidates 的索引和像不像（沒有就 null）。 */
    fun choose(cands: List<Candidate>, now: Long): Pair<Int, Double>? {
        val s = sig ?: return null
        val recent = now - lastSeenAt < 3000
        var best: Pair<Int, Double>? = null; var bestScore = -1.0
        cands.forEachIndexed { i, c ->
            val cs = c.sig ?: return@forEachIndexed
            val sim = s.similarity(cs)
            if (sim < minSim) return@forEachIndexed
            // 剛剛還看到他：位置跳太遠的扣分（避免跳到另一個穿類似顏色的人）
            val score = sim - if (recent && lastPx != null) jumpPenalty * abs(c.px - lastPx!!) else 0.0
            if (score > bestScore) { bestScore = score; best = i to sim }
        }
        best?.let { (i, _) ->
            lastPx = cands[i].px; lastSeenAt = now
            cands[i].sig?.let { sig = s.blend(it, 0.05) }
        }
        return best
    }

    fun clear() { name = null; sig = null; lastPx = null; lastSeenAt = 0 }
}
