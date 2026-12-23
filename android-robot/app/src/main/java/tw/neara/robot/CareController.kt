package tw.neara.robot

import android.graphics.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tw.neara.core.Activity
import tw.neara.core.MedianWindow
import tw.neara.core.RoborockS6
import tw.neara.core.bodySize
import tw.neara.core.shoulderWidth
import tw.neara.core.followSize
import tw.neara.core.poseQuality
import tw.neara.core.ankleY
import tw.neara.core.ActivityTracker
import tw.neara.core.Answer
import tw.neara.core.CareTrigger
import tw.neara.core.HourSummary
import tw.neara.core.CallPlan
import tw.neara.core.ackLine
import tw.neara.core.CareState
import tw.neara.core.DetectorConfig
import tw.neara.core.FallDetector
import tw.neara.core.FaceMatch
import tw.neara.core.FallMotion
import tw.neara.core.FallReason
import tw.neara.core.FrameRing
import tw.neara.core.FollowMove
import tw.neara.core.FollowPlanner
import tw.neara.core.torsoRatio
import tw.neara.core.followTarget
import tw.neara.core.FollowConfig
import tw.neara.core.FollowServo
import tw.neara.core.ServoConfig
import tw.neara.core.Drive
import tw.neara.core.MotionVerifier
import tw.neara.core.TargetLock
import tw.neara.core.ColorSig
import tw.neara.core.VisionRow
import tw.neara.core.Incident
import tw.neara.core.Lines
import tw.neara.core.Observation
import tw.neara.core.Outcome
import tw.neara.core.Pose
import tw.neara.core.PersonCheck
import tw.neara.core.PersonVerifier
import tw.neara.core.PoseFrame
import tw.neara.core.PoseRing
import tw.neara.core.Replies
import tw.neara.core.Confirm
import tw.neara.core.ReminderBook
import tw.neara.core.YesNo
import tw.neara.core.measure
import java.io.ByteArrayOutputStream
import java.util.Calendar

/** 畫面要顯示的東西（由 MainActivity 實作）。 */
interface CareUi {
    fun state(s: CareState)
    fun info(text: String)
    fun bubble(text: String?)
    fun alarm(show: Boolean, text: String = "")
    fun log(text: String)
    /** 用這支手機的 SIM 卡撥電話（開擴音）；回傳是否成功撥出。 */
    fun placeCall(name: String, phone: String): Boolean
    /** 這支手機現在能不能打一般電話（有 SIM 卡、而且有連上電信網路）。 */
    fun canPhoneCall(): Boolean = true
    /** 打視訊給有裝家屬 App 的家人（不用電話卡）。to＝家人的帳號 ID。 */
    fun videoCallFamily(name: String, to: String) {}
    /** 後端告訴我們有沒有家人綁定（沒有的話畫面顯示配對碼）。 */
    fun paired(yes: Boolean) {}
    /** 即時語音要用麥克風（true）／用完了（false）：離線喚醒詞要讓出麥克風。 */
    fun micBusy(busy: Boolean) {}
    /** 聽到名字：馬上給一個提示音。 */
    fun wakeHeard() {}
    /** 要撥 119 前倒數：畫面出現大按鈕「取消」，sec 秒內沒按回傳 true（撥），按了回傳 false。 */
    suspend fun ambulanceCountdown(sec: Int): Boolean = true
}

/**
 * 照護流程總控（提案 4.4 狀態機）：
 * MONITOR →（跌倒）→ NAVIGATE 前往 → CONFIRM 詢問 → 沒事：CANCELLED → COOLDOWN
 *                                                  → 求救／沒回應：ALERT（通知家屬與守護中心）→ 解除 → COOLDOWN
 * 平常安靜：只有看懂狀況、真的需要時才開口（ActivityTracker：早上第一次見面、白天久坐不動、半夜走動、白天很久沒看到）。
 * 長輩按「聊天」才聊天；聊天中偵測到跌倒或聽到緊急詞，立刻中斷聊天改走跌倒流程。
 * 跌倒是否成立、要不要警報，一律用規則判斷，不交給 AI。
 */
