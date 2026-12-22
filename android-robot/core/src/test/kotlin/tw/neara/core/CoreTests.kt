package tw.neara.core

/**
 * 核心邏輯測試（不需要 Android、不需要 JUnit，直接 kotlinc 編譯執行）：
 *   kotlinc core/src -include-runtime -d core-test.jar && java -cp core-test.jar tw.neara.core.CoreTestsKt
 * 另有 tools/miio_crosscheck.py 用 python-miio 交叉驗證 miIO 封包，與假裝置做端到端 UDP 測試。
 */
private var failures = 0
private fun check(name: String, ok: Boolean, detail: String = "") {
    println((if (ok) "PASS " else "FAIL ") + name + if (detail.isNotEmpty()) "  ($detail)" else "")
    if (!ok) failures++
}

private fun pose(sh: Pair<Float, Float>, hp: Pair<Float, Float>, vis: Float = 0.9f): Pose {
    val lm = MutableList(33) { Landmark(0.3f, 0.5f, vis) }
    lm[11] = Landmark(sh.first - 0.03f, sh.second, vis); lm[12] = Landmark(sh.first + 0.03f, sh.second, vis)
    lm[23] = Landmark(hp.first - 0.03f, hp.second, vis); lm[24] = Landmark(hp.first + 0.03f, hp.second, vis)
    // 頭（鼻子、兩耳）在肩膀往「頭的方向」延伸一點的位置
    val hx = sh.first + (sh.first - hp.first) * 0.3f; val hy = sh.second + (sh.second - hp.second) * 0.3f
    lm[0] = Landmark(hx, hy, vis); lm[7] = Landmark(hx - 0.02f, hy, vis); lm[8] = Landmark(hx + 0.02f, hy, vis)
    return lm
}
private val STAND = pose(0.25f to 0.30f, 0.25f to 0.60f)
private val LIE = pose(0.05f to 0.75f, 0.30f to 0.78f)
private val ASPECT = 4.0 / 3.0

/** 以 10 fps 餵資料，回傳第一個 Fall（若有）。 */
private fun feed(d: FallDetector, frames: List<Pair<Long, List<Pose>>>, armed: Boolean = true): Observation.Fall? {
    for ((t, ps) in frames) { val o = d.update(ps, t, ASPECT, armed); if (o is Observation.Fall) return o }
    return null
}
private fun seq(fromMs: Long, toMs: Long, ps: List<Pose>) = (fromMs until toMs step 100).map { it to ps }

/** 有膝蓋的全身骨架：kneeDy＝膝蓋在髖部下方多遠（站著長、坐著短）；dx＝整個人水平位移。 */
private fun body(kneeDy: Float, dx: Float = 0f, lying: Boolean = false): Pose {
    if (lying) return LIE
    val lm = MutableList(33) { Landmark(0.5f + dx, 0.5f, 0.9f) }
    lm[11] = Landmark(0.47f + dx, 0.30f, 0.9f); lm[12] = Landmark(0.53f + dx, 0.30f, 0.9f)
    lm[23] = Landmark(0.48f + dx, 0.60f, 0.9f); lm[24] = Landmark(0.52f + dx, 0.60f, 0.9f)
    lm[25] = Landmark(0.48f + dx, 0.60f + kneeDy, 0.9f); lm[26] = Landmark(0.52f + dx, 0.60f + kneeDy, 0.9f)
    return lm
}
private val STANDING_BODY = body(0.25f)
private val SITTING_BODY = body(0.05f)
/** 台灣時間某天 hh:mm 的毫秒（2026-12-03）。 */
private fun tw(hh: Int, mm: Int = 0) = java.time.LocalDateTime.of(2026, 12, 3, 0, 0).toEpochSecond(java.time.ZoneOffset.ofHours(8)) * 1000 + (hh * 60 + mm) * 60_000L

private fun activityTests() {
    check("姿勢：站著", postureOf(STANDING_BODY, ASPECT) == Activity.STANDING)
    check("姿勢：坐著（大腿看起來短）", postureOf(SITTING_BODY, ASPECT) == Activity.SITTING)
    check("姿勢：躺著", postureOf(LIE, ASPECT) == Activity.LYING)

    // 狀態要持續 3 秒才換
    run {
        val t0 = tw(9); val tr = ActivityTracker(startMs = t0)
        tr.update(STANDING_BODY, ASPECT, t0); tr.update(STANDING_BODY, ASPECT, t0 + 1000)
        check("剛看到 1 秒還不換狀態", tr.activity == Activity.ABSENT)
        for (i in 2..4) tr.update(STANDING_BODY, ASPECT, t0 + i * 1000L)
        check("持續 3 秒以上 → 站著", tr.activity == Activity.STANDING)
    }
    // 走動：髖部 2 秒內移動夠遠
    run {
        val t0 = tw(10); val tr = ActivityTracker(startMs = t0)
        for (i in 0..60) tr.update(body(0.25f, dx = (i % 20) * 0.02f - 0.2f), ASPECT, t0 + i * 200L)
        check("持續移動 → 走動", tr.activity == Activity.WALKING, "${tr.activity}")
    }
    // 白天坐著 2 小時不動 → 問一次；動了之後重新計時
    run {
        val t0 = tw(9); val tr = ActivityTracker(startMs = t0)
        val got = mutableListOf<CareTrigger>()
        var t = t0
        while (t < t0 + 2 * 3600_000L + 60_000) { got += tr.update(SITTING_BODY, ASPECT, t); t += 1000 }
        val inactive = got.filterIsInstance<CareTrigger.InactiveTooLong>()
        check("白天坐著不動 2 小時 → 關心一次", inactive.size == 1 && inactive[0].minutes >= 120, "$inactive")
        check("當天第一次看到 → 打招呼一次", got.count { it == CareTrigger.MorningGreeting } == 1)
        tr.update(body(0.05f, dx = 0.1f), ASPECT, t) // 動了
        val again = mutableListOf<CareTrigger>()
        val t1 = t
        while (t < t1 + 3600_000L) { again += tr.update(body(0.05f, dx = 0.1f), ASPECT, t); t += 1000 }
        check("動過之後 1 小時內不會再問", again.none { it is CareTrigger.InactiveTooLong })
    }
    // 晚上（20 點後）坐著不動不算「白天不動」
    run {
        val t0 = tw(21); val tr = ActivityTracker(startMs = t0)
        val got = mutableListOf<CareTrigger>()
        var t = t0
        while (t < t0 + 2 * 3600_000L + 60_000) { got += tr.update(SITTING_BODY, ASPECT, t); t += 1000 }
        check("晚上久坐不打擾", got.none { it is CareTrigger.InactiveTooLong })
    }
    // 半夜走動 15 分鐘 → 提醒一次
    run {
        val t0 = tw(23, 30); val tr = ActivityTracker(startMs = t0)
        val got = mutableListOf<CareTrigger>()
        for (i in 0 until 20 * 60) got += tr.update(STANDING_BODY, ASPECT, t0 + i * 1000L)
        val nw = got.filterIsInstance<CareTrigger.NightWandering>()
        check("半夜站著 15 分鐘以上 → 提醒一次", nw.size == 1, "$nw")
        check("半夜不說早安（5 點前）", got.none { it == CareTrigger.MorningGreeting })
    }
    // 白天 6 小時沒看到人 → 通知一次
    run {
        val t0 = tw(8); val tr = ActivityTracker(startMs = t0)
        val got = mutableListOf<CareTrigger>()
        var t = t0
        while (t < t0 + 7 * 3600_000L) { got += tr.update(null, ASPECT, t); t += 5000 }
        check("白天 6 小時沒看到 → 通知一次", got.count { it is CareTrigger.NotSeenLong } == 1)
    }
    // 每小時摘要
    run {
        val t0 = tw(9, 0); val tr = ActivityTracker(startMs = t0)
        var t = t0
        while (t < t0 + 30 * 60_000L) { tr.update(SITTING_BODY, ASPECT, t); t += 1000 }
        while (t < t0 + 60 * 60_000L + 5000) { tr.update(null, ASPECT, t); t += 1000 }
        val hs = tr.drainHours()
        val h = hs.firstOrNull()
        check("每小時摘要：坐約 30 分、不在約 30 分", hs.size == 1 && h!!.hourStart == t0 &&
            (h.minutes[Activity.SITTING] ?: 0) in 29..31 && (h.minutes[Activity.ABSENT] ?: 0) in 29..31, "$hs")
        check("摘要拿走後就清空", tr.drainHours().isEmpty())
    }
}

