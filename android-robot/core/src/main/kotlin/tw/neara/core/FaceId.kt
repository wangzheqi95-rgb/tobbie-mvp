package tw.neara.core

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 認得是誰（只在機器人手機上比對，不存照片、不上傳）：
 *  MediaPipe 臉部特徵點（478 點）→ 挑 18 個穩定的點 → 算兩兩之間的 3D 距離，除以兩眼距離
 *  → 一串「臉型比例」數字（臉部特徵）。登記時記下多組，辨識時找最像的人。
 * 這種做法分得出家裡 2–4 個人；長得很像的家人、側臉、太遠（臉太小）時可能認錯或認不出來。
 */
data class Point3(val x: Double, val y: Double, val z: Double)

object FaceSignature {
    /** 眼角、鼻樑、鼻翼、嘴角、上下唇、下巴、臉頰、眉毛、額頭（MediaPipe Face Mesh 編號）。 */
    val KEYS = intArrayOf(33, 133, 362, 263, 1, 168, 98, 327, 61, 291, 13, 14, 152, 234, 454, 70, 300, 10)

    /**
     * @param lm 478 個點（座標為畫面比例，z 跟 x 同單位）
     * @param aspect 畫面寬 / 高（把 x 換成跟 y 同一個尺度）
     * @return 特徵數字；臉不夠正面或點不夠回傳 null（登記和比對都只用正面的臉）
     */
    fun of(lm: List<Point3>, aspect: Double): DoubleArray? {
        if (lm.size < 455) return null
        if (!frontal(lm)) return null
        val pts = KEYS.map { val p = lm[it]; Point3(p.x * aspect, p.y, p.z * aspect) }
        val eye = dist(pts[0], pts[3]) // 左眼外角到右眼外角
        if (eye < 1e-6) return null
        val out = ArrayList<Double>(KEYS.size * (KEYS.size - 1) / 2)
        for (i in pts.indices) for (j in i + 1 until pts.size) out += dist(pts[i], pts[j]) / eye
        return out.toDoubleArray()
    }

    /** 正面：鼻尖在兩眼外角之間的中段（左右轉頭不超過大約 25°）。 */
    fun frontal(lm: List<Point3>): Boolean {
        val l = lm[33].x; val r = lm[263].x; val n = lm[1].x
        val w = r - l
        if (abs(w) < 1e-6) return false
        val t = (n - l) / w
        return t in 0.35..0.65
    }

    private fun dist(a: Point3, b: Point3): Double {
        val dx = a.x - b.x; val dy = a.y - b.y; val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** 兩組特徵的差距（均方根；越小越像）。 */
    fun distance(a: DoubleArray, b: DoubleArray): Double {
        if (a.size != b.size || a.isEmpty()) return Double.MAX_VALUE
        var s = 0.0
        for (i in a.indices) { val d = a[i] - b[i]; s += d * d }
        return sqrt(s / a.size)
    }
}

/** 一個登記過的人：名字＋多組臉部特徵（不同角度、表情）。 */
data class FacePerson(val name: String, val samples: MutableList<DoubleArray>)

data class FaceMatch(val name: String?, val distance: Double, val runnerUp: Double)

/**
 * 比對：跟每個人每組特徵比，取每人最像的一組；最像的人差距小於門檻，而且比第二像的人明顯更像，才算認得。
 * 認不出來回傳 name = null（陌生人或角度不好）。
 */
class FaceMatcher(var threshold: Double = 0.05, var margin: Double = 0.008) {
    val people = mutableListOf<FacePerson>()

    fun enroll(name: String, samples: List<DoubleArray>) {
        if (samples.isEmpty()) return
        val p = people.firstOrNull { it.name == name } ?: FacePerson(name, mutableListOf()).also { people += it }
        p.samples += samples
        while (p.samples.size > 40) p.samples.removeAt(0) // 每人最多留 40 組
    }

    fun remove(name: String) { people.removeAll { it.name == name } }
    fun clear() = people.clear()

    fun match(sig: DoubleArray): FaceMatch {
        if (people.isEmpty()) return FaceMatch(null, Double.MAX_VALUE, Double.MAX_VALUE)
        val best = people.map { p -> p.name to p.samples.minOf { FaceSignature.distance(it, sig) } }.sortedBy { it.second }
        val (name, d) = best[0]
        val second = best.getOrNull(1)?.second ?: Double.MAX_VALUE
        val ok = d <= threshold && second - d >= margin
        return FaceMatch(if (ok) name else null, d, second)
    }

    // ---- 存檔（機器人手機的 App 私有空間；JSON 只含名字與數字，沒有照片）
    fun toJson(): String = Json.value(people.map { p ->
        linkedMapOf("name" to p.name, "samples" to p.samples.map { s -> s.map { Math.round(it * 10000) / 10000.0 } })
    })

    /** 從存檔還原（解析 JSON 由 App 端做，核心模組不依賴 JSON 函式庫）。 */
    fun load(list: List<Pair<String, List<DoubleArray>>>) {
        people.clear()
        for ((name, samples) in list) people += FacePerson(name, samples.toMutableList())
    }
}