class CareController(
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val voice: Voice,
    private val cloud: Cloud,
    private val ui: CareUi,
    private val health: HealthSync,
    private val snapshot: () -> Bitmap?,
) {
    var chassis: Chassis = NoChassis()
    /** 實際用的是前鏡頭（畫面左右相反）。設定要前鏡頭但手機沒有時，會改用後鏡頭。 */
    @Volatile var frontCamera = prefs.useFrontCamera
    private val detector = FallDetector()
    private val ring = PoseRing()
    private val alarmSound = AlarmSound()
    /** 看懂長輩在做什麼、什麼時候需要關心。 */
    private val tracker = ActivityTracker(startMs = System.currentTimeMillis())
    /** 跟著長輩轉向、靠近（有底盤時）。 */
    private val follower = FollowPlanner()   // 看不到人時「找人」（每次轉一點，最多一圈）
    private val servo = FollowServo()        // 看得到人時「邊轉邊看」
    private val sizeFilter = MedianWindow(600) // 遠近取最近 0.6 秒中間值（1 秒會慢約半秒）
    private var lastSeenAt = 0L
    @Volatile private var driving = false    // 邊轉邊看正在動
    @Volatile private var searchTurning = false // 找人的轉動正在進行（看到人可以中斷）
    // ---- 確認中拍不全：換位置再看一次（主動感知）
    private val qualityRing = ArrayDeque<Pair<Long, Int>>() // 最近幾秒每張畫面「拍得多完整」（0＝沒看到人）
    @Volatile private var activeLooking = false
    private var activeLookDone = false               // 這次疑似跌倒已經換過位置了
    private var lastDriveAt = 0L
    private val motion = MotionVerifier()     // 遠處的人用「會動」確認是人
    private val lock = TargetLock()           // 只跟某一個人：人臉鎖定＋衣服顏色
    private var lastPoses: List<Pose> = emptyList()
    private var lastLockLog = 0L
    private var lockSim: Double? = null
    private var motionLogged = false
    private var lastNotPersonSnap = 0L
    @Volatile private var moving = false
    /** 提醒（吃藥、看醫生…），存在這支手機。 */
    val reminders = ReminderStore(prefs)
    /** 還沒上傳成功的每小時活動摘要。 */
    private val pendingHours = mutableListOf<HourSummary>()
    /** 最近認出的人（人臉辨識；家屬同意後才有）。 */
    private var recognized: String? = null
    private var recognizedAt = 0L
    private var lastStrangerLog = 0L

    /** 現在的活動（給維護面板與心跳）。 */
    val activity: Activity get() = tracker.activity

    var state = CareState.IDLE; private set
    private var cooldownUntil = 0L
    /** 長輩說「沒事」或警報解除後：要先看到人站／坐起來，才會再判定跌倒（最多等 10 分鐘），避免同一次躺著一直重複警報。 */
    private var waitUpright = false
    private var waitUprightUntil = 0L
    private var lastChatAt = 0L
    private var chatJob: Job? = null
    private var incident: Incident? = null
    private val collecting = mutableListOf<Incident>()
    private var frameW = 0
    private var frameH = 0
    private var callPlan: CallPlan? = null
    private var callList: List<Pair<String, String>> = emptyList()
    private var ackedBy: String? = null
    /** 警報中長輩最後一次有反應（說話、按按鈕）的時間；60 秒都沒反應就自動通報 119。 */
    @Volatile private var elderLastResponse = 0L
    /** 長輩說了沒事：不自動通報。 */
    @Volatile private var elderSaidOk = false
    /** 長輩在詢問時直接按了畫面上的「我沒事」或「我需要幫忙」。 */
    @Volatile private var buttonAnswer: Answer? = null
    /** 長輩上次真的有跟機器人說話的時間（回報給家屬 App 的「上次聊天」）。 */
    private var lastTalkAt = 0L

    private val name get() = prefs.elderName.ifBlank { "您" }
    private fun now() = System.currentTimeMillis()

    private fun setState(s: CareState) {
        val before = state
        state = s; ui.state(s)
        // 要開口問問題、聽長輩說話：馬上中斷正在做的動作，S6 停下並離開遙控（S6 會在開口前報一次「遙控結束」），問完才恢復跟隨
        // 警報（響警報、陪長輩說話）也一樣：底座停下、離開遙控，安靜才聽得到彼此
        if (s in setOf(CareState.CHAT, CareState.CONFIRM, CareState.ALERT) && before != s && chassis !is NoChassis) {
            servo.reset(); driving = false; searchTurning = false
            scope.launch { runCatching { chassis.halt() } }
        }
    }

    fun start() {
        detector.cfg = DetectorConfig(confirmSec = prefs.confirmSec.toDouble(), requireFastFall = prefs.requireFastFall)
        setState(CareState.MONITOR)
        scope.launch { heartbeatLoop() } // 開機不說話：平常安靜，需要時才開口
        scope.launch { reminderLoop() }
    }

    // ---------------------------------------------------------------- 提醒
    /** 每 20 秒看一次有沒有到時間的提醒；機器人在忙（跌倒詢問、警報、通話）就晚一點再提醒（最多晚 30 分鐘）。 */
    private suspend fun reminderLoop() {
        while (scope.isActive) {
            delay(20_000)
            val t = now()
            val due = ReminderBook.due(reminders.all(), t, reminders.fired())
            if (due.isEmpty()) continue
            if (state !in setOf(CareState.MONITOR, CareState.COOLDOWN) || inCall) continue
            for (r in due) {
                reminders.markFired(r.id, ReminderBook.taipeiDate(t))
                val line = ReminderBook.line(name, r)
                ui.log("提醒：${r.text}")
                ui.bubble(line); voice.speak(line)
                scope.launch { delay(60_000); if (state == CareState.MONITOR) ui.bubble(null) } // 字幕留一分鐘
            }
            reminders.cleanup(t)
        }
    }

    // ---------------------------------------------------------------- 問「要不要」
    /** 說一句問題，聽長輩回答好或不要；聽不懂再問一次，還是聽不懂就當作不要（不會擅自打電話、傳訊息）。 */
    suspend fun askYesNo(question: String, sec: Int = 7): YesNo {
        for (i in 0 until 2) {
            val line = if (i == 0) question else "請跟我說「好」或「不要」。"
            ui.bubble(line); voice.speak(line)
            ui.info("聆聽中（好／不要）…")
            val yn = Confirm.parse(voice.listen(sec, earlyStop = true).text)
            if (yn != YesNo.UNKNOWN) return yn
        }
        return YesNo.UNKNOWN
    }

    /** 有電話打來：聊天中就先停下來。回傳現在適不適合問長輩要不要接（跌倒詢問、警報中不問）。 */
    fun interruptForPhone(): Boolean {
        if (state == CareState.CHAT) { chatJob?.cancel(); voice.cancelListening(); voice.stopSpeaking(); endChat() }
        return state in setOf(CareState.MONITOR, CareState.COOLDOWN, CareState.SUSPECT)
    }

    /** 警報中（家人打來時直接接起來開擴音，讓家人跟長輩說話）。 */
    val inAlert: Boolean get() = state == CareState.ALERT

    // ---------------------------------------------------------------- 每一幀
    /** 由相機執行緒呼叫，切回主執行緒處理。 */
    fun onPoses(poses: List<Pose>, w: Int, h: Int) {
        scope.launch(Dispatchers.Main) { handleFrame(poses, w, h) }
    }

    private fun handleFrame(poses: List<Pose>, w: Int, h: Int) {
        if (state == CareState.IDLE) return
        val t = now()
        frameW = w; frameH = h
        val aspect = w.toDouble() / h
        recordPose(poses, t, aspect)
        verifyPerson(poses, aspect, t)
        val person = poses.firstOrNull { measure(it, aspect, detector.cfg.minVisibility) != null } // 跟跌倒偵測同一個門檻（60%）
        tracker.update(person, aspect, t).forEach { onTrigger(it) }
        // 跟隨只跟「已確認是人」的對象（看得很清楚、比例像人、分割模型也確認過），避免對著東西轉
        lastPoses = poses
        val target = if (lock.active && prefs.followName != "-") lockedTarget(poses, aspect, t) else if (detector.confirmed) followTarget(poses) else null
        decision = ""; decisionMs = null; decisionSkip = ""
        // 畫面裡有像人的骨架（還沒確認是人）：找人時先停下等確認，不繼續轉
        val candidate = target == null && poses.any { p -> measure(p, aspect, detector.cfg.minVisibility) != null && PersonCheck.plausible(p, aspect, detector.cfg.minVisibility) }
        follow(target, aspect, t, candidate)
        // 拍得多完整：取最完整的那副骨架
        qualityRing.addLast(t to (poses.maxOfOrNull { poseQuality(it) } ?: 0))
        while (qualityRing.isNotEmpty() && t - qualityRing.first().first > 3000) qualityRing.removeFirst()
        if (state == CareState.MONITOR) activeLookDone = false
        if (state == CareState.SUSPECT && !activeLookDone && !activeLooking && canMoveChassis() && lookTooPoor(t)) startActiveLook()
        vision?.let { logVision(it, poses, aspect, t, target != null) }
        calibrate(poses, aspect, t)
        // 疑似跌倒後人不見：底座能動就先轉身找（最多 25 秒），找到躺著馬上問；底座不能動（暫停、沒有底座）就照舊 3 秒後用聲音問
        val canSearch = prefs.follow && chassis !is NoChassis && !prefs.chassisPaused
        val vanishWant = if (canSearch) VANISH_SEARCH_SEC else 3.0
        if (detector.cfg.vanishSec != vanishWant) detector.cfg = detector.cfg.copy(vanishSec = vanishWant)
        if (waitUpright && t > waitUprightUntil) waitUpright = false
        val armed = state in setOf(CareState.MONITOR, CareState.SUSPECT, CareState.CHAT) && t > cooldownUntil && !waitUpright
        when (val o = detector.update(poses, t, aspect, armed)) {
            is Observation.Fall -> fall(o.px, o.reason)
            is Observation.Suspect -> { if (state == CareState.MONITOR) setState(CareState.SUSPECT); ui.info("疑似跌倒，確認中 %.1f / %.0f 秒".format(o.held, o.need)) }
            is Observation.VanishWaiting -> { backToMonitor(); ui.info("疑似跌倒後看不到人，找人中 %.1f / %.0f 秒".format(o.gone, o.need)) } // 回到監測才會轉身找人
            is Observation.LyingSlow -> ui.info("躺平，但不是快速倒下")
            is Observation.Leaning -> { backToMonitor(); ui.info("傾斜中（軀幹 %.0f°）".format(o.deg)) }
            is Observation.Upright -> { if (t > cooldownUntil) waitUpright = false; backToMonitor(); ui.info("${tracker.activity.label}（軀幹 %.0f°，%d 人）".format(o.deg, o.persons) + if (detector.confirmed) "" else "・確認是不是人中") }
            Observation.NoPerson -> { backToMonitor(); if (state == CareState.MONITOR) ui.info("畫面中沒有偵測到人") } // 疑似跌倒中人不見了：別卡在「確認中」，回去找人
            is Observation.Unconfirmed -> { backToMonitor(); ui.info("看到像人的形狀，還沒確認是人（要先看到站著或坐著 2 秒），不判斷跌倒") }
        }
    }

    /** 平常（監測、冷卻、聊天）跟著長輩轉向、靠近；跌倒詢問與警報時不動，交給跌倒流程。 */
    private fun follow(person: Pose?, aspect: Double, t: Long, candidate: Boolean = false) {
        if (!prefs.follow || chassis is NoChassis || inCall || prefs.chassisPaused) return
        val far = prefs.followTorsoPct.coerceIn(5, 60) / 100.0
        val back = prefs.followBackUp
        if (follower.cfg.farTorso != far || follower.cfg.backEnabled != back)
            follower.cfg = FollowConfig(farTorso = far, nearTorso = maxOf(far + 0.1, 0.3), backTorso = maxOf(far + 0.15, 0.40), backEnabled = back)
        // 聊天中底盤不動：輪子的聲音離麥克風太近，會蓋過長輩說話
        if (activeLooking) return // 正在換位置再看一次：別的動作先停
        // 疑似跌倒確認中：只轉向對準（讓躺著的人整個進畫面、看得清楚），不前後動
        if (state !in setOf(CareState.MONITOR, CareState.COOLDOWN, CareState.SUSPECT)) { follower.pause(t); servo.reset(); driving = false; return } // 邊轉邊看每段只動 0.6 秒，不送就會自己停
        val m = person?.let { measure(it, aspect, 0.3f) }
        val torso = person?.let { torsoRatio(it) }
        val lying = tracker.activity == Activity.LYING
        // 前進／後退看肩寬（2026-12-21 實測：1 公尺 0.174、1.5 公尺 0.131、2 公尺 0.128、3 公尺 0.121）
        // 預設：< 0.125 往前、到 0.15 停（約 1.3 公尺）；> 0.21 往後（約 0.8 公尺內）、退到 0.18 停
        val sf = prefs.followShoulderPermil.coerceIn(80, 250) / 1000.0
        if (servo.cfg.far != sf || servo.cfg.backEnabled != back)
            servo.cfg = ServoConfig(far = sf, farStop = sf + 0.025, back = sf + 0.085, backStop = sf + 0.055, backEnabled = back)
        if (m != null) {
            // 看得到人：邊轉邊看（每 0.3 秒用最新的位置決定這一小段怎麼動）
            lastSeenAt = t
            follower.update(m.hipX, torso, lying, t) // 只用來記「什麼時候還看得到人」，它的動作不執行
            // 遠近：平常看肩寬，側身時改用「軀幹 ÷ 1.46」（見 followSize），
            // 取最近 0.6 秒中間值，單張畫面忽大忽小不會帶著底盤前後晃；都看不清楚＝不知道遠近，只轉向、不前後動
            val size = person?.let { followSize(it, aspect) }?.let { sizeFilter.add(t, it) }
            lastSizeF = size
            val d = servo.update(m.hipX, size, lying, t)
            servoStep(if (state == CareState.SUSPECT) d.copy(velocity = 0.0) else d, t)
            return
        }
        // 人一閃而過沒抓到：0.7 秒內先當作還在，不送「停」（正在送的那一小段 0.4 秒後自己會停）
        if (t - lastSeenAt < LOST_GRACE_MS) return
        sizeFilter.reset()
        if (driving) { servoStep(Drive.STOP, t); servo.reset() } // 轉到一半人不見了：馬上停
        // 找人轉到一半看到像人的骨架：馬上停，不把這一下轉完
        if (candidate && searchTurning) { searchTurning = false; scope.launch { runCatching { chassis.halt() } }; ui.log("找人：看到像人的骨架，先停下確認") }
        val move = follower.update(null, null, lying, t, candidate) ?: return // 看不到人：照舊「找人」
        decision = when (move) { is FollowMove.Turn -> "TURN_${move.side}"; is FollowMove.Forward -> "FWD"; is FollowMove.Backward -> "BACK" }
        decisionMs = when (move) { is FollowMove.Turn -> move.ms; is FollowMove.Forward -> move.ms; is FollowMove.Backward -> move.ms }
        if (moving) { decisionSkip = "busy"; return }
        moving = true
        cameraMoving(decisionMs ?: 0)
        scope.launch {
            try {
                android.util.Log.i(TAG, "跟隨動作：$move")
                when (move) {
                    is FollowMove.Turn -> dirFor(if (move.side == 'L') 0.0 else 1.0)?.let { searchTurning = true; chassis.turn(it, move.ms) }
                    is FollowMove.Forward -> chassis.forward(move.ms)
                    is FollowMove.Backward -> chassis.backward(move.ms)
                }
            } catch (e: Exception) {
                ui.log("跟隨移動失敗：${e.message}")
            } finally { moving = false; searchTurning = false }
        }
    }

    /** 送出邊轉邊看的一小段（每次約 0.6 秒，0.4 秒後用新的位置再送下一段）；停的時候只送一次「停」。 */
    private fun servoStep(d: Drive, t: Long) {
        if (d.still && !driving) return
        if (!d.still && t - lastDriveAt < DRIVE_EVERY_MS) return
        if (moving) { decisionSkip = "busy"; return }
        // 正＝往人在「畫面」左邊的方向轉；畫面左右跟機器人左右對調時（swapLR）反過來
        val rot = if (prefs.swapLR) -d.rot else d.rot
        decision = if (d.still) "STOP" else "SERVO"
        decisionMs = (rot.toInt())
        decisionSkip = if (d.velocity != 0.0) "v=%.2f".format(d.velocity) else ""
        driving = !d.still
        lastDriveAt = t
        servo.sent(t, d.rot, if (d.still) 0 else RoborockS6.SERVO_HOLD_MS) // 延遲補償要知道送了什麼（畫面座標的方向）
        if (!d.still) cameraMoving(800)
        moving = true
        scope.launch {
            try {
                val r = chassis.drive(rot, d.velocity)
                // 診斷：底盤回的不是 ok、或剛重新進入遙控，記下來（最多每 3 秒一次）
                if (r != null && (!r.contains("ok") || r.contains("遙控")) && now() - lastDriveNote > 3000) { lastDriveNote = now(); ui.log("邊轉邊看：$r") }
            }
            catch (e: Exception) { ui.log("跟隨移動失敗：${e.message}"); driving = false; servo.reset() }
            finally { moving = false }
        }
    }

    private var lastDriveNote = 0L
    private var lastSizeF: Double? = null

    // ---------------------------------------------------------------- 距離校正
    // 長輩站在某個距離不動，按一下記 5 秒：記下軀幹、肩寬、腳踝高度的中間值，用來決定前進／後退的門檻
    private var calibUntil = 0L
    private var calibNo = 0
    private val calibRows = mutableListOf<DoubleArray>()
    fun startCalibration() { calibNo++; calibRows.clear(); calibUntil = now() + 5000; ui.log("距離校正 #$calibNo：開始記 5 秒，請站著不動"); ui.bubble("距離校正 #$calibNo：記錄中，請站著不動 5 秒…") }
    private fun calibrate(poses: List<Pose>, aspect: Double, t: Long) {
        if (calibUntil == 0L) return
        val best = poses.maxByOrNull { shoulderWidth(it, aspect) ?: 0.0 }
        if (best != null) calibRows += doubleArrayOf(torsoRatio(best, 0.3f) ?: -1.0, shoulderWidth(best, aspect) ?: -1.0, ankleY(best) ?: -1.0, bodySize(best, aspect) ?: -1.0)
        if (t < calibUntil) return
        calibUntil = 0L
        fun med(i: Int): String { val v = calibRows.map { it[i] }.filter { it >= 0 }.sorted(); return if (v.isEmpty()) "看不到" else "%.3f（%d 張）".format(v[v.size / 2], v.size) }
        fun spread(i: Int): String { val v = calibRows.map { it[i] }.filter { it >= 0 }.sorted(); return if (v.size < 4) "" else "，範圍 %.3f–%.3f".format(v[v.size / 10], v[v.size * 9 / 10]) }
        ui.bubble("距離校正 #$calibNo 完成（肩寬 ${med(1)}）")
        ui.log("距離校正 #$calibNo 結果：軀幹 ${med(0)}${spread(0)}｜肩寬 ${med(1)}${spread(1)}｜腳踝高度 ${med(2)}${spread(2)}｜目前用的大小 ${med(3)}${spread(3)}")
    }

    /** 底盤要動 ms 毫秒：動的時候和停下後 2 秒，跌倒偵測不算「往下掉／消失」（畫面會晃、人會被轉出畫面）。 */
    fun cameraMoving(ms: Int) { detector.cameraMoving(now() + ms + 2000) }

    // ---------------------------------------------------------------- 辨識紀錄（除錯用）
    /** MainActivity 依設定頁開關給；null＝不記。 */
    var vision: VisionRecorder? = null
    private var decision = ""
    private var decisionMs: Int? = null
    private var decisionSkip = ""
    private var lastSeg: PersonSegmenter.Result? = null
    private var lastSegAt = 0L

    private fun logVision(rec: VisionRecorder, poses: List<Pose>, aspect: Double, t: Long, hasTarget: Boolean) {
        val best = poses.maxByOrNull { torsoRatio(it, 0.3f) ?: 0.0 }
        val m = best?.let { measure(it, aspect, 0.3f) }
        fun minVis(a: Int, b: Int) = best?.takeIf { it.size > b }?.let { minOf(it[a].visibility, it[b].visibility) }
        val seg = lastSeg
        val row = VisionRow(
            t = t, state = state.name, poses = poses.size,
            bestPx = m?.hipX, torso = best?.let { torsoRatio(it, 0.3f) }, deg = m?.deg,
            visSh = minVis(11, 12), visHip = minVis(23, 24),
            plausible = best?.let { PersonCheck.plausible(it, aspect, detector.cfg.minVisibility) },
            segHead = seg?.head, segBody = seg?.body, segOk = seg?.ok, segAgeMs = seg?.let { t - lastSegAt },
            verified = verifier.verified(t), confirmed = detector.confirmed, target = hasTarget,
            activity = tracker.activity.label, move = decision, moveMs = decisionMs,
            search = follower.searches, moving = moving, skipped = decisionSkip,
            shW = best?.let { shoulderWidth(it, aspect) }, ankY = best?.let { ankleY(it) }, sizeF = lastSizeF,
        )
        rec.record(row, poses, snapshot)
    }

    // ---------------------------------------------------------------- 確認是不是人（分割模型）
    /** MainActivity 給的分割模型；null＝模型沒載入，照舊只用骨架判斷。 */
    var segmenter: PersonSegmenter? = null
    private val verifier = PersonVerifier()
    @Volatile private var verifyBusy = false
    private var lastVerifyAt = 0L

    /**
     * 還沒確認是人的時候，每 0.4 秒拿一個「站著或坐著、比例像人」的骨架，裁下那塊畫面給分割模型看。
     * 最近 3 次有 2 次通過，跌倒偵測才會把它當成人（detector.verifiedPerson）。確認之後就不再跑。
     */
    private fun verifyPerson(poses: List<Pose>, aspect: Double, t: Long) {
        val seg = segmenter ?: run { detector.verifiedPerson = true; return }
        if (detector.confirmed) { verifier.reset(); motion.reset(); motionLogged = false; return }
        val cand = poses.filter { p ->
            val m = measure(p, aspect, detector.cfg.minVisibility)
            m != null && m.fallDeg < detector.cfg.uprightDeg && PersonCheck.plausible(p, aspect, detector.cfg.minVisibility)
        }.maxByOrNull { torsoRatio(it) ?: 0.0 }
        // 遠處的人：分割模型看不清楚，改看 10 秒內有沒有自然的動作（機器人自己在動時不算）
        if (cand != null) motion.add(cand, t, driving || moving)
        val byMotion = motion.verified(t, cand?.let { torsoRatio(it) })
        if (byMotion && !motionLogged) { motionLogged = true; ui.log("遠處的人：看到自然的動作，確認是人") }
        detector.verifiedPerson = verifier.verified(t) || byMotion
        if (cand == null || verifyBusy || t - lastVerifyAt < 400) return
        val frame = snapshot() ?: return
        verifyBusy = true; lastVerifyAt = t
        scope.launch(Dispatchers.Default) {
            val r = runCatching { seg.check(frame, cand) }.onFailure { android.util.Log.w(TAG, "人像確認失敗：${it.message}") }.getOrNull()
            withContext(Dispatchers.Main) {
                if (r != null) {
                    lastSeg = r; lastSegAt = now()
                    verifier.record(r.ok, now())
                    // 不像人：每 30 秒最多存一張小圖（畫出它把哪裡當成人），看它到底把什麼當成人
                    if (!r.ok && now() - lastNotPersonSnap > 30_000) vision?.let { v ->
                        lastNotPersonSnap = now()
                        v.snapNotPerson(now(), frame, cand, r.head, r.body)
                    }
                    android.util.Log.i(TAG, "人像確認：${if (r.ok) "是人" else "不像人"}（頭部頭髮或臉 %.0f%%、身體衣服或皮膚 %.0f%%）".format(r.head * 100, r.body * 100))
                }
                verifyBusy = false
            }
        }
    }

    private fun canMoveChassis() = prefs.follow && chassis !is NoChassis && !prefs.chassisPaused && !inCall

    /** 最近 1 秒拍得不好：平均看清楚的關節點不到 18 個，或一半以上的畫面沒看到人。 */
    private fun avgQuality(t: Long, windowMs: Long): Pair<Double, Double>? {
        val w = qualityRing.filter { t - it.first <= windowMs }
        if (w.size < 3) return null
        return w.map { it.second }.average() to w.count { it.second > 0 }.toDouble() / w.size
    }
    private fun lookTooPoor(t: Long): Boolean {
        val (q, present) = avgQuality(t, 1000) ?: return false
        return q < LOOK_POOR_Q || present < 0.5
    }

    /**
     * 確認中拍不全：先後退約 30 公分看看；拍得比較完整就留在那裡；
     * 沒比較好 → 回原位，人看起來不是很近才往前最多 20 公分試；也沒比較好 → 回原位。（實機 12/22 使用者決定）
     */
    private fun startActiveLook() {
        activeLooking = true; activeLookDone = true
        servo.reset(); driving = false
        scope.launch {
            try {
                val q0 = avgQuality(now(), 1000)?.first ?: 0.0
                ui.log("確認中拍不全（看清楚 %.0f 點）：後退一點再看".format(q0))
                runCatching { chassis.halt() }
                cameraMoving(BACK_MS); runCatching { chassis.backward(BACK_MS) }
                delay(LOOK_SETTLE_MS)
                val q1 = avgQuality(now(), LOOK_SETTLE_MS - 300)?.first ?: 0.0
                if (q1 >= q0 + LOOK_BETTER) { ui.log("後退後看得比較清楚（%.0f → %.0f 點），留在這裡".format(q0, q1)); return@launch }
                cameraMoving(BACK_RETURN_MS); runCatching { chassis.forward(BACK_RETURN_MS) } // 回原位
                val near = lastPoses.any { p -> p.count { it.visibility >= 0.5f && (it.y > 0.97f || it.x < 0.03f || it.x > 0.97f) } >= 4 }
                if (near) { ui.log("後退沒比較清楚（%.0f → %.0f 點）；人很近，不往前".format(q0, q1)); return@launch }
                delay(LOOK_SETTLE_MS)
                val qBase = avgQuality(now(), LOOK_SETTLE_MS - 300)?.first ?: q0
                cameraMoving(FWD_MS); runCatching { chassis.forward(FWD_MS) }
                delay(LOOK_SETTLE_MS)
                val q2 = avgQuality(now(), LOOK_SETTLE_MS - 300)?.first ?: 0.0
                if (q2 >= qBase + LOOK_BETTER) { ui.log("往前 20 公分看得比較清楚（%.0f → %.0f 點），留在這裡".format(qBase, q2)); return@launch }
                ui.log("往前也沒比較清楚（%.0f → %.0f 點），回原位".format(qBase, q2))
                cameraMoving(FWD_BACK_MS); runCatching { chassis.backward(FWD_BACK_MS) }
            } finally { activeLooking = false }
        }
    }

    private fun backToMonitor() { if (state == CareState.SUSPECT) setState(CareState.MONITOR) }

    /** 跌倒前的小張畫面（只在記憶體，6 秒內一直覆蓋）：事件發生時給 AI 看環境推測跌倒原因，看完就丟。 */
    private val frameRing = FrameRing()
    @Volatile private var frameBusy = false

    private fun keepFrame(t: Long) {
        if (frameBusy || !frameRing.due(t)) return
        val b = snapshot() ?: return
        frameBusy = true
        scope.launch(Dispatchers.Default) {
            runCatching { frameRing.push(t, smallJpeg(b)) }
            frameBusy = false
        }
    }

    private fun smallJpeg(b: Bitmap): ByteArray {
        val scale = 480f / maxOf(b.width, b.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true) else b
        return ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 60, it) }.toByteArray()
    }

    /**
     * 推測跌倒原因：等事件後 16 秒（倒下後的骨架也收到一些），用骨架找出跌倒過程；
     * 有拍到才把跌倒前後幾張畫面＋線索送後端給 AI 看，結果存在事件上（事件報告「可能原因」、每月統計）。
     */
    private suspend fun analyzeCause(inc: Incident, frames: List<Pair<Long, ByteArray>>) {
        delay(16_000)
        val cues = withContext(Dispatchers.Default) { FallMotion.analyze(inc.pre + inc.post) }
        if (cues == null) { ui.log("跌倒原因：沒拍到跌倒過程，不分析"); return }
        val imgs = FrameRing.pick(frames, cues.fallStart, cues.fallAt).map { android.util.Base64.encodeToString(it.second, android.util.Base64.NO_WRAP) }
        val r = cloud.fallCause(inc.id, cues.toJson(), imgs)
        val c = r?.optJSONObject("cause")
        ui.log(if (c != null) "跌倒原因：${c.optString("summary")}（把握程度：${c.optString("confidenceLabel")}）" else "跌倒原因：送不出去（${cloud.lastError}）；骨架推測＝${FallMotion.CATEGORIES[cues.guess]}")
    }

    private fun recordPose(poses: List<Pose>, t: Long, aspect: Double) {
        keepFrame(t)
        val best = poses.maxByOrNull { measure(it, aspect, 0.3f)?.deg ?: -1.0 }
        val m = best?.let { measure(it, aspect, 0.3f) }
        val f = PoseFrame(t, m?.deg?.toInt(), if (m != null) best.map { it.x to it.y } else null)
        if (!ring.push(f)) return
        val iter = collecting.iterator()
        while (iter.hasNext()) {
            val inc = iter.next()
            if (t - inc.startMs <= Incident.POST_MS) inc.addPost(f)
            else { iter.remove(); scope.launch { cloud.saveIncident(inc, null, false) } } // 事件後 120 秒骨架收齊再更新一次
        }
    }

    // ---------------------------------------------------------------- 跌倒流程
    fun testFall() = fall(detector.lastPx, FallReason.TEST)

    /** 家屬 App「模擬跌倒（展示）」：同一個指令（推播＋心跳）只做一次。 */
    private var lastDemoAt = 0L
    fun demoFall(at: Long) {
        if (at <= lastDemoAt) return
        lastDemoAt = at
        ui.log("家屬 App 送來「模擬跌倒（展示）」")
        fall(detector.lastPx, FallReason.DEMO)
    }

    private fun dirFor(px: Double): Char? {
        var d = when { px < 0.4 -> 'L'; px > 0.6 -> 'R'; else -> null }
        // 分析用的畫面沒有鏡像：人在畫面左邊＝在機器人左邊（2026-12-06 實測：之前前鏡頭多對調一次，轉反了）
        if (prefs.swapLR && d != null) d = if (d == 'L') 'R' else 'L'
        return d
    }

    private fun fall(px: Double, reason: FallReason) {
        if (state in setOf(CareState.NAVIGATE, CareState.CONFIRM, CareState.ALERT)) return
        buttonAnswer = null
        follower.pause(now())
        chatJob?.cancel(); voice.cancelListening(); voice.stopSpeaking(); ui.bubble(null)
        scope.launch { fallFlow(px, reason) }
    }

    private suspend fun fallFlow(px: Double, reason: FallReason) {
        setState(CareState.NAVIGATE)
        ui.log(reason.label)
        val t = now()
        val inc = Incident(Incident.newId(prefs.deviceId, t), prefs.deviceId, reason, t,
            detector.lastWellMs.takeIf { it > 0 }, prefs.profile, chassis.name, frameW, frameH, ring.snapshot())
        inc.test = reason.isTest(prefs.chassisPaused && !prefs.demoMode) // 展示模式：底座不動，但鏡頭偵測的跌倒照常通知； 模擬跌倒、暫停中鏡頭偵測的跌倒：照樣記錄，不通知家人；長輩自己求救一律通知
        val jpeg = withContext(Dispatchers.Default) { snapshot()?.let { jpegOf(it) } }
        incident = inc; collecting += inc
        val framesAtEvent = frameRing.snapshot()
        scope.launch { analyzeCause(inc, framesAtEvent) }
        cloud.saveIncident(inc, jpeg, isNew = true)

        val dir = dirFor(px)
        var result = Answer.NONE
        if (reason == FallReason.BUTTON || reason == FallReason.AMBULANCE) {
            // 長輩自己按「我需要幫忙」或喊「救護車」：不用再問，直接通知家人
            inc.say(name, if (reason == FallReason.BUTTON) "按下「我需要幫忙」" else "喊「救護車」", now())
            result = Answer.HELP
        } else {
            // NAVIGATE：最多 8 秒，失敗也照常往下問
            ui.info("前往長者身邊…")
            if (!prefs.chassisPaused) { // 暫停中底盤不動
                val moved = withTimeoutOrNull(8000) { runCatching { chassis.navigate(dir, prefs.turnMs, prefs.approachMs) }.isSuccess }
                if (moved != true) ui.log("底盤移動失敗或逾時（流程照常進行）")
            }

            // CONFIRM：最多問兩次；長輩也可以直接按畫面上的按鈕回答
            setState(CareState.CONFIRM)
            // 先用即時語音問（長輩可以在機器人說話途中回答）；連不上才用下面的固定問答
            liveConfirm(inc, reason)?.let { result = it }
            val prompts = if (result != Answer.NONE || liveConfirmTried) emptyList() else listOf(Lines.ask1(name, reason), Lines.ask2(name))
            liveConfirmTried = false
            for ((i, p) in prompts.withIndex()) {
                buttonAnswer?.let { result = it }
                if (result != Answer.NONE) break
                ui.bubble(p); inc.say("機器人", p, now()); voice.speak(p)
                ui.info("聆聽中（第 ${i + 1} 次）…")
                val heard = voice.listen(8, earlyStop = true)
                val pressed = buttonAnswer
                val answer = pressed ?: heard.answer
                val verdict = when (answer) { Answer.OK -> "沒事"; Answer.HELP -> "求救"; else -> "無法判斷" }
                val said = if (pressed != null) "按下「${if (pressed == Answer.OK) "我沒事" else "我需要幫忙"}」" else heard.text.ifBlank { "（沒有回應）" }
                inc.say(name, "$said　→ 判讀：$verdict", now())
                ui.log("第 ${i + 1} 次回應：$said → $verdict")
                result = answer
                if (result != Answer.NONE) break
            }
        }
        buttonAnswer = null

        if (result == Answer.OK) {
            ui.bubble(Lines.RELIEF); inc.say("機器人", Lines.RELIEF, now()); voice.speak(Lines.RELIEF)
            runCatching { chassis.normal() }
            inc.close(Outcome.CANCELLED, now())
            cloud.saveIncident(inc, null, false)
            ui.log("長者表示沒事，已取消")
            cooldown()
            detector.vanishMutedUntil = now() + VANISH_MUTE_MS // 10 分鐘內不再因「看不到人」而問
            if (reason == FallReason.LYING_FOUND) detector.lyingFoundMutedUntil = now() + VANISH_MUTE_MS // 躺沙發：10 分鐘內不再因「看到躺著」而問
            return
        }

        // ALERT
        setState(CareState.ALERT)
        inc.close(Outcome.ALERTED, now())
        cloud.saveIncident(inc, null, false) // 後端收到 ALERTED 會立刻通知家屬與守護中心
        ui.alarm(true, when {
            inc.test -> "測試中：沒有通知家人（維護面板可恢復）"
            cloud.enabled -> "已通知家屬與守護中心"
            else -> "尚未設定雲端後端：只在本機警報"
        })
        ackedBy = null
        ambulanceAsked = false
        elderLastResponse = now(); elderSaidOk = false
        if (!prefs.chassisPaused) scope.launch { runCatching { chassis.alarm(dir, prefs.turnMs) } }
        if (reason == FallReason.AMBULANCE) scope.launch { ambulance(inc, "喊「救護車」") }
        // 先響 10 秒引起注意，之後停掉改用語音陪伴（長輩隨時可以說話、插話）
        alarmBurst()
        if (state != CareState.ALERT) return
        // 自動撥號：先撥第 1 位，之後由心跳每 10 秒檢查要不要撥下一位
        // 測試事件、展示（模擬跌倒、展示模式）不打電話給家人
        callList = if (prefs.autoCall && !inc.test && !prefs.demoMode && reason != FallReason.DEMO) cloud.callList() else emptyList()
        callPlan = CallPlan(callList.size)
        callTick(inc)
        alertCompanion(inc, reason)
    }

    /** 警報聲響一陣（預設 10 秒），中途被解除就停。 */
    private suspend fun alarmBurst(ms: Long = ALARM_BURST_MS) {
        if (state != CareState.ALERT) return
        alarmSound.start()
        val end = now() + ms
        while (now() < end && state == CareState.ALERT && !inCall) { alarmSound.keepRinging(); delay(200) }
        alarmSound.stop()
    }

    /** 警報後長輩一直沒反應（60 秒內沒說話、沒按按鈕），也沒有家人接手：該自動通報 119 了。 */
    private fun autoAmbulanceDue(): Boolean =
        state == CareState.ALERT && !ambulanceAsked && ackedBy == null && !elderSaidOk && !inCall &&
            now() - elderLastResponse > NO_RESPONSE_119_MS

    /** 警報中陪伴的即時語音（有的話）：家人接手、要說話時用它說，不用 TTS（兩個會搶喇叭）。 */
    @Volatile private var alertLive: LiveChat? = null
    /** 這次警報已經在處理撥 119（避免一直重複倒數）。 */
    @Volatile private var ambulanceAsked = false
    /** 要撥電話了：請即時語音陪伴先關掉，讓出麥克風和喇叭。 */
    @Volatile private var handOffForCall = false

    /**
     * 警報中陪著長輩，直到有人解除：
     *  - 優先用即時語音（隨時可以插話）：叫救護車、說哪裡痛、打給家人、說沒事都聽得懂
     *  - 連不上就退回 TTS＋離線聆聽（機器人說話時也聽「救護車」「救命」）
     *  - 沒人接手時每 2 分鐘再響 10 秒警報；通話中（打給家人、119）先停，掛斷後再繼續陪
     */
    private suspend fun alertCompanion(inc: Incident, reason: FallReason) {
        var lastBurst = now()
        var spokeFallback = false
        var liveFailedAt = 0L
        while (state == CareState.ALERT && scope.isActive) {
            if (inCall) { delay(1000); lastBurst = now(); continue }
            if (now() - liveFailedAt > 120_000) {
                val r = liveAlert(inc, reason)
                if (r == LiveAlertEnd.FAILED) liveFailedAt = now()
                else { if (r == LiveAlertEnd.CALL) delay(3000); lastBurst = now(); continue } // 等通話真的接上（inCall）
            }
            if (state != CareState.ALERT) break
            // 備案：TTS 說一次，之後安靜等（離線聆聽在警報中不讓出麥克風）
            if (!spokeFallback) {
                spokeFallback = true
                val msg = Lines.alarm(name) + "需要叫救護車，就說「救護車」。"
                ui.bubble(msg); inc.say("機器人", msg, now()); voice.speak(msg)
            }
            delay(1000)
            if (autoAmbulanceDue()) {
                val line = "${name}，您一直沒有回應，我現在幫您通報一一九。"
                ui.bubble(line); inc.say("機器人", line, now()); voice.speak(line)
                ambulance(inc, "長輩 ${NO_RESPONSE_119_MS / 1000} 秒沒有回應，自動通報", announce = false)
                continue
            }
            if (ackedBy == null && now() - lastBurst > ALARM_REPEAT_MS) {
                alarmBurst(); lastBurst = now()
                if (state == CareState.ALERT) voice.speak("${name}，我還在這裡陪您，家人很快就來了。")
            }
        }
    }

    private enum class LiveAlertEnd { FAILED, CALL, DONE }

    /** 用即時語音陪伴；回傳：連不上（FAILED）、要通話所以先關（CALL）、警報結束（DONE）。 */
    private suspend fun liveAlert(inc: Incident, reason: FallReason): LiveAlertEnd {
        val factory = liveFactory ?: return LiveAlertEnd.FAILED
        if (prefs.chatMode != "live" || !cloud.enabled) return LiveAlertEnd.FAILED
        val info = cloud.liveSession(name, mode = "alert", reason = reason.label) ?: run { ui.log("警報陪伴：即時語音連不上，改用離線聆聽"); return LiveAlertEnd.FAILED }
        val ch = Channel<LiveEv>(Channel.UNLIMITED)
        fun events() = object : LiveChat.Events {
            override fun onTurn(user: String, reply: String) { ch.trySend(LiveEv.Turn(user, reply)) }
            override fun onActivity() {}
            override suspend fun onTool(name: String, args: org.json.JSONObject): String {
                val d = CompletableDeferred<String>(); ch.trySend(LiveEv.Tool(name, args, d)); return d.await()
            }
            override fun onGoAway() { ch.trySend(LiveEv.GoAway(0)) }
            override fun onClosed(reason: String?) { ch.trySend(LiveEv.Closed(0, reason)) }
        }
        var live = factory(info, events())
        ui.micBusy(true)
        try {
            if (!live.connect(5000)) { ui.log("警報陪伴：即時語音連不上，改用離線聆聽"); return LiveAlertEnd.FAILED }
            alertLive = live
            ui.log("警報陪伴：即時語音（長輩隨時可以說話）")
            live.sendText("（系統訊息，不要念出來）現在開始陪伴。請用一兩句話告訴${name}：已經通知家人了，先不要亂動，有什麼狀況都可以跟你說，要叫救護車就說。")
            var lastBurst = now()
            while (state == CareState.ALERT) {
                if (inCall || handOffForCall) { handOffForCall = false; return LiveAlertEnd.CALL }
                if (autoAmbulanceDue()) {
                    live.sendText("（系統訊息，不要念出來）請只說這一句：「${name}，您一直沒有回應，我現在幫您通報一一九。」")
                    inc.say("系統", "長輩 ${NO_RESPONSE_119_MS / 1000} 秒沒有回應，自動通報 119", now())
                    scope.launch { delay(4000); ambulance(inc, "長輩 ${NO_RESPONSE_119_MS / 1000} 秒沒有回應，自動通報", announce = false) }
                    ambulanceAsked = true // 先佔住，避免重複觸發；ambulance() 會再設一次
                }
                if (ackedBy == null && now() - lastBurst > ALARM_REPEAT_MS) {
                    live.muted = true; alarmBurst(); live.muted = false; lastBurst = now()
                    if (state == CareState.ALERT) live.sendText("（系統訊息，不要念出來）用一句話問${name}還好嗎，告訴他家人很快就來。")
                }
                val ev = withTimeoutOrNull(300) { ch.receive() } ?: continue
                when (ev) {
                    is LiveEv.Turn -> {
                        if (ev.reply.isNotBlank()) { ui.bubble(ev.reply); inc.say("機器人", ev.reply, now()) }
                        if (ev.user.isNotBlank()) {
                            val mark = if (Replies.notChinese(ev.user)) "（聽不清楚，轉成了非中文，不採用）" else ""
                            if (mark.isEmpty()) elderLastResponse = now()
                            inc.say(name, ev.user + mark, now()); ui.log("$name：${ev.user}$mark")
                        }
                        scope.launch { cloud.saveIncident(inc, null, false) }
                    }
                    is LiveEv.Tool -> {
                        val said = ev.args.optString("said").ifBlank { ev.args.optString("what") }
                        when (ev.name) {
                            "call_ambulance" -> {
                                elderLastResponse = now()
                                ev.reply.complete("正在幫${name}撥 119，3 秒內可以按畫面上的「取消」。請告訴${name}：「正在幫您打 119，救護車會來。」")
                                scope.launch { ambulance(inc, said.ifBlank { "要叫救護車" }) }
                            }
                            "report_condition" -> {
                                elderLastResponse = now()
                                inc.say(name, "狀況：$said", now()); ui.log("長輩的狀況：$said")
                                scope.launch { cloud.saveIncident(inc, null, false) }
                                ev.reply.complete("記下來了，家人會看到。")
                            }
                            "elder_says_ok" -> {
                                elderSaidOk = true; elderLastResponse = now()
                                inc.say(name, "說自己沒事了：$said", now()); ui.log("長輩說沒事了（警報沒有解除）")
                                scope.launch { cloud.saveIncident(inc, null, false); cloud.incidentUpdate(inc.id, "elderOk", said) }
                                ev.reply.complete("已經通知家人長輩說沒事了。警報要按畫面上的「我沒事了」或等家人來才會關。")
                            }
                            "call_family" -> when (val out = liveToolDo(ev.name, ev.args)) {
                                is LiveOut.Video -> {
                                    ev.reply.complete("好，正在打視訊給${out.name}。"); delay(2500)
                                    inc.say("系統", "長輩要打視訊給 ${out.name}", now())
                                    live.close(); alertLive = null
                                    ui.videoCallFamily(out.name, out.to)
                                    return LiveAlertEnd.CALL
                                }
                                is LiveOut.Call -> {
                                    if (!ui.canPhoneCall()) {
                                        if (out.to.isNotBlank()) {
                                            ev.reply.complete("這支手機沒辦法打電話，改用視訊打給${out.name}。請告訴長輩：「沒辦法打電話，我改用視訊打給${out.name}。」"); delay(3000)
                                            inc.say("系統", "長輩要打給 ${out.name}，沒辦法打電話，改打視訊", now())
                                            live.close(); alertLive = null
                                            ui.videoCallFamily(out.name, out.to)
                                            return LiveAlertEnd.CALL
                                        }
                                        ev.reply.complete("這支手機沒辦法打電話，${out.name}也還沒裝家屬 App。請告訴長輩：家人已經收到通知了。")
                                        continue
                                    }
                                    ev.reply.complete("好，正在幫你撥給${out.name}。"); delay(2500)
                                    live.close(); alertLive = null
                                    val ok = ui.placeCall(out.name, out.phone)
                                    inc.say("系統", if (ok) "長輩要打給 ${out.name}，已撥出" else "長輩要打給 ${out.name}，撥不出去", now())
                                    return if (ok) LiveAlertEnd.CALL else LiveAlertEnd.FAILED
                                }
                                is LiveOut.Say -> ev.reply.complete(out.result)
                                else -> ev.reply.complete("現在不能這樣做。")
                            }
                            else -> ev.reply.complete("這個功能現在不能用。")
                        }
                    }
                    is LiveEv.GoAway -> {
                        val next = live.resumeHandle?.let { cloud.liveSession(name, it, mode = "alert", reason = reason.label) }
                        live.close()
                        if (next == null) { ui.log("警報陪伴：即時語音無法接續"); return LiveAlertEnd.FAILED }
                        live = factory(next, events())
                        if (!live.connect(5000)) return LiveAlertEnd.FAILED
                        alertLive = live
                    }
                    is LiveEv.Closed -> { ui.log("警報陪伴：即時語音中斷${ev.reason?.let { "（$it）" } ?: ""}"); return LiveAlertEnd.FAILED }
                }
            }
            return LiveAlertEnd.DONE
        } finally {
            alertLive = null
            live.close()
            ui.micBusy(false)
        }
    }

    /**
     * 叫救護車：馬上通知家人，畫面倒數 3 秒（有「取消」大按鈕），沒取消就撥 119。
     * 「真的撥 119」沒打開時照舊是測試模式，不會真的撥。
     */
    private suspend fun ambulance(inc: Incident, said: String, announce: Boolean = true) {
        if (ambulanceAsked && announce) return
        if (!announce && callingAmbulance) return
        ambulanceAsked = true; callingAmbulance = true
        try { ambulanceInner(inc, said, announce) } finally { callingAmbulance = false }
    }
    @Volatile private var callingAmbulance = false

    private suspend fun ambulanceInner(inc: Incident, said: String, announce: Boolean) {
        inc.say("系統", "長輩要叫救護車（$said）", now()); ui.log("長輩要叫救護車：$said")
        scope.launch { cloud.saveIncident(inc, null, false); cloud.incidentUpdate(inc.id, "ambulance", said) }
        if (alertLive == null && announce) { ui.bubble("正在幫您打 119"); voice.speak("好，正在幫您打一一九。") }
        val go = ui.ambulanceCountdown(3)
        if (!go) {
            ambulanceAsked = false; elderLastResponse = now() // 按取消也算有反應：重新計時
            inc.say("系統", "撥 119 已取消（畫面上按了取消）", now()); ui.log("撥 119 已取消")
            scope.launch { cloud.saveIncident(inc, null, false) }
            return
        }
        if (alertLive != null) { // 讓出麥克風和喇叭給電話：請陪伴的即時語音先關掉
            handOffForCall = true
            val until = now() + 2500
            while (alertLive != null && now() < until) delay(100)
        }
        call119()
    }

    /** 機器人要說一句話：警報陪伴中交給即時語音說，不然用 TTS。 */
    private suspend fun sayDuringAlert(line: String) {
        val l = alertLive
        if (l != null) l.sendText("（系統訊息，不要念出來）請告訴${name}：「$line」") else voice.speak(line)
    }

    /** 警報中：時間到了就撥下一位家人（有人在 App 按「我來處理」就不再撥）。 */
    private fun callTick(inc: Incident) {
        if (state != CareState.ALERT) return
        val i = callPlan?.due(now(), ackedBy != null) ?: return
        val (who, phone) = callList[i]
        val ok = ui.placeCall(who, phone)
        if (ok || state != CareState.ALERT) alarmSound.stop() // 警報聲會蓋過通話；撥不出去（例如沒有 SIM 卡）就繼續響
        val line = if (ok) "自動撥號給 $who" else "撥號給 $who 失敗（請確認 SIM 卡與電話權限）"
        inc.say("系統", line, now()); ui.log(line)
        scope.launch { cloud.saveIncident(inc, null, false) }
    }

    /** 心跳發現有家人按了「我來處理」。 */
    private fun onAcked(inc: Incident, by: String) {
        if (ackedBy != null) return
        ackedBy = by
        val line = ackLine(name, by)
        ui.alarm(true, "$by 已接手處理"); ui.bubble(line)
        inc.say("系統", "$by 在 App 按下「我來處理」", now())
        scope.launch { sayDuringAlert(line); cloud.saveIncident(inc, null, false) }
    }

    // ---------------------------------------------------------------- 表情臉上的大按鈕
    /** 「我沒事」（詢問中）／「我沒事了」（警報中）。 */
    fun okButton() {
        when (state) {
            CareState.NAVIGATE, CareState.CONFIRM -> { buttonAnswer = Answer.OK; voice.cancelListening(); voice.stopSpeaking() }
            CareState.ALERT -> clearAlarm("長輩按下「我沒事了」")
            else -> {}
        }
    }

    /** 「我需要幫忙」：詢問中＝回答求救；平常或聊天中＝直接通知家人。 */
    fun helpButton() {
        when (state) {
            CareState.NAVIGATE, CareState.CONFIRM -> { buttonAnswer = Answer.HELP; voice.cancelListening(); voice.stopSpeaking() }
            CareState.ALERT -> {}
            else -> fall(detector.lastPx, FallReason.BUTTON)
        }
    }

    /** 警報中的「打 119」（用這支手機的 SIM 卡）。 */
    fun call119() {
        if (!prefs.real119) { // 測試模式：不撥真的急難專線
            val line = "已通報 119（測試模式，未實際撥出；正式使用請到設定打開「真的撥 119」）"
            ui.bubble(line); scope.launch { sayDuringAlert("${name}，已經幫您通報一一九，救護人員會過來，先不要亂動。") }
            incident?.let { inc -> inc.say("系統", line, now()); scope.launch { cloud.saveIncident(inc, null, false) } }
            return
        }
        val ok = ui.placeCall("119", "119")
        if (ok) alarmSound.stop()
        incident?.let { inc -> inc.say("系統", if (ok) "長輩在機器人上撥打 119" else "撥打 119 失敗（請確認 SIM 卡與電話權限）", now()); scope.launch { cloud.saveIncident(inc, null, false) } }
    }

    /** 聊天中按「不聊了」。 */
    fun endChatButton() {
        if (state != CareState.CHAT) return
        chatJob?.cancel(); voice.cancelListening(); voice.stopSpeaking()
        endChat()
    }

    /** 現場的人按「解除警報」。 */
    fun clearAlarm(by: String = "現場解除") {
        callPlan = null
        alarmSound.stop(); voice.stopSpeaking(); ui.alarm(false); ui.bubble(null)
        incident?.let { inc ->
            if (inc.resolvedMs == null) { inc.resolvedMs = now(); inc.resolvedBy = by; scope.launch { cloud.saveIncident(inc, null, false) } }
        }
        scope.launch { runCatching { chassis.normal() } }
        ui.log("警報已解除（$by）")
        cooldown()
    }

    private fun cooldown() {
        setState(CareState.COOLDOWN)
        cooldownUntil = now() + 20_000
        waitUpright = true; waitUprightUntil = now() + 600_000
        lastChatAt = now()
        detector.reset()
        scope.launch { delay(20_000); if (state == CareState.COOLDOWN) setState(CareState.MONITOR) }
    }

    /** 人臉辨識結果（每 1.5 秒）：記住認出的人；陌生人只在本機記錄，不拍照、不上傳。 */
    /** 要跟的人：設定指定的、不然長輩（有登記的話）、不然第一位登記的人；"-"＝不鎖定。 */
    private fun followWho(enrolled: List<String>): String? = when (val f = prefs.followName) {
        "-" -> null
        "" -> enrolled.firstOrNull { it == prefs.elderName } ?: enrolled.firstOrNull()
        else -> f.takeIf { it in enrolled }
    }

    /** 認出臉（含位置）：是要跟的人，就鎖定臉所在的那個骨架，記下他的衣服顏色。 */
    fun onFacesAt(res: List<Triple<FaceMatch, Float, Float>>, enrolled: List<String>) {
        val who = followWho(enrolled) ?: run { if (lock.active) lock.clear(); return }
        val hit = res.firstOrNull { it.first.name == who } ?: return
        // 臉的位置（鼻尖）最靠近哪個骨架的鼻子
        val pose = lastPoses.filter { it.size > 24 && it[0].visibility >= 0.3f }
            .minByOrNull { kotlin.math.hypot((it[0].x - hit.second).toDouble(), (it[0].y - hit.third).toDouble()) }
            ?.takeIf { kotlin.math.hypot((it[0].x - hit.second).toDouble(), (it[0].y - hit.third).toDouble()) < 0.12 } ?: return
        val sig = colorsOf(pose) ?: return
        val px = ((pose[23].x + pose[24].x) / 2.0)
        val first = !lock.active || lock.name != who
        lock.lock(who, sig, px, now())
        if (first || now() - lastLockLog > 60_000) { lastLockLog = now(); ui.log("認出${who}，鎖定跟隨（記住衣服顏色）") }
    }

    /** 已鎖定：在所有骨架裡挑衣服最像、位置接得上的那個；都不像回傳 null（當作沒看到，照舊找人）。 */
    private fun lockedTarget(poses: List<Pose>, aspect: Double, t: Long): Pose? {
        val cands = poses.filter { measure(it, aspect, 0.3f) != null }
        val pick = lock.choose(cands.map { p -> TargetLock.Candidate((p[23].x + p[24].x) / 2.0, colorsOf(p)) }, t)
        lockSim = pick?.second
        return pick?.let { cands[it.first] }
    }

    /** 骨架的衣服顏色：上衣（肩到髖）、褲子（髖到膝，看得到才算），各取 10×10 個點；畫面拿不到回傳 null。 */
    private fun colorsOf(p: Pose): ColorSig? {
        if (p.size < 27) return null
        val b = snapshot() ?: return null
        fun region(xs: List<Float>, y0: Float, y1: Float): IntArray? {
            val x0 = xs.min(); val x1 = xs.max()
            // 往內縮 20%，避開背景
            val ix0 = x0 + (x1 - x0) * 0.2f; val ix1 = x1 - (x1 - x0) * 0.2f
            val iy0 = y0 + (y1 - y0) * 0.15f; val iy1 = y1 - (y1 - y0) * 0.15f
            if (ix1 - ix0 < 0.01f || iy1 - iy0 < 0.01f) return null
            val out = ArrayList<Int>(100)
            for (i in 0 until 10) for (j in 0 until 10) {
                val x = ((ix0 + (ix1 - ix0) * (i + 0.5f) / 10) * b.width).toInt()
                val y = ((iy0 + (iy1 - iy0) * (j + 0.5f) / 10) * b.height).toInt()
                if (x in 0 until b.width && y in 0 until b.height) out += b.getPixel(x, y)
            }
            return out.toIntArray()
        }
        val sh = (p[11].y + p[12].y) / 2; val hp = (p[23].y + p[24].y) / 2
        val upper = runCatching { region(listOf(p[11].x, p[12].x, p[23].x, p[24].x), sh, hp) }.getOrNull()?.let { ColorSig.hist(it) } ?: return null
        val lower = if (p[25].visibility >= 0.5f && p[26].visibility >= 0.5f)
            runCatching { region(listOf(p[23].x, p[24].x, p[25].x, p[26].x), hp, (p[25].y + p[26].y) / 2) }.getOrNull()?.let { ColorSig.hist(it) } else null
        return ColorSig(upper, lower)
    }

    fun onFaces(res: List<FaceMatch>) {
        val known = res.mapNotNull { it.name }
        if (known.isNotEmpty()) { recognized = known.first(); recognizedAt = now() }
        ui.info(res.joinToString("、") { m -> (m.name ?: "不認識") + "（差距 %.3f）".format(m.distance) })
        if (res.any { it.name == null } && now() - lastStrangerLog > 10 * 60_000) { lastStrangerLog = now(); ui.log("看到不認識的人（只記錄在本機）") }
    }

    /** 早安要叫誰：10 秒內認出的人（不是長輩就叫他的名字），認不出來就叫長輩的稱呼。 */
    private fun greetName(): String = recognized?.takeIf { now() - recognizedAt < 10_000 } ?: name

    // ---------------------------------------------------------------- 看懂狀況，需要時才關心
    private fun onTrigger(tr: CareTrigger) {
        val quiet = state != CareState.MONITOR || inCall || now() < cooldownUntil
        when (tr) {
            // 不用開口的：照樣通知家人
            is CareTrigger.NotSeenLong -> {
                val line = "今天已經 ${tr.hours} 小時沒在機器人前看到${prefs.elderName.ifBlank { "長輩" }}了，方便的話打個電話關心一下。"
                ui.log("很久沒看到人 → 通知家人"); scope.launch { cloud.notice("notSeen", line) }
            }
            is CareTrigger.MorningGreeting -> if (!quiet) {
                val line = Lines.morning(greetName()); ui.log("早上第一次見面"); scope.launch { ui.bubble(line); voice.speak(line); delay(8000); if (state == CareState.MONITOR) ui.bubble(null) }
            }
            is CareTrigger.NightWandering -> if (!quiet) {
                val line = Lines.night(name); ui.log("半夜走動 ${tr.minutes} 分鐘"); scope.launch { ui.bubble(line); voice.speak(line); delay(10_000); if (state == CareState.MONITOR) ui.bubble(null) }
            }
            is CareTrigger.InactiveTooLong -> if (!quiet) careCheck(tr) else tracker.markAttended(now())
        }
    }

    /** 白天很久沒動：輕聲問兩次；沒事就不吵、求救就走跌倒流程、兩次都沒回應就一般通知家人。 */
    private fun careCheck(tr: CareTrigger.InactiveTooLong) {
        chatJob = scope.launch {
            setState(CareState.CHAT)
            ui.log("${tr.activity.label}超過 ${tr.minutes} 分鐘沒動 → 關心一下")
            var answered = false
            for ((i, p) in listOf(Lines.inactive1(name, tr.activity), Lines.inactive2(name)).withIndex()) {
                ui.bubble(p); voice.speak(p)
                val heard = voice.listen(8, earlyStop = true)
                if (heard.text.isNotBlank()) { lastTalkAt = now(); ui.log("$name：${heard.text}") }
                // 聊天中只看緊急詞（救命、跌倒、起不來…）；「痛」「頭暈」這類詞在聊天裡太常見，不直接當跌倒
                if (Replies.isEmergency(heard.text)) { endChat(); fall(detector.lastPx, FallReason.CHAT); return@launch }
                if (heard.text.isNotBlank()) { answered = true; break }
                if (i == 0) ui.info("沒聽到回應，再問一次…")
            }
            if (answered) { ui.bubble(Lines.INACTIVE_OK); voice.speak(Lines.INACTIVE_OK) }
            else {
                val line = "${prefs.elderName.ifBlank { "長輩" }}已經${tr.activity.label}超過 ${tr.minutes / 60} 小時沒動，機器人問了兩次都沒有回應，請打電話關心一下。"
                ui.log("兩次都沒回應 → 一般通知家人"); cloud.notice("inactive", line)
            }
            tracker.markAttended(now())
            endChat()
        }
    }

    // ---------------------------------------------------------------- 長輩按「聊天」
    /** 視訊通話中（不主動聊天，避免跟通話搶麥克風；跌倒偵測照常）。 */
    @Volatile var inCall = false

    /** 離線聽到「小安」：開始聊天（第一句改成「我在！」）。 */
    fun onWakeWord() {
        if (state == CareState.CHAT || inCall) { ui.log("聽到喚醒詞，但${if (inCall) "通話中" else "已經在聊天"}，不另外開始"); return }
        if (state !in setOf(CareState.MONITOR, CareState.COOLDOWN)) { ui.log("聽到喚醒詞，但現在是「${state.label}」，先不聊天"); return }
        ui.wakeHeard() // 馬上「叮」一聲，讓長輩知道聽到了（即時語音連線要幾秒）
        if (state == CareState.COOLDOWN) setState(CareState.MONITOR)
        startChat("叫了名字", "我在！${name}，怎麼了？")
    }

    /** 離線聽到緊急詞（救命、跌倒、好痛…）：不用叫名字，直接走跌倒詢問。 */
    fun onHeardEmergency(word: String) {
        if (state == CareState.ALERT) {
            // 警報中（即時語音連不上時才會走到這裡）：喊救護車就撥 119，其他緊急詞就安撫
            ui.log("警報中聽到「$word」")
            val inc = incident
            if (word == "救護車" && inc != null) scope.launch { ambulance(inc, "喊「救護車」") }
            else if (word != "救護車") scope.launch { voice.speak("${name}，我在這裡，家人已經通知了。要叫救護車就說「救護車」。") }
            return
        }
        if (state !in setOf(CareState.MONITOR, CareState.SUSPECT, CareState.CHAT, CareState.COOLDOWN)) return
        ui.log("聽到「$word」")
        waitUpright = false
        if (state == CareState.CHAT) endChat()
        // 喊「救護車」：不用再問有沒有跌倒，直接警報＋撥 119（3 秒可取消）
        fall(detector.lastPx, if (word == "救護車") FallReason.AMBULANCE else FallReason.CHAT)
    }

    /**
     * 沒辦法打一般電話（沒有 SIM 卡或沒開通）：家人有裝家屬 App 就問要不要改用視訊，沒有就老實說。
     * 回傳要說的話（null＝已經處理，不用再說）。
     */
    private suspend fun offerVideoInstead(who: String, to: String): String? {
        ui.log("想打電話給 $who，但這支手機沒辦法打電話")
        if (to.isBlank()) return "這支手機現在沒辦法打電話，${who}也還沒裝家屬 App，沒辦法打視訊。請家人幫忙看看喔。"
        if (askYesNo("這支手機現在沒辦法打電話，要不要改用視訊打給${who}？") != YesNo.YES) return "好，那先不打了。"
        ui.log("長輩要打視訊給 $who（改用視訊）")
        if (state == CareState.CHAT) endChat()
        ui.videoCallFamily(who, to)
        return null
    }

    /** 警報中：離線聆聽在機器人說話時也不讓出麥克風（才聽得到「救護車」）。 */
    val alerting: Boolean get() = state == CareState.ALERT

    fun startChat(reason: String, opening: String? = null) {
        if (state != CareState.MONITOR || inCall) { ui.log("沒有開始聊天（$reason）：現在是「${state.label}」${if (inCall) "、通話中" else ""}"); return }
        chatJob = scope.launch {
            setState(CareState.CHAT)
            lastChatAt = now()
            ui.log("開始主動關心（$reason）")
            val first = opening ?: Lines.greet(name, Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
            // 即時語音（可以打斷）：連得上就用，連不上自動改用下面一句一句的舊方式
            if (runLive(first)) { endChat(); return@launch }
            val history = mutableListOf<Pair<String, String>>()
            history += "model" to first
            ui.bubble(first); voice.speak(first)
            for (turn in 0 until 6) {
                ui.info("聊天中，聆聽…")
                val said = voice.listen(9, earlyStop = false).text.trim()
                if (said.isEmpty()) { ui.bubble(Lines.CHAT_NO_REPLY); voice.speak(Lines.CHAT_NO_REPLY); break }
                ui.log("$name：$said")
                lastTalkAt = now()
                if (Replies.isEmergency(said)) { endChat(); fall(detector.lastPx, FallReason.CHAT); return@launch }
                if (Replies.isBye(said)) { ui.bubble(Lines.CHAT_BYE); voice.speak(Lines.CHAT_BYE); break }
                history += "user" to said
                ui.info("思考中…")
                val r = cloud.chat(name, history)
                val reply = r?.reply ?: Lines.CANNED[turn % Lines.CANNED.size]
                val action = r?.action
                if (action == null) { history += "model" to reply; ui.bubble(reply); voice.speak(reply); continue }
                // 聽懂指令：打電話、傳 LINE 先問長輩；提醒直接存（對話紀錄只記最後說的那句，AI 那邊才不會連兩句）
                val after = doAction(action, reply) ?: return@launch // 打電話：已經結束聊天
                history += "model" to after
            }
            endChat()
        }
    }

    /**
     * 執行 AI 判斷出來的指令。回傳說完的話（繼續聊天）；回傳 null 表示聊天已經結束（例如開始打電話）。
     */
    private suspend fun doAction(a: org.json.JSONObject, reply: String): String? {
        when (a.optString("type")) {
            "call" -> {
                val who = a.optString("name"); val phone = a.optString("phone")
                if (!ui.canPhoneCall()) return offerVideoInstead(who, a.optString("to"))
                if (askYesNo(reply) != YesNo.YES) return say("好，那先不打了。")
                ui.log("長輩要打電話給 $who")
                endChat()
                val ok = ui.placeCall(who, phone)
                if (!ok) say("現在打不出去，可能沒有電話卡，請家人幫忙看看喔。")
                return null
            }
            "video" -> {
                val who = a.optString("name")
                if (askYesNo(reply) != YesNo.YES) return say("好，那先不打了。")
                ui.log("長輩要打視訊給 $who")
                endChat()
                ui.videoCallFamily(who, a.optString("to"))
                return null
            }
            "line" -> {
                val who = a.optString("name")
                if (askYesNo(reply) != YesNo.YES) return say("好，那先不傳了。")
                val ok = cloud.lineMessage(a.optString("to"), a.optString("text"))
                ui.log(if (ok) "已傳 LINE 給 $who" else "傳 LINE 給 $who 失敗：${cloud.lastError}")
                return say(if (ok) "傳好了，${who}會在 LINE 看到喔。" else "現在傳不出去，等一下再試試看好嗎？")
            }
            "end" -> { // AI 判斷長輩想結束聊天（「不要再說了」這類說法）
                say(Lines.CHAT_BYE)
                endChat()
                return null
            }
            "reminder_add" -> {
                val rem = reminders.addFrom(a)
                ui.log("新增提醒：${ReminderBook.describe(rem)}")
                return say(reply)
            }
            "reminder_cancel" -> {
                val t = a.optString("text")
                val n = reminders.cancel(t)
                ui.log("取消提醒「$t」：$n 則")
                return say(if (n > 0) reply else "我沒有找到${t}的提醒喔。")
            }
            else -> return say(reply)
        }
    }

    private suspend fun say(line: String): String { ui.bubble(line); voice.speak(line); return line }

    // ---------------------------------------------------------------- 即時語音（Gemini Live）
    /** MainActivity 給的：建立一條即時語音連線（要用到 Context）。 */
    var liveFactory: ((Cloud.LiveInfo, LiveChat.Events) -> LiveChat)? = null
    /** 現在是不是在即時語音聊天中（維護面板顯示用）。 */
    @Volatile var liveActive = false; private set
    private val liveLastActive = java.util.concurrent.atomic.AtomicLong(0)

    private sealed class LiveEv {
        data class Turn(val user: String, val reply: String) : LiveEv()
        data class Tool(val name: String, val args: org.json.JSONObject, val reply: CompletableDeferred<String>) : LiveEv()
        data class GoAway(val gen: Int) : LiveEv()
        data class Closed(val gen: Int, val reason: String?) : LiveEv()
    }

    /**
     * 用即時語音聊天：長輩直接說話就好，機器人說到一半也可以打斷。
     * 回傳 false＝沒用即時語音（設定關掉、連不上、還沒設定）→ 呼叫端改用一般聊天；true＝聊完了。
     * 這個 coroutine 被取消（例如聊天中偵測到跌倒）時，finally 會關掉連線、把麥克風還給喚醒詞。
     */
    private suspend fun runLive(opening: String): Boolean {
        val factory = liveFactory ?: return false
        if (prefs.chatMode != "live") return false
        ui.info("連線即時語音…")
        val info = cloud.liveSession(name) ?: run { ui.log("即時語音連不上（${cloud.lastError ?: "未知"}），改用一般聊天"); return false }
        val ch = Channel<LiveEv>(Channel.UNLIMITED)
        var gen = 0
        fun events(g: Int) = object : LiveChat.Events {
            override fun onTurn(user: String, reply: String) { ch.trySend(LiveEv.Turn(user, reply)) }
            override fun onActivity() { liveLastActive.set(now()) }
            override suspend fun onTool(name: String, args: org.json.JSONObject): String {
                val d = CompletableDeferred<String>(); ch.trySend(LiveEv.Tool(name, args, d)); return d.await()
            }
            override fun onGoAway() { ch.trySend(LiveEv.GoAway(g)) }
            override fun onClosed(reason: String?) { ch.trySend(LiveEv.Closed(g, reason)) }
        }
        var live = factory(info, events(gen))
        ui.micBusy(true)
        try {
            if (!live.connect()) { ui.log("即時語音連不上，改用一般聊天"); return false }
            liveActive = true
            liveLastActive.set(now())
            live.sendText("（系統訊息，不要念出來）${name}剛剛找你。請用一句很短、很親切的話開口，例如「$opening」")
            ui.info("即時聊天中：直接說話就好，機器人說話時也可以打斷")
            var lastTool: String? = null
            var endingAt = 0L
            while (true) {
                val ev = withTimeoutOrNull(1000) { ch.receive() }
                val t = now()
                if (ev == null) {
                    if (endingAt > 0 && t - endingAt > 1500 && (!live.speaking || t - endingAt > 8000)) break
                    if (!live.speaking && t - liveLastActive.get() > LIVE_IDLE_MS) { ui.log("一陣子沒說話，結束即時聊天"); break }
                    if (t - lastChatAt > LIVE_MAX_MS) { ui.log("聊很久了，先結束即時聊天"); break }
                    continue
                }
                when (ev) {
                    is LiveEv.Turn -> {
                        if (ev.user.isNotBlank()) { lastTalkAt = t; ui.log("$name：${ev.user}" + if (Replies.notChinese(ev.user)) "（聽不清楚，轉成了非中文）" else "") }
                        if (ev.reply.isNotBlank()) ui.bubble(ev.reply)
                        val tool = lastTool; lastTool = null
                        scope.launch { cloud.liveLog(ev.user, ev.reply, tool) }
                        if (endingAt > 0) endingAt = t // AI 說完再見才關
                    }
                    is LiveEv.Tool -> {
                        lastTool = ev.name
                        liveLastActive.set(t)
                        when (val out = liveToolDo(ev.name, ev.args)) {
                            is LiveOut.Say -> ev.reply.complete(out.result)
                            is LiveOut.End -> { ev.reply.complete(out.result); endingAt = t; ui.log("長輩不想聊了，結束即時聊天") }
                            is LiveOut.Emergency -> {
                                ev.reply.complete("已經通知，機器人正在處理。")
                                ui.log("即時聊天中聽到緊急狀況：${out.what}")
                                live.close(); liveActive = false
                                val amb = out.what.contains("救護車") || out.what.contains("119") || out.what.contains("一一九")
                                fall(detector.lastPx, if (amb) FallReason.AMBULANCE else FallReason.CHAT) // 會取消這段聊天；救護車＝直接警報＋撥 119
                                return true
                            }
                            is LiveOut.Video -> {
                                ev.reply.complete("好，正在打視訊給${out.name}。")
                                delay(2500) // 讓 AI 說完
                                live.close(); liveActive = false
                                ui.log("長輩要打視訊給 ${out.name}")
                                endChat()
                                ui.videoCallFamily(out.name, out.to)
                                return true
                            }
                            is LiveOut.Call -> {
                                if (!ui.canPhoneCall()) {
                                    // 沒有電話卡：關掉即時語音，改問要不要打視訊
                                    ev.reply.complete("這支手機現在沒辦法打電話，機器人會接著問長輩要不要改用視訊。請只說「我問一下喔」。")
                                    delay(2000)
                                    live.close(); liveActive = false
                                    endChat()
                                    offerVideoInstead(out.name, out.to)?.let { say(it) }
                                    return true
                                }
                                ev.reply.complete("好，正在幫你撥給${out.name}。")
                                delay(2500) // 讓 AI 說完「正在撥」
                                live.close(); liveActive = false
                                ui.log("長輩要打電話給 ${out.name}")
                                endChat()
                                if (!ui.placeCall(out.name, out.phone)) say("現在打不出去，可能沒有電話卡，請家人幫忙看看喔。")
                                return true
                            }
                        }
                    }
                    is LiveEv.GoAway -> if (ev.gen == gen) {
                        // 一段連線約 10 分鐘，Google 提早通知：拿接續代碼換一條新連線，長輩感覺不出來
                        val handle = live.resumeHandle
                        val next = handle?.let { cloud.liveSession(name, it) }
                        gen++
                        live.close()
                        if (next == null) { ui.log("即時語音無法接續，結束聊天"); break }
                        live = factory(next, events(gen))
                        if (!live.connect()) { ui.log("即時語音接續失敗，結束聊天"); break }
                        ui.log("即時語音已接續")
                    }
                    is LiveEv.Closed -> if (ev.gen == gen) {
                        ui.log("即時語音結束${ev.reason?.let { "：$it" } ?: ""}")
                        break
                    }
                }
            }
            return true
        } finally {
            live.close()
            liveActive = false
            ui.micBusy(false)
        }
    }

    /** 這次跌倒詢問有沒有用即時語音問完（問完但聽不懂＝不再用固定問答重問，直接照規則警報）。 */
    private var liveConfirmTried = false

    /**
     * 跌倒詢問改用即時語音：AI 先開口問，長輩在 AI 說話途中就能回答（有回音消除）。
     * AI 只負責聽懂，回報 ok／help／unclear；最後要不要警報由這裡照規則決定：
     *  - ok → 沒事；help → 警報；unclear 兩次或 25 秒沒有結果 → 跟固定問答一樣當作沒回應（警報）
     *  - 按畫面按鈕隨時優先
     * 回傳 null＝沒用即時語音（沒開、連不上、中途斷線），呼叫端改用固定問答。
     */
    private suspend fun liveConfirm(inc: Incident, reason: FallReason): Answer? {
        val factory = liveFactory ?: return null
        if (prefs.chatMode != "live" || !cloud.enabled) return null
        val info = cloud.liveSession(name, mode = "confirm", reason = reason.label) ?: run { ui.log("跌倒詢問：即時語音連不上，改用固定問答"); return null }
        val ch = Channel<LiveEv>(Channel.UNLIMITED)
        val live = factory(info, object : LiveChat.Events {
            override fun onTurn(user: String, reply: String) { ch.trySend(LiveEv.Turn(user, reply)) }
            override fun onActivity() {}
            override suspend fun onTool(name: String, args: org.json.JSONObject): String {
                val d = CompletableDeferred<String>(); ch.trySend(LiveEv.Tool(name, args, d)); return d.await()
            }
            override fun onGoAway() {}
            override fun onClosed(reason: String?) { ch.trySend(LiveEv.Closed(0, reason)) }
        })
        ui.micBusy(true)
        try {
            if (!live.connect(5000)) { ui.log("跌倒詢問：即時語音連不上，改用固定問答"); return null }
            live.sendText("（系統訊息，不要念出來）現在開始，請用一句很短的話問：「${Lines.ask1(name, reason)}」")
            ui.info("詢問中：直接回答就好，機器人說話時也可以插話")
            var unclear = 0
            val deadline = now() + 25_000
            while (now() < deadline) {
                buttonAnswer?.let { liveConfirmTried = true; return it }
                val ev = withTimeoutOrNull(300) { ch.receive() } ?: continue
                when (ev) {
                    is LiveEv.Turn -> {
                        if (ev.reply.isNotBlank()) { ui.bubble(ev.reply); inc.say("機器人", ev.reply, now()) }
                        if (ev.user.isNotBlank()) {
                            val mark = if (Replies.notChinese(ev.user)) "（聽不清楚，轉成了非中文，不採用）" else ""
                            inc.say(name, ev.user + mark, now()); ui.log("$name：${ev.user}$mark")
                        }
                    }
                    is LiveEv.Tool -> {
                        if (ev.name != "report_status") { ev.reply.complete("這個功能現在不能用。"); continue }
                        val status = ev.args.optString("status")
                        val said = ev.args.optString("said")
                        // 規則再檢查一次：AI 說沒事，但長輩的話裡有求救詞 → 不算沒事
                        val answer = when {
                            Replies.notChinese(said) -> Answer.NONE // 雜音被聽成韓文之類：當沒聽清楚
                            status == "help" -> Answer.HELP
                            status == "ok" && Replies.classify(said) == Answer.HELP -> Answer.HELP
                            status == "ok" -> Answer.OK
                            else -> Answer.NONE
                        }
                        val verdict = when (answer) { Answer.OK -> "沒事"; Answer.HELP -> "求救"; else -> "無法判斷" }
                        inc.say(name, "${said.ifBlank { "（沒有回應）" }}　→ 判讀：$verdict（即時語音）", now())
                        ui.log("跌倒詢問（即時語音）：${said.ifBlank { "沒有回應" }} → $verdict")
                        if (answer != Answer.NONE) { ev.reply.complete(if (answer == Answer.OK) "長輩沒事。" else "已經在通知家人。"); liveConfirmTried = true; return answer }
                        unclear++
                        if (unclear >= 2) { ev.reply.complete("好。"); liveConfirmTried = true; return Answer.NONE }
                        ev.reply.complete("沒有聽清楚。請再用一句很短的話問一次，例如：「${Lines.ask2(name)}」")
                    }
                    is LiveEv.Closed -> { ui.log("跌倒詢問：即時語音中斷${ev.reason?.let { "（$it）" } ?: ""}，改用固定問答"); return null }
                    is LiveEv.GoAway -> {}
                }
            }
            ui.log("跌倒詢問（即時語音）：25 秒沒有回應")
            inc.say(name, "（沒有回應）　→ 判讀：無法判斷（即時語音）", now())
            liveConfirmTried = true
            return Answer.NONE
        } finally {
            live.close()
            ui.micBusy(false)
        }
    }

    private sealed class LiveOut {
        data class Say(val result: String) : LiveOut()
        data class End(val result: String) : LiveOut()
        data class Emergency(val what: String) : LiveOut()
        data class Call(val name: String, val phone: String, val to: String = "") : LiveOut()
        data class Video(val name: String, val to: String) : LiveOut()
    }

    /** 即時語音中 AI 要用的功能：問後端（找家人、查天氣…），再由機器人執行（存提醒、傳 LINE、撥電話）。 */
    private suspend fun liveToolDo(n: String, args: org.json.JSONObject): LiveOut {
        if (n == "end_chat") return LiveOut.End("好，有事再叫我。")
        if (n == "report_emergency") return LiveOut.Emergency(args.optString("what"))
        val r = cloud.liveTool(n, args) ?: return LiveOut.Say("現在連不上網路，等一下再試試看。")
        val result = r.optString("result")
        val a = r.optJSONObject("action") ?: return LiveOut.Say(result)
        return when (a.optString("type")) {
            "call" -> LiveOut.Call(a.optString("name"), a.optString("phone"), if (a.optBoolean("app")) a.optString("to") else "")
            "video" -> LiveOut.Video(a.optString("name"), a.optString("to"))
            "line" -> {
                val who = a.optString("name")
                val ok = cloud.lineMessage(a.optString("to"), a.optString("text"))
                ui.log(if (ok) "已傳 LINE 給 $who" else "傳 LINE 給 $who 失敗：${cloud.lastError}")
                LiveOut.Say(if (ok) "已經傳給${who}了，他會在 LINE 看到。" else "現在傳不出去，請長輩等一下再試。")
            }
            "reminder_add" -> { val rem = reminders.addFrom(a); ui.log("新增提醒：${ReminderBook.describe(rem)}"); LiveOut.Say(result) }
            "reminder_cancel" -> {
                val t = a.optString("text"); val k = reminders.cancel(t); ui.log("取消提醒「$t」：$k 則")
                LiveOut.Say(if (k > 0) result else "沒有找到「$t」的提醒。")
            }
            "end" -> LiveOut.End(result)
            "emergency" -> LiveOut.Emergency(a.optString("what"))
            else -> LiveOut.Say(result)
        }
    }

    private fun endChat() {
        if (state == CareState.CHAT) setState(CareState.MONITOR)
        lastChatAt = now(); ui.bubble(null)
    }

    // ---------------------------------------------------------------- 心跳與補傳
    private suspend fun heartbeatLoop() {
        var lastFull = 0L
        var lastHealth = 0L
        while (scope.isActive) {
            val beat = cloud.heartbeat(state.name, chassis.name, health.status, lastTalkAt, tracker.activity.name)
            runCatching { reminders.sync(cloud, beat) }.onFailure { ui.log("提醒同步失敗：${it.message}") } // 家屬 App 改的提醒同步過來
            // 每小時的活動摘要：上傳失敗就留著下次再傳（最多留 2 天）
            pendingHours += tracker.drainHours()
            if (pendingHours.isNotEmpty() && cloud.postActivity(pendingHours)) pendingHours.clear()
            while (pendingHours.size > 48) pendingHours.removeAt(0)
            beat.paired?.let { ui.paired(it) }
            beat.incoming?.let { CallBus.post(it) } // 推播沒送到時的備援
            beat.demoFallAt?.let { DemoBus.post(it) }
            val inc = incident
            if (state == CareState.ALERT && inc != null) {
                beat.acked[inc.id]?.let { onAcked(inc, it) }
                if (inc.id in beat.resolved) clearAlarm("家屬／守護中心遠端解除") else callTick(inc)
            }
            if (now() - lastFull > 60_000) { cloud.retryPending(); lastFull = now() }
            // 手錶資料：平常每 5 分鐘、警報中每 1 分鐘同步一次（事件報告要事件後的心率）
            if (now() - lastHealth > if (state == CareState.ALERT) 60_000 else 300_000) {
                lastHealth = now()
                runCatching { health.read() }.onFailure { ui.log("讀取手錶資料失敗：${it.message}") }.getOrNull()?.let { r ->
                    if (cloud.postHealth(r.hr, r.stepsToday)) prefs.healthLastSync = now()
                }
            }
            delay(if (state == CareState.ALERT) 10_000 else 60_000) // 警報中每 10 秒問一次有沒有人接手或遠端結案
        }
    }

    fun stop() { alarmSound.stop(); chassis.close() }

    private fun jpegOf(b: Bitmap): ByteArray {
        val scale = 640f / maxOf(b.width, b.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true) else b
        return ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
    }

    companion object {
        /** 回答「沒事」後，多久內不再因「消失」詢問。 */
        const val VANISH_MUTE_MS = 10 * 60_000L
        const val VANISH_SEARCH_SEC = 25.0       // 疑似跌倒後人不見：先轉身找幾秒，再用聲音問
        // 確認中拍不全 → 換位置再看一次
        const val LOOK_POOR_Q = 18.0             // 平均看清楚的關節點少於 18 個（共 33）算拍不全
        const val LOOK_BETTER = 3.0              // 多看清楚 3 個點以上才算「比較好」
        const val LOOK_SETTLE_MS = 1500L         // 動完等 1.5 秒再比較
        const val BACK_MS = 3000                 // 後退約 30 公分（S6 後退每秒 10 公分）
        const val BACK_RETURN_MS = 2000          // 回原位：前進每秒 15 公分 × 2 秒 ≈ 30 公分
        const val FWD_MS = 1333                  // 往前最多約 20 公分
        const val FWD_BACK_MS = 2000             // 往前 20 公分後退回原位（每秒 10 公分）
        const val DRIVE_EVERY_MS = 300L          // 邊轉邊看：每 0.3 秒看一次、送一段（每段持續 0.4 秒）
        const val LOST_GRACE_MS = 700L           // 人一閃不見 0.7 秒內先當作還在
        const val ALARM_BURST_MS = 10_000L        // 警報聲先響 10 秒
        const val ALARM_REPEAT_MS = 120_000L      // 沒人接手時每 2 分鐘再響一次
        const val NO_RESPONSE_119_MS = 60_000L    // 警報後長輩 60 秒都沒反應（也沒家人接手）就自動通報 119
        const val TAG = "Neara"
        /** 即時語音：兩邊都沒說話 25 秒就結束；一次最長 20 分鐘。 */
        const val LIVE_IDLE_MS = 25_000L
        const val LIVE_MAX_MS = 20 * 60_000L
    }
}