private fun followTests() {
    run {
        val f = FollowPlanner()
        check("人在中間 → 不動", f.update(0.52, 0.2, false, 10_000) == null)
        val m = f.update(0.9, 0.2, false, 10_100)
        check("人在右邊 → 往右轉，轉的時間跟偏移成比例（90°/秒）", m is FollowMove.Turn && m.side == 'R' && m.ms in 200..350, "$m")
        check("剛轉過 1.5 秒內不再轉", f.update(0.1, 0.2, false, 11_000) == null)
        val l = f.update(0.1, 0.2, false, 11_700)
        check("人在左邊 → 往左轉", l is FollowMove.Turn && l.side == 'L', "$l")
    }
    run {
        val f = FollowPlanner()
        check("人太遠（軀幹小）→ 往前", f.update(0.5, 0.08, false, 10_000) is FollowMove.Forward)
        check("夠近就不前進", f.update(0.5, 0.35, false, 20_000) == null)
        check("躺著不靠近", FollowPlanner().update(0.5, 0.05, true, 10_000) == null)
        check("約 2 公尺（軀幹 18%）→ 往前", FollowPlanner().update(0.5, 0.18, false, 10_000) is FollowMove.Forward)
    }
    run {
        val f = FollowPlanner()
        check("太近（軀幹 45%）→ 往後退", f.update(0.5, 0.45, false, 10_000) is FollowMove.Backward)
        check("後退後 4 秒內不再前後移動", f.update(0.5, 0.45, false, 12_000) == null)
        check("但人跑到旁邊 1.5 秒後就可以轉", f.update(0.9, 0.45, false, 12_000) is FollowMove.Turn)
        check("4 秒後還是太近 → 再退", f.update(0.5, 0.45, false, 14_100) is FollowMove.Backward)
        check("1～1.3 公尺（軀幹 35%）→ 不前進也不後退", FollowPlanner().update(0.5, 0.35, false, 10_000) == null)
        check("關掉後退 → 太近也不動", FollowPlanner(FollowConfig(backEnabled = false)).update(0.5, 0.45, false, 10_000) == null)
        check("躺著不後退", FollowPlanner().update(0.5, 0.6, true, 10_000) == null)
    }
    run {
        val clear = pose(0.30f to 0.30f, 0.30f to 0.50f)             // 軀幹 20%
        val near = pose(0.70f to 0.20f, 0.70f to 0.55f)              // 軀幹 35%（比較近）
        val blurry = pose(0.50f to 0.20f, 0.50f to 0.70f, vis = 0.4f) // 看不清楚（像椅子、衣服）
        check("跟隨對象：看不清楚的不算人", followTarget(listOf(blurry)) == null)
        check("跟隨對象：好幾個人跟最近的", followTarget(listOf(clear, blurry, near)) === near)
    }
    run {
        val f = FollowPlanner()
        f.update(0.8, 0.2, false, 100_000) // 最後看到在右邊（同時轉了一次）
        var turns = 0
        for (t in 105_000L..160_000L step 1000) { val m = f.update(null, null, false, t); if (m is FollowMove.Turn) { turns++; check("找人往最後看到的一側轉", m.side == 'R') } }
        check("人不見了最多找 8 次（每次約 45 度，約一圈）就停", turns == 8, "$turns")
    }
    run {
        val f = FollowPlanner()
        f.update(0.5, 0.25, false, 100_000)
        val first = f.update(null, null, false, 103_500)
        check("找人：第一下馬上轉", first is FollowMove.Turn)
        check("找人：轉 0.5 秒＋停 1.2 秒才轉下一下", f.update(null, null, false, 104_900) == null && f.update(null, null, false, 105_300) is FollowMove.Turn)
        // 轉完一圈後，轉頭時一閃而過的誤判（0.3 秒）不會讓它重新找
        var t = 105_300L
        while (f.searches < 8) { t += 3000; f.update(null, null, false, t) }
        f.update(0.5, 0.25, false, t + 100); f.update(0.5, 0.25, false, t + 400)
        var again = 0
        for (tt in (t + 500)..(t + 30_000) step 500) if (f.update(null, null, false, tt) is FollowMove.Turn) again++
        check("找人：一閃而過的誤判不會重新開始轉", again == 0, "$again")
        // 穩定看到 1 秒以上才算找到，之後再不見才會重新找
        val g = FollowPlanner(); g.update(0.5, 0.25, false, 200_000)
        var u = 200_000L; while (g.searches < 8) { u += 3000; g.update(null, null, false, u) }
        for (k in 0..12) g.update(0.5, 0.25, false, u + 100 + k * 100L)
        check("找人：穩定看到 1 秒以上次數歸零", g.searches == 0, "${g.searches}")
        // 找人時看到像人的骨架（還沒確認）：先停下等，最多 6 秒，之後才繼續找
        val h = FollowPlanner(); h.update(0.5, 0.25, false, 300_000)
        check("找人：還沒看到骨架照常轉", h.update(null, null, false, 303_500) is FollowMove.Turn)
        val waits = (306_000L..311_000L step 500).map { h.update(null, null, false, it, candidate = true) }
        check("找人：看到像人的骨架就停下等確認", waits.all { it == null } && h.waitingCandidate)
        check("找人：等滿 6 秒還確認不了才繼續找", h.update(null, null, false, 312_500, candidate = true) is FollowMove.Turn)
    }
}

/** 假臉：478 點；shape 調整眼距、鼻長、嘴寬、下巴，jitter 模擬每幀的小誤差，yaw 模擬轉頭。 */
private fun fakeFace(shape: DoubleArray, jitter: Double, rnd: java.util.Random, yaw: Double = 0.0): List<Point3> {
    val pts = MutableList(478) { Point3(0.5, 0.5, 0.0) }
    fun set(i: Int, x: Double, y: Double, z: Double = 0.0) {
        val jx = rnd.nextGaussian() * jitter; val jy = rnd.nextGaussian() * jitter
        pts[i] = Point3(0.5 + (x - 0.5) * Math.cos(yaw) + z * Math.sin(yaw) + jx, y + jy, z)
    }
    val (eye, nose, mouth, chin) = listOf(shape[0], shape[1], shape[2], shape[3])
    set(33, 0.5 - eye, 0.40); set(133, 0.5 - eye * 0.4, 0.40); set(362, 0.5 + eye * 0.4, 0.40); set(263, 0.5 + eye, 0.40)
    set(1, 0.5, 0.40 + nose, -0.05); set(168, 0.5, 0.38, -0.02); set(98, 0.47, 0.40 + nose * 0.9); set(327, 0.53, 0.40 + nose * 0.9)
    set(61, 0.5 - mouth, 0.58); set(291, 0.5 + mouth, 0.58); set(13, 0.5, 0.57); set(14, 0.5, 0.60)
    set(152, 0.5, 0.60 + chin); set(234, 0.5 - eye * 1.5, 0.48); set(454, 0.5 + eye * 1.5, 0.48)
    set(70, 0.5 - eye, 0.35); set(300, 0.5 + eye, 0.35); set(10, 0.5, 0.25)
    return pts
}

private fun faceTests() {
    val rnd = java.util.Random(7)
    val grandma = doubleArrayOf(0.10, 0.10, 0.06, 0.12)
    val daughter = doubleArrayOf(0.11, 0.08, 0.05, 0.10)
    fun sigs(shape: DoubleArray, n: Int, jitter: Double = 0.002) = (0 until n).mapNotNull { FaceSignature.of(fakeFace(shape, jitter, rnd), 1.0) }
    val m = FaceMatcher()
    m.enroll("王阿嬤", sigs(grandma, 15)); m.enroll("小美", sigs(daughter, 15))
    val r1 = sigs(grandma, 20).map { m.match(it).name }
    val r2 = sigs(daughter, 20).map { m.match(it).name }
    check("認得阿嬤（20 次中 ≥ 18 次）", r1.count { it == "王阿嬤" } >= 18, "$r1")
    check("認得小美，不會認成阿嬤", r2.count { it == "小美" } >= 18 && r2.none { it == "王阿嬤" }, "$r2")
    val stranger = doubleArrayOf(0.09, 0.13, 0.08, 0.15)
    val r3 = sigs(stranger, 20).map { m.match(it).name }
    check("陌生人認不出來（不會亂叫名字）", r3.count { it != null } <= 1, "$r3")
    check("側臉不比對", FaceSignature.of(fakeFace(grandma, 0.0, rnd, yaw = 0.9), 1.0) == null)
    val saved = m.toJson()
    check("存檔只有名字和數字", saved.contains("王阿嬤") && !saved.contains("jpg"))
    m.remove("小美")
    check("刪除登記", m.people.map { it.name } == listOf("王阿嬤"))
}

/** 測試用：做一幀骨架（只放肩膀 11、12 和髖部 23、24）。 */
private fun fm(t: Long, deg: Int?, hx: Double, hy: Double, sw: Double = 0.1): PoseFrame {
    val pts = MutableList(33) { 0.5f to 0.5f }
    pts[11] = (hx - sw / 2).toFloat() to (hy - 0.25).toFloat(); pts[12] = (hx + sw / 2).toFloat() to (hy - 0.25).toFloat()
    pts[23] = (hx - 0.04).toFloat() to hy.toFloat(); pts[24] = (hx + 0.04).toFloat() to hy.toFloat()
    return PoseFrame(t, deg, pts)
}
/** 從 a 線性變到 b。 */
private fun lerp(a: Double, b: Double, k: Double) = a + (b - a) * k

