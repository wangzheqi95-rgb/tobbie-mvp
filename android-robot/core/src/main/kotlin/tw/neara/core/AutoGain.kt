package tw.neara.core

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 遠距離收音：自動增益（AGC）。每一小段聲音（約 0.1 秒）量音量，小聲就放大、大聲就不放大，再交給喚醒詞辨識。
 *  - 最多放大 maxGain 倍；放大後的峰值不超過 peakLimit（不爆音）
 *  - 變大聲時馬上降（避免突然的大聲被放大），變小聲時慢慢升（避免背景雜音被拉得忽大忽小）
 *  - 幾乎沒聲音（低於 noiseFloor）時維持原本倍數，不為了安靜一直把雜音拉高
 */
class AutoGain(
    val targetRms: Double = 3000.0,   // 放大後的目標音量（約 -21 dBFS，一般說話的大小）
    val maxGain: Double = 8.0,        // 最多 8 倍（約 18 dB）
    val noiseFloor: Double = 60.0,    // 低於這個當作沒聲音
    val peakLimit: Int = 30000,
) {
    var gain = 1.0; private set

    data class Stat(val rawDb: Double, val gain: Double, val outDb: Double)

    /** 就地放大 buf 前 n 個樣本，回傳這一段的原始音量、用的倍數、放大後音量。enabled=false 時只量不放大。 */
    fun process(buf: ShortArray, n: Int, enabled: Boolean = true): Stat {
        if (n <= 0) return Stat(dbfs(0.0), gain, dbfs(0.0))
        var sum = 0.0; var peak = 0
        for (i in 0 until n) { val v = buf[i].toInt(); sum += v.toDouble() * v; peak = max(peak, abs(v)) }
        val rms = sqrt(sum / n)
        if (!enabled) return Stat(dbfs(rms), 1.0, dbfs(rms))
        val want = if (rms < noiseFloor) gain else (targetRms / rms).coerceIn(1.0, maxGain)
        gain = if (want < gain) gain * 0.3 + want * 0.7 else gain + (want - gain) * 0.15
        val use = if (peak == 0) gain else min(gain, peakLimit.toDouble() / peak).coerceAtLeast(1.0)
        if (use > 1.0001) for (i in 0 until n) buf[i] = (buf[i] * use).toInt().coerceIn(-32768, 32767).toShort()
        return Stat(dbfs(rms), use, dbfs(rms * use))
    }

    companion object {
        /** 音量換成 dBFS（0＝最大聲，-90＝幾乎沒聲音）。 */
        fun dbfs(rms: Double): Double = if (rms < 1.0) -90.0 else 20 * log10(rms / 32768.0)
    }
}

/** 喚醒詞收音紀錄（跟辨識紀錄同一個開關）：每秒一筆。heard 只會是喚醒詞、緊急詞或 [unk]。 */
data class WakeRow(val t: Long, val rawDb: Double, val gain: Double, val outDb: Double, val heard: String, val source: String, val agc: Boolean) {
    fun csv(): String = listOf(VisionRow.isoTime(t), "%.1f".format(rawDb), "%.2f".format(gain), "%.1f".format(outDb),
        heard.replace(",", " "), source, if (agc) "1" else "0").joinToString(",")
    companion object { const val HEADER = "time,raw_db,gain,out_db,heard,source,agc" }
}