fun main(args: Array<String>) {
    if (args.firstOrNull() == "miio-encode") return miioEncode(args)
    if (args.firstOrNull() == "miio-decode") return miioDecode(args)
    if (args.firstOrNull() == "miio-client") return miioClient(args)

    // ---- 回答判讀
    run {
        // 絆倒：走路中（髖部橫向移動），上身先往前倒，0.8 秒倒下
        val trip = mutableListOf<PoseFrame>()
        for (i in 0..30) trip += fm(i * 100L, 5, 0.3 + i * 0.015, 0.6)
        for (i in 1..8) { val k = i / 8.0; trip += fm(3000L + i * 100, lerp(5.0, 80.0, k).toInt(), 0.75, lerp(0.6, 0.75, k * k)) }
        for (i in 1..30) trip += fm(3800L + i * 500, 82, 0.75, 0.75)
        val c = FallMotion.analyze(trip)
        check("跌倒原因：走路中上身先倒＝絆倒", c?.guess == "trip" && c.before == "walking" && c.pattern == "tilt_first", "$c")
        check("跌倒原因：倒下後沒動", c?.movedAfter == false, "$c")
    }
    run {
        // 突然軟倒：站著不動，0.5 秒內先往下掉（髖部先掉）再倒
        val col = mutableListOf<PoseFrame>()
        for (i in 0..30) col += fm(i * 100L, 5, 0.5, 0.6)
        for (i in 1..5) { val k = i / 5.0; col += fm(3000L + i * 100, lerp(5.0, 75.0, k * k).toInt(), 0.5, lerp(0.6, 0.85, Math.sqrt(k))) }
        for (i in 1..20) col += fm(3500L + i * 500, 80, 0.5 + (i % 2) * 0.08, 0.85)
        val c = FallMotion.analyze(col)
        check("跌倒原因：站著突然往下掉＝軟倒", c?.guess == "collapse" && c.speed == "sudden" && c.pattern == "drop_first", "$c")
        check("跌倒原因：倒下後有在動", c?.movedAfter == true, "$c")
    }
    run {
        // 腿沒力：3 秒慢慢滑坐
        val weak = mutableListOf<PoseFrame>()
        for (i in 0..20) weak += fm(i * 100L, 5, 0.5, 0.6)
        for (i in 1..30) { val k = i / 30.0; weak += fm(2000L + i * 100, lerp(5.0, 65.0, k).toInt(), 0.5, lerp(0.6, 0.8, k)) }
        check("跌倒原因：慢慢滑坐＝腿沒力", FallMotion.analyze(weak)?.guess == "weak", "${FallMotion.analyze(weak)}")
    }
    run {
        // 滑倒：走路中先往下坐
        val slip = mutableListOf<PoseFrame>()
        for (i in 0..30) slip += fm(i * 100L, 5, 0.3 + i * 0.015, 0.6)
        for (i in 1..9) { val k = i / 9.0; slip += fm(3000L + i * 100, lerp(5.0, 70.0, k * k).toInt(), 0.75, lerp(0.6, 0.85, Math.sqrt(k))) }
        check("跌倒原因：走路中先往下坐＝滑倒", FallMotion.analyze(slip)?.guess == "slip", "${FallMotion.analyze(slip)}")
    }
    run {
        // 起身時失去平衡：從坐著（髖部低）站起來，接著往旁邊倒
        val up = mutableListOf<PoseFrame>()
        for (i in 0..10) up += fm(i * 100L, 30, 0.5, 0.75)
        for (i in 1..20) { val k = i / 20.0; up += fm(1000L + i * 100, lerp(30.0, 5.0, k).toInt(), 0.5, lerp(0.75, 0.6, k)) }
        for (i in 1..8) { val k = i / 8.0; up += fm(3000L + i * 100, lerp(5.0, 80.0, k).toInt(), 0.5, lerp(0.6, 0.72, k * k)) }
        check("跌倒原因：起身時倒＝重心不穩", FallMotion.analyze(up)?.let { it.before == "standing_up" && it.guess == "weight_shift" } == true, "${FallMotion.analyze(up)}")
    }
    run {
        // 沒拍到跌倒過程（一直站著，按按鈕求救）
        val still = (0..50).map { fm(it * 100L, 5, 0.5, 0.6) }
        check("跌倒原因：沒拍到跌倒過程＝null", FallMotion.analyze(still) == null)
        check("跌倒原因：線索可以轉成 JSON", FallMotion.analyze(listOf(fm(0, 5, 0.5, 0.6), fm(100, 5, 0.5, 0.6), fm(200, 30, 0.5, 0.65), fm(600, 80, 0.5, 0.7)))?.toJson()?.contains("\"guess\"") == true)
    }
    run {
        val ring = FrameRing()
        for (i in 0..40) { val t = i * 250L; if (ring.due(t)) ring.push(t, byteArrayOf(i.toByte())) }
        val all = ring.snapshot()
        check("畫面暫存：每 0.5 秒一張、只留 6 秒", all.size == 13 && all.first().first == 4000L && all.last().first == 10000L, "${all.map { it.first }}")
        val p = FrameRing.pick(all, 7000, 8000)
        check("畫面暫存：挑倒前 2.5 秒到倒後 0.5 秒", p.size == 6 && p.first().first == 4500L && p.last().first == 8500L, "${p.map { it.first }}")
        check("畫面暫存：沒有跌倒時間挑最後幾張", FrameRing.pick(all, null, null, 3).map { it.first } == listOf(9000L, 9500L, 10000L))
    }
    run {
        val sv = FollowServo()
        check("閉環：偏 10% 還不轉（要超過 15% 才開始）", sv.update(0.40, 0.25, false).rot == 0.0)
        val a = sv.update(0.20, 0.25, false)
        check("閉環：人在左邊 30% → 往左轉、最快 45 度", a.rot > 0 && a.rot == 45.0 && a.velocity == 0.0, "$a")
        val b = sv.update(0.40, 0.25, false)
        check("閉環：快到中間減速，還沒進 8% 繼續轉", b.rot in 15.0..25.0, "$b")
        check("閉環：進到中間 ±8% 就停", sv.update(0.45, 0.25, false).rot == 0.0)
        check("閉環：人在右邊 → 往右轉（負）", FollowServo().update(0.9, 0.25, false).rot == -45.0)
        // 延遲補償：剛剛 0.4 秒都在以每秒 45 度往左轉（≈18 度＝畫面 30%），人在畫面看起來還在左邊 25%，其實已經轉正了
        val lc = FollowServo()
        lc.update(0.20, 0.25, false, 0)
        lc.sent(0, 45.0, 400); lc.sent(200, 45.0, 400)
        check("延遲補償：已經轉的角度先扣掉，不再多轉", lc.update(0.25, 0.25, false, 400).rot == 0.0)
        check("延遲補償：轉了多少度算得對", kotlin.math.abs(lc.turnedDeg(0, 400) - 18.0) < 0.01, "${lc.turnedDeg(0, 400)}")
        check("延遲補償：沒轉的時候照舊", FollowServo().update(0.20, 0.25, false, 400).rot > 0)
        val mw = MedianWindow(1000)
        mw.add(0, 0.25); mw.add(250, 0.26); mw.add(500, 0.51)
        check("大小濾波：單張跳到 0.51 不會帶走", mw.add(750, 0.27) in 0.25..0.27)
        run {
            fun pose(shL: Float, shR: Float, shY: Float, hipY: Float) = List(33) { i -> when (i) {
                11 -> Landmark(shL, shY, 0.9f); 12 -> Landmark(shR, shY, 0.9f)
                23 -> Landmark(0.48f, hipY, 0.9f); 24 -> Landmark(0.52f, hipY, 0.9f); else -> Landmark(0.5f, 0.9f, 0.1f) } }
            val side = followSize(pose(0.49f, 0.51f, 0.40f, 0.6f), 1.0)!! // 側身：肩寬只剩 0.02，軀幹 0.2
            check("跟隨遠近：側身時用軀幹換算，不會誤以為很遠", kotlin.math.abs(side - 0.2 / 1.46) < 0.005, "$side")
            val close = followSize(pose(0.2f, 0.8f, 0.40f, 0.45f), 1.0)!! // 很近：軀幹被壓扁，肩寬 0.6
            check("跟隨遠近：很近時用肩寬", kotlin.math.abs(close - 0.6) < 0.005, "$close")
            val front = followSize(pose(0.445f, 0.555f, 0.40f, 0.58f), 1.0)!! // 正面走遠：肩寬 0.11、軀幹換算 0.123（不到 8 成以外）→ 用肩寬
            check("跟隨遠近：正面時只看肩寬，走遠馬上反應", kotlin.math.abs(front - 0.11) < 0.005, "$front")
        }
        check("身體大小：靠近時髖部出畫面，改用肩寬", bodySize(List(33) { i -> when (i) { 11 -> Landmark(0.3f, 0.3f, 0.9f); 12 -> Landmark(0.7f, 0.3f, 0.9f); else -> Landmark(0.5f, 0.9f, 0.1f) } }, 1.0)?.let { kotlin.math.abs(it - 0.4 / 0.78) < 0.01 } == true)
        check("閉環：看不到人馬上停", sv.update(null, null, false).still)
        val f = FollowServo()
        check("閉環：太遠（軀幹 15%）往前", f.update(0.5, 0.15, false).velocity > 0)
        check("閉環：走到 25% 還沒到 28% 繼續走", f.update(0.5, 0.25, false).velocity > 0)
        check("閉環：到 28% 停", f.update(0.5, 0.29, false).velocity == 0.0)
        check("閉環：沒轉正不前進", FollowServo().update(0.8, 0.10, false).velocity == 0.0)
        check("閉環：躺著不靠近", FollowServo().update(0.5, 0.10, true).velocity == 0.0)
        val bk = FollowServo()
        check("閉環：太近（45%）後退", bk.update(0.5, 0.45, false).velocity < 0)
        check("閉環：退到 37% 繼續退", bk.update(0.5, 0.37, false).velocity < 0)
        check("閉環：退到 34% 停", bk.update(0.5, 0.34, false).velocity == 0.0)
        check("閉環：關掉後退就不退", FollowServo(ServoConfig(backEnabled = false)).update(0.5, 0.45, false).velocity == 0.0)
    }
    run {
        // 遠處（軀幹 0.12）：靜止的東西只會小抖，不算人；會走動的人算
        val still = MotionVerifier()
        for (i in 0..100) { val j = (i % 3) * 0.004f; still.add(pose(0.66f + j to 0.40f, 0.66f + j to 0.52f), i * 100L, false) }
        check("會動確認：靜止的東西（小抖）不算人", !still.verified(10_000, 0.12))
        val walk = MotionVerifier()
        for (i in 0..50) { val x = 0.3f + i * 0.003f; walk.add(pose(x to 0.40f, x to 0.52f), i * 100L, false) }
        check("會動確認：遠處走動的人算", walk.verified(5000, 0.12))
        check("會動確認：近的人交給分割模型", !walk.verified(5000, 0.30))
        val moving = MotionVerifier()
        for (i in 0..50) { val x = 0.3f + i * 0.003f; moving.add(pose(x to 0.40f, x to 0.52f), i * 100L, true) }
        check("會動確認：機器人自己在轉（畫面晃）不算", !moving.verified(5000, 0.12))
        check("會動確認：過了 10 秒沒再動就失效", walk.verified(5000, 0.12) && !walk.verified(16_000, 0.12))
    }
    run {
        fun px(r: Int, g: Int, b: Int, n: Int = 100) = IntArray(n) { (0xFF shl 24) or (r shl 16) or (g shl 8) or b }
        val red = ColorSig(ColorSig.hist(px(200, 30, 30))!!, ColorSig.hist(px(20, 20, 20))!!)      // 紅上衣、黑褲
        val red2 = ColorSig(ColorSig.hist(px(210, 40, 35) + px(120, 20, 20, 20))!!, ColorSig.hist(px(30, 30, 30))!!)
        val blue = ColorSig(ColorSig.hist(px(30, 60, 200))!!, ColorSig.hist(px(20, 20, 20))!!)     // 藍上衣、黑褲
        val white = ColorSig(ColorSig.hist(px(240, 240, 240))!!, ColorSig.hist(px(90, 90, 200))!!)
        check("衣服顏色：同一件紅上衣很像", red.similarity(red2) > 0.8, "${red.similarity(red2)}")
        check("衣服顏色：紅上衣跟藍上衣不像", red.similarity(blue) < 0.6, "${red.similarity(blue)}")
        check("衣服顏色：完全不同很不像", red.similarity(white) < 0.2, "${red.similarity(white)}")
        val lock = TargetLock()
        check("鎖定：還沒鎖定不挑", lock.choose(listOf(TargetLock.Candidate(0.5, red)), 0) == null)
        lock.lock("阿嬤", red, 0.3, 1000)
        val pick = lock.choose(listOf(TargetLock.Candidate(0.2, blue), TargetLock.Candidate(0.4, red2), TargetLock.Candidate(0.7, white)), 1500)
        check("鎖定：很多人裡挑衣服最像的", pick?.first == 1, "$pick")
        check("鎖定：都不像就當沒看到", lock.choose(listOf(TargetLock.Candidate(0.4, blue), TargetLock.Candidate(0.6, white)), 2000) == null)
        val twin = lock.choose(listOf(TargetLock.Candidate(0.95, red2), TargetLock.Candidate(0.45, red2)), 2100)
        check("鎖定：兩個穿一樣的，挑位置接得上的", twin?.first == 1, "$twin")
    }
    check("喚醒詞單獨一組", WakeWords.wakeOnly("小安", WakeWords.DEFAULT_WAKE_TOKENS, null) == "x iǎo ān @小安")
    check("喚醒詞換不出拼音回傳 null", WakeWords.wakeOnly("阿福", "", null) == null)
    val em = WakeWords.emergencyOnly("小安", null)
    check("緊急詞另一組：5 個、沒有小安和跌倒", em.split("/").size == 5 && "小安" !in em && "跌倒" !in em, em)
    check("靈敏度預設是高", WakeWords.sensitivity("high").threshold < WakeWords.sensitivity("mid").threshold)
    check("韓文雜音不算中文", Replies.notChinese("위시"))
    check("日文假名不算中文", Replies.notChinese("ありがとう"))
    check("中文是中文", !Replies.notChinese("我沒事"))
    check("中文夾韓文還是算中文", !Replies.notChinese("我沒事 위시"))
    check("英文 OK 不擋", !Replies.notChinese("OK"))
    check("空白不擋", !Replies.notChinese(""))
    check("模擬跌倒一律測試", FallReason.TEST.isTest(false) && FallReason.TEST.isTest(true))
    check("暫停底盤：鏡頭偵測的跌倒是測試", FallReason.LYING.isTest(true) && FallReason.VANISH.isTest(true))
    check("暫停底盤：長輩按求救照常通知", !FallReason.BUTTON.isTest(true) && !FallReason.CHAT.isTest(true) && !FallReason.AMBULANCE.isTest(true))
    check("沒暫停：都照常通知", !FallReason.LYING.isTest(false) && !FallReason.BUTTON.isTest(false))
    check("沒事 → OK", Replies.classify("我沒事啦") == Answer.OK)
    check("好痛 → HELP", Replies.classify("好痛起不來") == Answer.HELP)
    check("不用幫忙 → OK（含「不用」不算求救）", Replies.classify("不用幫忙") == Answer.OK)
    check("空白 → NONE", Replies.classify("") == Answer.NONE)
    for (ok in listOf("沒有", "沒有啦", "沒有跌倒", "好", "很好啊", "沒怎樣", "不用擔心", "我在這裡", "不痛")) check("「$ok」→ 沒事", Replies.classify(ok) == Answer.OK, "${Replies.classify(ok)}")
    for (help in listOf("沒有力氣起來", "動不了", "爬不起來", "腳好痛", "痛", "頭暈", "不好")) check("「$help」→ 求救", Replies.classify(help) == Answer.HELP, "${Replies.classify(help)}")
    check("「嗯」→ 聽不懂", Replies.classify("嗯") == Answer.NONE)
    check("緊急詞", Replies.isEmergency("我剛剛跌倒了") && !Replies.isEmergency("今天天氣很好"))

    // ---- 軀幹角度
    check("站姿角度 < 35°", measure(STAND, ASPECT, 0.3f)!!.deg < 35)
    check("躺姿角度 > 60°", measure(LIE, ASPECT, 0.3f)!!.deg > 60)
    check("可見度不足 → null", measure(pose(0.2f to 0.3f, 0.2f to 0.6f, 0.1f), ASPECT, 0.3f) == null)
    // 頭朝鏡頭躺：畫面上軀幹是直的（角度小），但頭比髖部低 → 像躺著
    val towardCam = pose(0.5f to 0.85f, 0.5f to 0.72f)
    check("頭朝鏡頭躺：角度小", measure(towardCam, ASPECT, 0.3f)!!.deg < 35)
    check("頭朝鏡頭躺：算像躺著", measure(towardCam, ASPECT, 0.3f)!!.lyingLike)
    check("頭朝鏡頭躺：跌倒用角度 > 60°", measure(towardCam, ASPECT, 0.3f)!!.fallDeg > 60)
    check("站著：不算像躺著", !measure(STAND, ASPECT, 0.3f)!!.lyingLike)
    run {
        val d = FallDetector(); var t = 0L
        repeat(30) { d.update(listOf(STAND), t, ASPECT, true); t += 100 }
        var fall: Observation.Fall? = null
        repeat(60) { val o = d.update(listOf(towardCam), t, ASPECT, true); if (o is Observation.Fall && fall == null) fall = o; t += 100 }
        check("頭朝鏡頭倒下：判定跌倒", fall != null)
    }

    // ---- 規則一：快速倒下並躺 3 秒 → 跌倒
    run {
        val d = FallDetector()
        val f = feed(d, seq(0, 2500, listOf(STAND)) + seq(2500, 6500, listOf(LIE)))
        check("快速倒下 → Fall(LYING)", f?.reason == FallReason.LYING, "$f")
        check("最後正常活動時間 ≈ 2400", d.lastWellMs == 2400L, "${d.lastWellMs}")
    }
    // ---- 慢慢躺下（站姿結束 10 秒後才躺）→ 不算
    run {
        val d = FallDetector()
        val f = feed(d, seq(0, 1000, listOf(STAND)) + seq(1000, 11000, emptyList()) + seq(11000, 16000, listOf(LIE)))
        check("慢慢躺下 → 不判定", f == null, "$f")
    }
    // ---- 未啟動（armed=false）→ 不判定
    run {
        val d = FallDetector()
        val f = feed(d, seq(0, 2500, listOf(STAND)) + seq(2500, 6500, listOf(LIE)), armed = false)
        check("詢問或冷卻中 → 不重複判定", f == null)
    }
    // ---- 規則二：往下掉後被遮住消失 → 跌倒
    run {
        val d = FallDetector()
        val falling = (0 until 5).map { i -> pose(0.25f to (0.30f + i * 0.08f), 0.25f to (0.60f + i * 0.06f)) }
        val frames = seq(0, 2500, listOf(STAND)) + falling.mapIndexed { i, p -> (2500L + i * 100) to listOf(p) } + seq(3000, 7500, emptyList())
        val f = feed(d, frames)
        check("往下掉後消失 3 秒 → Fall(VANISH)", f?.reason == FallReason.VANISH, "$f")
    }
    // ---- 機器人自己在動時「往下掉＋消失」→ 不算（畫面晃、人被轉出畫面）
    run {
        val d = FallDetector()
        val falling = (0 until 5).map { i -> pose(0.25f to (0.30f + i * 0.08f), 0.25f to (0.60f + i * 0.06f)) }
        val stand = seq(0, 2500, listOf(STAND))
        val f0 = feed(d, stand)
        d.cameraMoving(2400 + 800 + 2000) // 2.4 秒開始轉 0.8 秒，停下後 2 秒內都算在動
        val f = feed(d, falling.mapIndexed { i, p -> (2500L + i * 100) to listOf(p) } + seq(3000, 9000, emptyList()))
        check("機器人在動時往下掉後消失 → 不判定", f0 == null && f == null, "$f")
    }
    run {
        val d = FallDetector()
        val falling = (0 until 5).map { i -> pose(0.25f to (0.30f + i * 0.08f), 0.25f to (0.60f + i * 0.06f)) }
        feed(d, seq(0, 2500, listOf(STAND)))
        d.cameraMoving(1000) // 很早之前動過，已經結束
        val f = feed(d, falling.mapIndexed { i, p -> (2500L + i * 100) to listOf(p) } + seq(3000, 7500, emptyList()))
        check("機器人動完 2 秒後，真的往下掉消失還是會問", f?.reason == FallReason.VANISH, "$f")
    }
    run {
        val d = FallDetector(); d.vanishMutedUntil = 60_000
        val falling = (0 until 5).map { i -> pose(0.25f to (0.30f + i * 0.08f), 0.25f to (0.60f + i * 0.06f)) }
        val f = feed(d, seq(0, 2500, listOf(STAND)) + falling.mapIndexed { i, p -> (2500L + i * 100) to listOf(p) } + seq(3000, 7500, emptyList()))
        check("剛回答沒事的 10 分鐘內，消失不再問", f == null, "$f")
        val lie = feed(d, seq(8000, 10_000, listOf(STAND)) + seq(10_000, 16_000, listOf(LIE)))
        check("剛回答沒事，看到躺平還是會問", lie?.reason == FallReason.LYING, "$lie")
    }
    // ---- 規則二新版：疑似跌倒後人不見（機器人轉身找也不會忘），找到人躺著 → 很快就問
    run {
        val d = FallDetector(DetectorConfig(vanishSec = 25.0))
        val falling = (0 until 5).map { i -> pose(0.25f to (0.30f + i * 0.08f), 0.25f to (0.60f + i * 0.06f)) }
        feed(d, seq(0, 2500, listOf(STAND)) + falling.mapIndexed { i, p -> (2500L + i * 100) to listOf(p) })
        d.cameraMoving(20_000) // 轉身找人
        val f1 = feed(d, seq(3000, 14_000, emptyList())) // 找了 11 秒（超過 10 秒「忘記是人」）
        val f2 = feed(d, seq(14_000, 15_500, listOf(LIE)))
        check("疑似跌倒、轉身找 11 秒、找到躺著 → 1 秒就問", f1 == null && f2?.reason == FallReason.LYING, "$f1 $f2")
    }
    run {
        val d = FallDetector(DetectorConfig(vanishSec = 25.0))
        val falling = (0 until 5).map { i -> pose(0.25f to (0.30f + i * 0.08f), 0.25f to (0.60f + i * 0.06f)) }
        feed(d, seq(0, 2500, listOf(STAND)) + falling.mapIndexed { i, p -> (2500L + i * 100) to listOf(p) } + seq(3000, 6000, emptyList()))
        val f = feed(d, seq(6000, 9000, listOf(STAND)) + seq(9000, 40_000, emptyList()))
        check("疑似跌倒後找到人站著 → 算了，之後走開也不問", f == null, "$f")
    }
    run {
        val d = FallDetector(DetectorConfig(vanishSec = 25.0))
        val falling = (0 until 5).map { i -> pose(0.25f to (0.30f + i * 0.08f), 0.25f to (0.60f + i * 0.06f)) }
        val f = feed(d, seq(0, 2500, listOf(STAND)) + falling.mapIndexed { i, p -> (2500L + i * 100) to listOf(p) } + seq(3000, 29_000, emptyList()))
        check("疑似跌倒後 25 秒都找不到 → 用聲音問（VANISH）", f?.reason == FallReason.VANISH, "$f")
    }
    run {
        // 實機 12/22 09:57：機器人轉身後，人躺在畫面另一邊（畫面座標離最後站的位置很遠）→ 還是要記成疑似跌倒
        val d = FallDetector(DetectorConfig(vanishSec = 25.0))
        feed(d, seq(0, 2500, listOf(STAND)))
        d.cameraMoving(4000)
        val farLie = pose(0.95f to 0.55f, 0.75f to 0.60f)
        val f1 = feed(d, seq(4500, 5000, listOf(farLie)) + seq(5000, 9000, emptyList()))
        val f2 = feed(d, seq(9000, 10_500, listOf(farLie)))
        check("轉身後人躺在畫面另一邊、又看不到、找回來 → 問", f1 == null && f2 != null, "$f1 $f2")
    }
    check("拍得完整度：清楚又在畫面內的點才算", poseQuality(List(33) { i -> if (i < 20) Landmark(0.5f, 0.5f, 0.9f) else if (i < 25) Landmark(0.995f, 0.5f, 0.9f) else Landmark(0.5f, 0.5f, 0.2f) }) == 20 && poseQuality(null) == 0)
    // ---- 規則三：沒看到倒下的過程，看到人躺著 5 秒 → 問
    run {
        val d = FallDetector()
        val f = feed(d, seq(0, 2500, listOf(STAND)) + seq(2500, 12_000, emptyList()) + seq(12_000, 17_200, listOf(LIE)))
        check("確認過的人，之後看到他躺著 5 秒 → 問（LYING_FOUND）", f?.reason == FallReason.LYING_FOUND, "$f")
        val d2 = FallDetector(); d2.lyingFoundMutedUntil = 60_000
        val f2 = feed(d2, seq(0, 2500, listOf(STAND)) + seq(2500, 12_000, emptyList()) + seq(12_000, 20_000, listOf(LIE)))
        check("剛回答沒事：躺沙發不再一直問", f2 == null, "$f2")
    }
    // ---- 站著走出畫面 → 不算
    run {
        val d = FallDetector()
        val f = feed(d, seq(0, 2000, listOf(STAND)) + seq(2000, 8000, emptyList()))
        check("直立走出畫面 → 不判定", f == null)
    }
    // ---- 鏡子倒影：一個站著、一個躺著 → 取最平躺的那個，但有人直立就不算快速倒下的起點延後
    run {
        val d = FallDetector()
        val f = feed(d, seq(0, 2500, listOf(STAND)) + seq(2500, 6500, listOf(LIE, STAND)))
        check("兩個人（含倒影）仍能判定躺平者", f?.reason == FallReason.LYING, "$f")
    }
    // ---- 把東西當成人（實機回報：沒人時一直觸發跌倒詢問）
    run {
        val f = feed(FallDetector(), seq(0, 10_000, listOf(LIE)))
        check("一開始就躺著的形狀（沒看過站起來）→ 不判定", f == null, "$f")
    }
    run {
        val d = FallDetector()
        val f = feed(d, seq(0, 1000, listOf(STAND)) + seq(1000, 6000, listOf(LIE)))
        check("只看到站著 1 秒（還沒確認是人）就躺 → 不判定", f == null, "$f")
    }
    run {
        val d = FallDetector()
        val flicker = (0 until 30).flatMap { i -> listOf((i * 200L) to listOf(LIE), (i * 200L + 100) to emptyList<Pose>()) }
        val f = feed(d, flicker + seq(6000, 12_000, emptyList()))
        check("忽隱忽現的躺平形狀（沒確認過是人）→ 不會判定消失", f == null, "$f")
    }
    run {
        val d = FallDetector()
        val farObject = pose(0.75f to 0.75f, 0.95f to 0.78f) // 畫面另一邊躺平的東西（例如外套）
        val f = feed(d, seq(0, 2500, listOf(STAND)) + seq(2500, 7000, listOf(farObject)))
        check("人走掉後，畫面另一邊的東西看起來躺平 → 不判定", f == null, "$f")
    }
    run {
        val blurry = pose(0.25f to 0.30f, 0.25f to 0.60f, vis = 0.5f)
        check("可信度 50%（不到 60%）不算人", FallDetector().update(listOf(blurry), 0, ASPECT, true) == Observation.NoPerson)
    }
    // ---- 確認是人：骨架比例＋分割模型（實機回報：還是常把東西當成人）
    run {
        check("正常站著的人比例 OK", PersonCheck.plausible(STAND, ASPECT))
        val wide = STAND.toMutableList().also { it[11] = Landmark(0.05f, 0.30f); it[12] = Landmark(0.60f, 0.30f) }
        check("肩寬比軀幹長很多（像橫的椅背）→ 不像人", !PersonCheck.plausible(wide, ASPECT))
        val upside = pose(0.25f to 0.60f, 0.25f to 0.30f)
        check("肩膀在髖部下面 → 不像人", !PersonCheck.plausible(upside, ASPECT))
        val noseLow = STAND.toMutableList().also { it[0] = Landmark(0.25f, 0.45f) }
        check("鼻子在肩膀下面 → 不像人", !PersonCheck.plausible(noseLow, ASPECT))
        val side = STAND.toMutableList().also { it[11] = Landmark(0.25f, 0.30f); it[12] = Landmark(0.255f, 0.30f) }
        check("側身（肩膀很窄）還是人", PersonCheck.plausible(side, ASPECT))
        val noNose = STAND.toMutableList().also { it[0] = Landmark(0.3f, 0.9f, 0.1f) }
        check("背對（看不到鼻子）還是人", PersonCheck.plausible(noNose, ASPECT))
    }
    run {
        // 做一張假的分割結果：裁切範圍＝整個畫面，64×64
        val crop = Box(0.0, 0.0, 1.0, 1.0); val n = 64
        fun paint(head: Int, body: Int) = ByteArray(n * n) { i ->
            val x = (i % n + 0.5) / n; val y = (i / n + 0.5) / n
            when {
                y in 0.10..0.30 && x in 0.15..0.35 -> head.toByte()
                y in 0.30..0.60 && x in 0.15..0.35 -> body.toByte()
                else -> PersonCheck.BG.toByte()
            }
        }
        check("頭有頭髮、身體有衣服 → 是人", PersonCheck.segmentOk(paint(PersonCheck.HAIR, PersonCheck.CLOTHES), n, n, STAND, crop))
        check("正面：頭有臉 → 是人", PersonCheck.segmentOk(paint(PersonCheck.FACE_SKIN, PersonCheck.CLOTHES), n, n, STAND, crop))
        check("頭的位置沒有頭髮或臉（例如掛著的外套）→ 不是人", !PersonCheck.segmentOk(paint(PersonCheck.BG, PersonCheck.CLOTHES), n, n, STAND, crop))
        check("身體位置是背景（例如椅子）→ 不是人", !PersonCheck.segmentOk(paint(PersonCheck.HAIR, PersonCheck.BG), n, n, STAND, crop))
        val box = PersonCheck.cropBox(STAND)
        check("裁切範圍包含頭和身體", box != null && box.t < 0.2 && box.b > 0.6 && box.l < 0.22 && box.r > 0.28, "$box")
    }
    run {
        val v = PersonVerifier()
        v.record(true, 0); check("通過 1 次還不算", !v.verified(100))
        v.record(false, 400); v.record(true, 800); check("3 次有 2 次通過 → 確認", v.verified(900))
        check("太久沒再確認 → 失效", !v.verified(20_000))
        val d = FallDetector(); d.verifiedPerson = false
        val f = feed(d, seq(0, 3000, listOf(STAND)) + seq(3000, 8000, listOf(LIE)))
        check("分割模型沒確認是人 → 不判斷跌倒", f == null && !d.confirmed, "$f")
    }

    // ---- 骨架環形緩衝
    run {
        val r = PoseRing()
        for (t in 0L..70_000L step 50) r.push(PoseFrame(t, 0, null))
        val s = r.snapshot()
        check("環形緩衝只留 60 秒、每秒最多 10 筆", s.first().t >= 10_000 && s.size in 595..605, "first=${s.first().t} size=${s.size}")
    }

    // ---- 事件 JSON
    run {
        val inc = Incident("X", "dev1", FallReason.LYING, 1000, 900, "王\"阿嬤\"\n82歲", "s6", 640, 480,
            listOf(PoseFrame(950, 10, listOf(0.1f to 0.2f))))
        inc.say("機器人", "您還好嗎？", 1001); inc.close(Outcome.ALERTED, 1100)
        val j = inc.toJson()
        check("事件 JSON 含必要欄位", listOf("\"schema\":\"neara.incident.v1\"", "\"lastWell\":900", "\"outcome\":\"ALERTED\"", "\\\"阿嬤\\\"\\n82").all { j.contains(it) }, j.take(160))
    }

    // ---- miIO 加解密自我一致
    run {
        val tok = MiioCodec.tokenFromHex("00112233445566778899aabbccddeeff")
        val c = MiioCodec(tok)
        val pkt = c.encode(byteArrayOf(1, 2, 3, 4), 12345, """{"id":1,"method":"get_status","params":[]}""")
        val d = c.decode(pkt)
        check("miIO 封包可自行解回", d.json == """{"id":1,"method":"get_status","params":[]}""" && d.stamp == 12345L)
        val bad = pkt.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }
        check("miIO 校驗碼錯誤會被擋下", runCatching { c.decode(bad) }.isFailure)
        check("hello 封包格式", MiioCodec.HELLO.size == 32 && MiioCodec.HELLO[0] == 0x21.toByte() && MiioCodec.HELLO[3] == 0x20.toByte())
    }

    run {
        val p = CallPlan(3, gapMs = 180_000)
        check("撥號：一開始撥第 1 位", p.due(0, false) == 0)
        check("撥號：3 分鐘內不撥下一位", p.due(60_000, false) == null)
        check("撥號：3 分鐘到撥第 2 位", p.due(180_000, false) == 1)
        check("撥號：有人接手就停", p.due(400_000, true) == null)
        check("撥號：沒接手繼續第 3 位", p.due(400_000, false) == 2)
        check("撥號：清單撥完就停", p.due(999_999, false) == null)
        check("撥號：空清單不撥", CallPlan(0).due(0, false) == null)
        check("接手台詞", ackLine("阿嬤", "大明").contains("大明已經收到通知"))
    }

    run {
        check("表情：警報是紅色表情", moodFor(CareState.ALERT) == Mood.ALARM)
        check("表情：詢問中是擔心表情", moodFor(CareState.CONFIRM) == Mood.WORRIED)
        check("按鈕：詢問中是「我沒事／我需要幫忙」", buttonsFor(CareState.CONFIRM) == (FaceButton.OK to FaceButton.HELP))
        check("按鈕：警報中是「打 119／我沒事了」", buttonsFor(CareState.ALERT) == (FaceButton.CALL_119 to FaceButton.OK_NOW))
        check("按鈕：平常是「聊天／我需要幫忙」", buttonsFor(CareState.MONITOR) == (FaceButton.CHAT to FaceButton.HELP))
        check("問候語：晚上說晚安", idleCaption("阿嬤", 20).startsWith("阿嬤，晚安"))
        check("每個狀態都有表情與按鈕", CareState.values().all { moodFor(it).name.isNotEmpty() && buttonsFor(it).first != buttonsFor(it).second })
    }

    activityTests()
    followTests()
    faceTests()
    assistantTests()
    s6SessionTests()
    incidentThreadTest()
    println(if (failures == 0) "ALL PASS" else "$failures FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}

// ---- 給 python 交叉驗證用的指令列模式
private fun miioEncode(a: Array<String>) {
    val c = MiioCodec(MiioCodec.tokenFromHex(a[1]))
    val did = MiioCodec.tokenFromHex(a[2].padEnd(32, '0')).copyOf(4)
    println(c.encode(did, a[3].toLong(), a[4]).joinToString("") { "%02x".format(it) })
}
private fun miioDecode(a: Array<String>) {
    val c = MiioCodec(MiioCodec.tokenFromHex(a[1]))
    val bytes = ByteArray(a[2].length / 2) { a[2].substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    val d = c.decode(bytes)
    println("${d.stamp}|${d.json}")
}
private fun miioClient(a: Array<String>) {
    val s6 = RoborockS6(MiioClient(a[1], MiioCodec.tokenFromHex(a[2]), port = a[3].toInt(), timeoutMs = 2000))
    println("status=" + s6.status())
    s6.pause()
    s6.remoteMove(RoborockS6.TURN_DEG_PER_SEC, 0.0, 500)
    s6.remoteMove(0.0, 0.5, 9000) // 應被限制成 0.15 m/s、3000 ms
    s6.dock()
    s6.findMe()
    println("CLIENT DONE")
}

// ---- 第 4 批：提醒、確認、來電辨認
private fun assistantTests() {
    // 台灣 2026-12-06 08:05（UTC 00:05）
    val t0 = 1796515500000L
    check("台灣日期", ReminderBook.taipeiDate(t0) == "2026-12-06", ReminderBook.taipeiDate(t0))
    check("台灣日期：跨午夜", ReminderBook.taipeiDate(t0 + 16 * 3600_000L) == "2026-12-07")
    check("台灣日期：閏年 2 月 29 日", ReminderBook.taipeiDate(1709136000000L) == "2024-02-29", ReminderBook.taipeiDate(1709136000000L))
    val pill = Reminder("r1", "吃藥", 8, 0, "daily")
    val doc = Reminder("r2", "看醫生", 14, 30, "once", "2026-12-07")
    var book = ReminderBook.add(emptyList(), pill)
    book = ReminderBook.add(book, doc)
    book = ReminderBook.add(book, pill.copy(id = "r3"))
    check("提醒：同內容同時間不重複", book.size == 2 && book.last().id == "r3")
    check("提醒：8:05 該提醒吃藥", ReminderBook.due(book, t0, emptyMap()).map { it.text } == listOf("吃藥"))
    check("提醒：今天提醒過就不再提醒", ReminderBook.due(book, t0, mapOf("r3" to "2026-12-06")).isEmpty())
    check("提醒：明天又會提醒", ReminderBook.due(book, t0 + 86_400_000L, mapOf("r3" to "2026-12-06")).size == 1)
    check("提醒：超過 30 分鐘就不補提醒", ReminderBook.due(book, t0 + 40 * 60_000L, emptyMap()).isEmpty())
    check("提醒：7:59 還不到", ReminderBook.due(book, t0 - 6 * 60_000L, emptyMap()).isEmpty())
    val docTime = t0 + 86_400_000L + (6 * 60 + 25) * 60_000L // 12/07 14:30
    check("提醒：一次性的只在那天", ReminderBook.due(book, docTime, emptyMap()).map { it.text } == listOf("看醫生") &&
        ReminderBook.due(book, docTime - 86_400_000L, emptyMap()).none { it.text == "看醫生" })
    check("提醒：一次性的提醒過就清掉", ReminderBook.cleanup(book, docTime, mapOf("r2" to "2026-12-07")).map { it.id } == listOf("r3"))
    check("提醒：過期的一次性提醒清掉", ReminderBook.cleanup(book, docTime + 86_400_000L, emptyMap()).map { it.id } == listOf("r3"))
    val (left, n) = ReminderBook.cancel(book, "藥")
    check("提醒：取消吃藥", n == 1 && left.map { it.text } == listOf("看醫生"))
    check("提醒：取消不存在的", ReminderBook.cancel(book, "散步").second == 0)
    check("提醒：最多 20 則", (1..25).fold(emptyList<Reminder>()) { b, i -> ReminderBook.add(b, Reminder("x$i", "事$i", 9, 0, "daily")) }.size == 20)
    check("提醒台詞", ReminderBook.line("阿嬤", pill) == "阿嬤，早上8點了，記得吃藥喔。")
    check("時間說法", ReminderBook.timeText(14, 30) == "下午2點30分" && ReminderBook.timeText(0, 0) == "凌晨12點" && ReminderBook.timeText(12, 0) == "下午12點")
    check("提醒 JSON", pill.toJson() == """{"id":"r1","text":"吃藥","hour":8,"minute":0,"repeat":"daily","date":null}""")

    check("確認：好", Confirm.parse("好啊") == YesNo.YES && Confirm.parse("要") == YesNo.YES && Confirm.parse("打吧") == YesNo.YES)
    check("確認：不要", Confirm.parse("不要") == YesNo.NO && Confirm.parse("先不用了") == YesNo.NO && Confirm.parse("不打了") == YesNo.NO)
    check("確認：聽不懂", Confirm.parse("今天天氣") == YesNo.UNKNOWN && Confirm.parse("") == YesNo.UNKNOWN)
    check("掛斷詞：要加喚醒詞", WakeWords.hangUpOnly("小安", WakeWords.DEFAULT_WAKE_TOKENS, null).let { it.contains("x iǎo ān g uà d iào @小安掛掉") && it.split("/").size == 4 })
    check("掛斷詞：模型不認得的拼音就略過", WakeWords.hangUpOnly("小安", WakeWords.DEFAULT_WAKE_TOKENS, setOf("x", "iǎo", "ān", "g", "uà", "d", "iào")) == "x iǎo ān g uà d iào @小安掛掉")
    check("確認：嗯／台語同意", Confirm.parse("嗯") == YesNo.YES && Confirm.parse("恩恩") == YesNo.YES && Confirm.parse("嘿") == YesNo.YES && Confirm.parse("好啦") == YesNo.YES)
    check("確認：台語不要", Confirm.parse("免啦") == YesNo.NO && Confirm.parse("毋免") == YesNo.NO)
    check("跌倒詢問：台語沒事", Replies.classify("無代誌") == Answer.OK && Replies.classify("袂痛啦") == Answer.OK)
    check("跌倒詢問：台語求救", Replies.classify("足痛") == Answer.HELP && Replies.classify("真艱苦") == Answer.HELP && Replies.classify("袂起來") == Answer.HELP)

    val cs = listOf(Contact("小美", "女兒", "0922333444"), Contact("大明", "兒子", "02-2345-6789"))
    check("來電：手機格式不同也認得", Phones.who("+886 922-333-444", cs)?.name == "小美")
    check("來電：市話", Phones.who("0223456789", cs)?.name == "大明")
    check("來電：陌生號碼", Phones.who("0911000111", cs) == null)
    check("來電：太短的號碼不亂配", !Phones.same("123", "123"))
    check("來電台詞：家人", Phones.ringLine("阿嬤", cs[0], "0922333444") == "阿嬤，小美打電話來了，要接嗎？")
    check("來電台詞：陌生", Phones.ringLine("阿嬤", null, "0911000111").contains("小心詐騙"))
    check("來電台詞：沒號碼", Phones.ringLine("阿嬤", null, null).contains("看不到號碼"))
}

// ---- S6 遙控模式：跟著人走時不要每個動作都進出（S6 每次進出都會用語音報）
private fun s6SessionTests() {
    val log = mutableListOf<String>()
    var now = 0L
    var failNextMove = false
    val s6 = RoborockS6({ m, _ ->
        if (m == "app_rc_move" && failNextMove) { failNextMove = false; throw MiioException("不在遙控模式") }
        log += m; "{}"
    }, { now })
    s6.remoteMove(60.0, 0.0, 100); now += 4_000
    s6.remoteMove(-60.0, 0.0, 100); now += 4_000
    s6.remoteMove(0.0, 0.1, 100)
    check("遙控：連續三個動作只進入遙控一次", log.count { it == "app_rc_start" } == 1 && log.count { it == "app_rc_move" } == 3 && "app_rc_end" !in log, log.toString())
    now += 10_000
    check("遙控：閒置 10 秒還不離開", !s6.endRcIfIdle() && "app_rc_end" !in log)
    now += 15_000
    check("遙控：閒置 20 秒以上才離開", s6.endRcIfIdle() && log.count { it == "app_rc_end" } == 1)
    s6.remoteMove(60.0, 0.0, 100)
    check("遙控：之後再動會重新進入", log.count { it == "app_rc_start" } == 2)
    failNextMove = true
    s6.remoteMove(60.0, 0.0, 100)
    check("遙控：S6 自己離開遙控時重新進入再試", log.count { it == "app_rc_start" } == 3 && log.last() == "app_rc_move")
    s6.pause()
    check("遙控：暫停前先離開遙控", log.takeLast(2) == listOf("app_rc_end", "app_pause"))

    // 連續送指令：2 秒的動作每 0.4 秒送一次（共 5 次），每次持續 0.6 秒、最後一次補剩下的
    val params = mutableListOf<String>(); var slept = 0L
    val s = RoborockS6({ m, p -> if (m == "app_rc_move") params += p; "{}" }, { 0L }, { slept += it })
    s.remoteMove(0.0, 0.15, 2000)
    val holds = params.map { Regex("\"duration\":(\\d+)").find(it)!!.groupValues[1].toInt() }
    check("遙控：2 秒前進分 5 次連續送", holds == listOf(600, 600, 600, 600, 400), holds.toString())
    check("遙控：總共等的時間＝動作時間＋進入 0.3 秒＋收尾 0.2 秒", slept == 2000L + 300 + 200, "$slept")
    check("遙控：每次 seqnum 遞增", params.map { Regex("\"seqnum\":(\\d+)").find(it)!!.groupValues[1].toInt() } == listOf(1, 2, 3, 4, 5))

    // 中斷：連續送到一半有人要它停（例如要開口問問題），下一段就不送了
    val ap = mutableListOf<String>(); lateinit var ab: RoborockS6
    ab = RoborockS6({ m, p -> if (m == "app_rc_move") ap += p; "{}" }, { 0L }, { ms -> if (ms == 400L && ap.size == 2) ab.requestAbort() })
    ab.remoteMove(0.0, 0.15, 3000)
    check("中斷：3 秒的動作送 2 段就停", ap.size == 2, "${ap.size}")
    ab.stopRc()
    check("中斷：停＝送 0 速度再離開遙控，之後可以再動", ap.size == 3 && ap.last().contains("\"velocity\":0.0") && run { ab.remoteMove(0.0, 0.1, 400); ap.size == 4 }, "${ap.size}")
    // 中斷不會被「停」清掉：別的執行緒要它停（requestAbort＋stopRc）時，還在跑的動作也要停下
    val ap2 = mutableListOf<String>(); lateinit var ab2: RoborockS6
    ab2 = RoborockS6({ m, p -> if (m == "app_rc_move") ap2 += p; "{}" }, { 0L }, { ms -> if (ms == 400L && ap2.size == 2) { ab2.requestAbort(); ab2.stopRc() } })
    ab2.remoteMove(0.0, 0.15, 3000)
    check("中斷：一邊跑一邊被停（停會送 0 速度），跑的那個也停下", ap2.count { !it.contains("\"velocity\":0.0") } == 2, "${ap2.size}")
    // 邊轉邊看：每段只送一個指令就回來（不等），停＝很短的 0 速度
    val dp = mutableListOf<String>(); var dslept = 0L
    val ds = RoborockS6({ m, p -> if (m == "app_rc_move") dp += p; "{}" }, { 0L }, { dslept += it })
    ds.driveStep(57.3, 0.0); ds.driveStep(0.0, 0.12); ds.driveStep(0.0, 0.0)
    check("邊轉邊看：每段一個指令、不等（只有進入遙控 0.3 秒）", dp.size == 3 && dslept == 300L, "$dp $dslept")
    check("邊轉邊看：57 度／秒＝omega 1.0、持續 0.6 秒", dp[0].contains("\"omega\":1.0") && dp[0].contains("\"duration\":600"), dp[0])
    check("邊轉邊看：停＝0 速度 0.1 秒", dp[2].contains("\"velocity\":0.0") && dp[2].contains("\"duration\":100"), dp[2])
}

// ---- 事件存檔時，鏡頭還在加骨架（不同執行緒）：不可以閃退
private fun incidentThreadTest() {
    val inc = Incident("NEARA-x-1", "dev", FallReason.LYING, 0L, null, "", "", 640, 480, emptyList())
    var stop = false
    val writer = Thread { var i = 0L; while (!stop && i < 4000) { inc.addPost(PoseFrame(i++, 80, null)); if (i % 10 == 0L) inc.say("機器人", "測試", i); if (i % 50 == 0L) Thread.yield() } }
    writer.start()
    var ok = true
    try { while (writer.isAlive) inc.toJson() } catch (e: ConcurrentModificationException) { ok = false }
    stop = true; writer.join()
    check("事件：一邊加骨架一邊存檔不會閃退", ok && inc.post.isNotEmpty())

    // ---- 喚醒詞（sherpa-onnx 拼音單位）
    check("喚醒詞：小安的拼音單位", WakeWords.tokensFromPinyin("xiǎo ān") == WakeWords.DEFAULT_WAKE_TOKENS, WakeWords.tokensFromPinyin("xiǎo ān"))
    check("喚醒詞：捲舌聲母、零聲母、y/w", WakeWords.tokensFromPinyin("zhāng shān ér wǒ yǒu") == "zh āng sh ān ér w ǒ y ǒu", WakeWords.tokensFromPinyin("zhāng shān ér wǒ yǒu"))
    check("喚醒詞：緊急詞跟 text2token 一樣", WakeWords.EMERGENCY.getValue("救護車") == WakeWords.tokensFromPinyin("jiù hù chē"))
    run {
        val known = setOf("x", "iǎo", "ān", "j", "iù", "m", "ìng", "d", "iē", "ǎo", "h", "t", "òng", "ù", "ch", "ē", "q", "ǐ", "b", "l", "ái", "āng", "w", "ǒ")
        val (kw, skipped) = WakeWords.keywords("小安", WakeWords.DEFAULT_WAKE_TOKENS, known)
        check("喚醒詞：關鍵詞字串", kw.startsWith("x iǎo ān @小安/j iù m ìng @救命") && kw.split("/").size == 6 && skipped.isEmpty() && "跌倒" !in kw, kw)
        val (kw2, sk2) = WakeWords.keywords("阿福", "zz ū", known)
        check("喚醒詞：不認得的拼音就跳過，緊急詞還在", sk2 == listOf("阿福") && kw2.split("/").size == 5, "$sk2")
    }
    check("喚醒詞：靈敏度高比較容易觸發", WakeWords.sensitivity("high").threshold < WakeWords.sensitivity("mid").threshold && WakeWords.sensitivity("low").threshold > WakeWords.sensitivity("mid").threshold)

    // ---- 遠距離收音（自動增益）
    run {
        fun tone(amp: Int) = ShortArray(1600) { (amp * kotlin.math.sin(it * 0.2)).toInt().toShort() }
        val g = AutoGain()
        var st = g.process(tone(300), 1600)
        repeat(30) { st = g.process(tone(300), 1600) }
        check("收音：遠處小聲會放大到上限附近", st.gain > 7.0 && st.outDb > st.rawDb + 15, "gain=${"%.2f".format(st.gain)} raw=${"%.1f".format(st.rawDb)} out=${"%.1f".format(st.outDb)}")
        val loud = tone(20000)
        val st2 = g.process(loud, 1600)
        check("收音：突然大聲不會爆音", loud.all { kotlin.math.abs(it.toInt()) <= 30000 } && st2.gain <= 1.51, "gain=${"%.2f".format(st2.gain)}")
        repeat(10) { g.process(tone(20000), 1600) }
        check("收音：大聲時不放大", g.gain < 1.2, "${g.gain}")
        val quiet = AutoGain(); repeat(5) { quiet.process(ShortArray(1600) { 5 }, 1600) }
        check("收音：幾乎沒聲音時不把雜音拉高", quiet.gain < 1.01, "${quiet.gain}")
        val off = AutoGain(); val buf = tone(300); val before = buf.copyOf(); val st3 = off.process(buf, 1600, enabled = false)
        check("收音：關掉放大時只量音量", buf.contentEquals(before) && st3.gain == 1.0)
        check("收音：音量換算", kotlin.math.abs(AutoGain.dbfs(32768.0)) < 0.01 && AutoGain.dbfs(0.0) == -90.0)
        val wr = WakeRow(1797258331204L, -42.3, 6.5, -26.0, "小安", "voice_recognition", true)
        check("收音：紀錄欄位數跟表頭一樣", wr.csv().split(",").size == WakeRow.HEADER.split(",").size)
    }

    // ---- 辨識紀錄
    val row = VisionRow(t = 1797258331204L, state = "MONITOR", poses = 1, bestPx = 0.4, torso = 0.25, deg = 12.0,
        visSh = 0.9f, visHip = 0.7f, plausible = true, segHead = 0.31, segBody = 0.55, segOk = true, segAgeMs = 120,
        verified = true, confirmed = false, target = false, activity = "站著", move = "TURN_L", moveMs = 800,
        search = 1, moving = false, skipped = "")
    val cols = row.csv().split(",")
    check("紀錄：欄位數跟表頭一樣", cols.size == VisionRow.HEADER.split(",").size, "${cols.size}")
    check("紀錄：台灣時間", VisionRow.isoTime(1797258331204L) == "2026-12-14 22:25:31.204", VisionRow.isoTime(1797258331204L))
    check("紀錄：跨年日期", VisionRow.day(1798732800000L) == "2027-01-01", VisionRow.day(1798732800000L))
    check("紀錄：空值留白、布林用 0/1", row.copy(bestPx = null, segOk = null).csv().split(",").let { it[3] == "" && it[11] == "" && it[13] == "1" })
    check("紀錄：有逗號的文字加引號", row.copy(skipped = "a,b").csv().contains(",\"a,b\","))
    val files = listOf("vision-2026-12-11.csv", "vision-2026-12-12.csv", "vision-2026-12-12-220501-search.jpg", "vision-2026-12-14.csv", "notes.txt")
    check("紀錄：只留 3 天", VisionLogRules.expired(files, "2026-12-14") == listOf("vision-2026-12-11.csv"), VisionLogRules.expired(files, "2026-12-14").toString())
    check("紀錄：跨月也算對", VisionLogRules.expired(listOf("vision-2026-11-29.csv", "vision-2026-11-30.csv"), "2026-12-02") == listOf("vision-2026-11-29.csv"))
    check("紀錄：確認是人改變要存圖", VisionLogRules.snapEvent(true, row) == "lost-confirm" && VisionLogRules.snapEvent(false, row.copy(confirmed = true)) == "confirmed")
    check("紀錄：第一次找人要存圖", VisionLogRules.snapEvent(false, row) == "search" && VisionLogRules.snapEvent(false, row.copy(search = 2)) == null)
    check("紀錄：看得到目標時轉頭不算找人", VisionLogRules.snapEvent(false, row.copy(target = true)) == null)
    run {
        val f = FollowPlanner(); var tt = 100_000L
        f.update(0.5, 0.25, false, tt); tt += 3500
        val m1 = f.update(null, null, false, tt)
        check("紀錄：找人次數看得到", m1 is FollowMove.Turn && f.searches == 1, "$m1 ${f.searches}")
    }
}
