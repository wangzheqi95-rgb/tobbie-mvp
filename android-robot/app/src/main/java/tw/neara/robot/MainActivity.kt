package tw.neara.robot

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.media.Ringtone
import android.media.ToneGenerator
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.firebase.messaging.FirebaseMessaging
import android.widget.FrameLayout
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tw.neara.core.CareState
import tw.neara.core.FaceButton
import tw.neara.core.Mood
import tw.neara.core.Phones
import tw.neara.core.YesNo
import tw.neara.core.buttonsFor
import tw.neara.core.idleCaption
import tw.neara.core.moodFor
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 機器人主畫面：開了就自動開始監測（不需要按任何按鈕）。
 * 長輩看到的是表情臉（照設計稿）；鏡頭畫面與偵測資訊在「維護面板」，長按上方狀態列 2 秒打開。
 * 螢幕保持常亮；可設為系統預設主畫面，開機直接進入。
 */
class MainActivity : AppCompatActivity(), CareUi {
    private lateinit var prefs: Prefs
    private lateinit var voice: Voice
    private lateinit var cloud: Cloud
    private lateinit var care: CareController
    private var analyzer: PoseAnalyzer? = null
    private val cameraExec = Executors.newSingleThreadExecutor()
    private var started = false

    private lateinit var root: View
    private lateinit var face: FaceView
    private lateinit var stateView: TextView
    private lateinit var statusDot: View
    private lateinit var clockView: TextView
    private lateinit var bubbleView: TextView
    private lateinit var detailView: TextView
    private lateinit var pairingView: TextView
    private lateinit var btnLeft: Button
    private lateinit var btnRight: Button
    private lateinit var debugLayer: View
    private lateinit var infoView: TextView
    private lateinit var debugPairing: TextView
    private lateinit var overlay: OverlayView
    private lateinit var chassisStatus: TextView
    private lateinit var voiceStatus: TextView
    private lateinit var btnPause: Button
    private var chassisState = "—"

    private var current = CareState.IDLE
    private var bubbleText: String? = null
    private var pairingCode: String? = null
    private var isPaired: Boolean? = null
    private var flash: ValueAnimator? = null

    // 視訊通話
    private lateinit var ringLayer: View
    private lateinit var callLayer: View
    private lateinit var ringText: TextView
    private lateinit var callText: TextView
    private var videoCall: VideoCall? = null
    private var callId: String? = null
    private var callFrom = ""
    private var ringtone: Ringtone? = null
    /** 機器人打出去、對方還沒接時的「嘟—嘟—」回鈴聲。 */
    private var ringback: ToneGenerator? = null
    /** 這通視訊是機器人打出去的（長輩說「打給女兒」）。 */
    private var outgoing = false
    /** 響鈴畫面現在是哪一種：視訊（video）或一般電話（phone）。 */
    private var ringKind: String? = null

    // 一般電話（SIM 卡）
    private var phone: PhoneWatcher? = null
    private var phoneAskJob: kotlinx.coroutines.Job? = null
    private var videoAskJob: kotlinx.coroutines.Job? = null
    private var phoneCallerKnown = false

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true && res[Manifest.permission.RECORD_AUDIO] == true) startAll()
        else bubble("需要相機與麥克風權限才能照護長輩，請到系統設定開啟。")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        face = findViewById(R.id.face)
        stateView = findViewById(R.id.state)
        statusDot = findViewById(R.id.statusDot)
        clockView = findViewById(R.id.clock)
        bubbleView = findViewById(R.id.bubble)
        detailView = findViewById(R.id.detail)
        pairingView = findViewById(R.id.pairing)
        btnLeft = findViewById(R.id.btnLeft)
        btnRight = findViewById(R.id.btnRight)
        debugLayer = findViewById(R.id.debugLayer)
        infoView = findViewById(R.id.info)
        debugPairing = findViewById(R.id.debugPairing)
        overlay = findViewById(R.id.overlay)
        ringLayer = findViewById(R.id.ringLayer)
        callLayer = findViewById(R.id.callLayer)
        ringText = findViewById(R.id.ringText)
        callText = findViewById(R.id.callText)
        findViewById<Button>(R.id.btnAnswer).setOnClickListener { if (ringKind == "phone") acceptPhone(phoneCallerKnown) else callId?.let { answer(it) } }
        findViewById<Button>(R.id.btnDecline).setOnClickListener { if (ringKind == "phone") declinePhone() else decline() }
        findViewById<Button>(R.id.btnHangup).setOnClickListener { endCall(notify = true) }

        prefs = Prefs(this)
        voice = Voice(this, prefs)
        voice.onSpeaking = { face.talking = it }
        cloud = Cloud(prefs, filesDir)
        care = CareController(lifecycleScope, prefs, voice, cloud, this, HealthSync(this, prefs)) { analyzer?.lastBitmap }
        care.liveFactory = { info, ev ->
            LiveChat(this, info, ev, LiveChat.Mic(recognition = prefs.liveMic == "recognition", agc = prefs.liveAgc,
                meter = { row -> care.vision?.recordWake(row) }))
        }
        // 確認「是不是人」的分割模型（背景載入，載不到就照舊只用骨架）
        lifecycleScope.launch(Dispatchers.Default) {
            val seg = PersonSegmenter.create(this@MainActivity)
            withContext(Dispatchers.Main) {
                care.segmenter = seg
                log(if (seg != null) "人像確認模型已載入" else "人像確認模型載入失敗，暫時只用骨架判斷")
            }
        }

        btnLeft.setOnClickListener { onFaceButton(buttonsFor(current).first) }
        btnRight.setOnClickListener { onFaceButton(buttonsFor(current).second) }
        // 維護面板：長按狀態列（長輩不容易誤觸）
        findViewById<View>(R.id.statusRow).setOnLongClickListener { debugLayer.visibility = View.VISIBLE; true }
        findViewById<Button>(R.id.btnCloseDebug).setOnClickListener { debugLayer.visibility = View.GONE }
        findViewById<Button>(R.id.btnTest).setOnClickListener { if (started) { debugLayer.visibility = View.GONE; care.testFall() } }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        chassisStatus = findViewById(R.id.chassisStatus)
        voiceStatus = findViewById(R.id.voiceStatus)
        btnPause = findViewById(R.id.btnPause)
        btnPause.setOnClickListener { setChassisPaused(!prefs.chassisPaused) }
        // 方向測試（後面要淨空）：日誌會記下送出的是前進還是後退，對照 S6 實際往哪走
        findViewById<Button>(R.id.btnTestFwd).setOnClickListener {
            log("測試：送出「前進 1 秒」"); care.cameraMoving(1000); lifecycleScope.launch { runCatching { care.chassis.forward(1000) }.onFailure { log("前進失敗：${it.message}") } }
        }
        // 邊轉邊看測試：跟「跟著人」一樣每 0.4 秒送一小段，連送 2 秒；記下每段底盤的回應和花了多久，對照實際有沒有動
        fun servoTest(label: String, rot: Double, v: Double) {
            log("測試邊轉邊看：$label 開始")
            care.cameraMoving(3000)
            lifecycleScope.launch {
                val t0 = System.currentTimeMillis()
                var i = 0
                while (System.currentTimeMillis() - t0 < 2000) {
                    val s = System.currentTimeMillis()
                    val r = runCatching { care.chassis.drive(rot, v) }.getOrElse { "失敗：${it.message}" }
                    val took = System.currentTimeMillis() - s
                    i++
                    log("測試邊轉邊看 #$i（${s - t0}ms 送出，花 ${took}ms）：$r")
                    kotlinx.coroutines.delay((400 - took).coerceAtLeast(0))
                }
                val r = runCatching { care.chassis.drive(0.0, 0.0) }.getOrElse { "失敗：${it.message}" }
                log("測試邊轉邊看：$label 結束，送出停：$r")
            }
        }
        findViewById<Button>(R.id.btnTestServoTurn).setOnClickListener { servoTest("左轉 2 秒", 90.0, 0.0) }
        findViewById<Button>(R.id.btnTestServoRight).setOnClickListener { servoTest("右轉 2 秒", -90.0, 0.0) }
        findViewById<Button>(R.id.btnCalib).setOnClickListener { if (started) care.startCalibration() }
        findViewById<Button>(R.id.btnTestServoFwd).setOnClickListener { servoTest("前進 2 秒", 0.0, 0.12) }
        // 喚醒測試：60 秒內只數聽到幾次喚醒詞（不開始聊天），現場比較靈敏度、收音模式用
        findViewById<Button>(R.id.btnWakeTest).setOnClickListener { b ->
            if (wakeTestUntil > System.currentTimeMillis()) return@setOnClickListener
            wakeTestCount = 0; wakeTestUntil = System.currentTimeMillis() + 60_000
            log("喚醒測試開始（靈敏度：${prefs.wakeSensitivity}、收音：${prefs.micSource}）")
            lifecycleScope.launch {
                while (System.currentTimeMillis() < wakeTestUntil) {
                    (b as Button).text = "喚醒測試中：聽到 $wakeTestCount 次（剩 ${(wakeTestUntil - System.currentTimeMillis()) / 1000} 秒）"
                    delay(500)
                }
                (b as Button).text = "喚醒測試：上次聽到 $wakeTestCount 次（再按一次重測）"
                log("喚醒測試結束：60 秒內聽到 $wakeTestCount 次（靈敏度：${prefs.wakeSensitivity}）")
            }
        }
        findViewById<Button>(R.id.btnTestBack).setOnClickListener {
            log("測試：送出「後退 1 秒」"); care.cameraMoving(1000); lifecycleScope.launch { runCatching { care.chassis.backward(1000) }.onFailure { log("後退失敗：${it.message}") } }
        }

        // 視訊來電：推播（FCM）或心跳都會送到這裡
        lifecycleScope.launch { CallBus.calls.collect { onIncoming(it) } }
        lifecycleScope.launch { DemoBus.requests.collect { if (::care.isInitialized) care.demoFall(it) } }
        runCatching { FirebaseMessaging.getInstance().token.addOnSuccessListener { prefs.fcmToken = it } }
            .onFailure { Log.w(CareController.TAG, "沒有 google-services.json：視訊來電改由心跳偵測（最多延遲 1 分鐘）") }

        lifecycleScope.launch {
            while (true) { clockView.text = SimpleDateFormat("HH:mm", Locale.TAIWAN).format(Date()); refreshIdleCaption(); delay(30_000) }
        }
        state(CareState.IDLE)

        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (prefs.autoCall) perms += Manifest.permission.CALL_PHONE // 警報時用 SIM 卡撥給家人（拒絕也能照常運作）
        // 家人來電：認出是誰（電話狀態＋通話紀錄看號碼）、幫長輩接起來（接聽電話）。拒絕也能照常運作，只是不會幫忙接
        perms += listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.ANSWER_PHONE_CALLS)
        if (prefs.chassis == "tobbie") {
            if (Build.VERSION.SDK_INT >= 31) perms += listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startAll()
        else askPerms.launch(perms.toTypedArray())
        debugOpen(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        debugOpen(intent)
    }

    /** 只有開發版：模擬器檢查腳本用 adb 直接打開某個畫面（--es neara_open settings｜settings_advanced｜debug）。 */
    private fun debugOpen(i: Intent?) {
        if (!BuildConfig.DEBUG) return
        when (i?.getStringExtra("neara_open")) {
            "settings" -> startActivity(Intent(this, SettingsActivity::class.java))
            "settings_advanced" -> startActivity(Intent(this, SettingsActivity::class.java).putExtra("advanced", true))
            "debug" -> debugLayer.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        if (prefs.kioskLock) runCatching { startLockTask() } // 螢幕固定：長者不會不小心跳出 App
        // 展示模式：底座一律暫停（不跟著觀眾轉）
        if (prefs.demoMode && !prefs.chassisPaused && ::care.isInitialized) { setChassisPaused(true); log("展示模式：底座已暫停") }
        // 辨識紀錄：從設定頁回來時依開關開或關
        if (::care.isInitialized) {
            if (prefs.visionLog && care.vision == null) { care.vision = VisionRecorder(this); log("辨識紀錄：開始記錄") }
            else if (!prefs.visionLog && care.vision != null) { care.vision?.close(); care.vision = null; log("辨識紀錄：已停止") }
        }
    }

    private fun onFaceButton(b: FaceButton) {
        if (!started) return
        when (b) {
            FaceButton.CHAT -> care.startChat("長輩按下「聊天」")
            FaceButton.END_CHAT -> care.endChatButton()
            FaceButton.OK, FaceButton.OK_NOW -> care.okButton()
            FaceButton.HELP -> care.helpButton()
            FaceButton.CALL_119 -> care.call119()
        }
    }

    private fun startAll() {
        if (started) return
        started = true
        try {
            analyzer = PoseAnalyzer(this) { poses, w, h -> overlay.show(poses, w, h); care.onPoses(poses, w, h) }
        } catch (e: Exception) {
            bubble("姿勢辨識無法啟動，請聯絡安裝人員。"); infoView.text = "姿勢辨識無法啟動：${e.message}"
            return
        }
        startCamera()
        care.start()
        lifecycleScope.launch { faceLoop() }
        // 一直在聽（離線）：叫「小安」開始聊天；聽到救命、跌倒等緊急詞走跌倒詢問
        wake = newWake().also { it.start() }
        voice.onBusy = { b -> runOnUiThread { voiceBusy = b; wake?.pause(micTaken()) } }
        // 維護面板的語音狀態列：叫名字沒反應時，現場一看就知道為什麼
        lifecycleScope.launch { while (true) { voiceStatus.text = "🎤 " + voiceStatusText() + (wake?.levelDb?.let { "　音量 %.0f dB".format(it) } ?: "") + if (care.vision != null) "　📝 紀錄中" else ""; delay(1000) } }
        // 家屬在 App 改了機器人的名字（心跳同步過來）→ 換新的喚醒詞
        lifecycleScope.launch {
            while (true) {
                delay(30_000)
                val w = wake ?: continue
                if (w.wakeWord != prefs.wakeWord) {
                    w.close()
                    wake = newWake().also { it.start(); if (micTaken()) it.pause(true) }
                    log("機器人的名字改成「${prefs.wakeWord}」")
                }
            }
        }
        lifecycleScope.launch {
            val code = cloud.ensureRegistered()
            pairingCode = code
            debugPairing.text = when {
                !cloud.enabled -> "尚未設定雲端後端（設定 → 後端網址）：事件只存在本機"
                code != null -> "家屬配對碼：$code（10 分鐘內有效；設定裡可以重新產生）"
                else -> "雲端連線失敗：${cloud.lastError ?: "未知"}"
            }
            refreshPairing()
        }
        connectChassis()
        phone = PhoneWatcher(this, onRinging = { onPhoneRinging(it) }, onOffhook = { onPhoneOffhook() }, onIdle = { onPhoneIdle() }).also { it.start() }
    }

    // ---------------------------------------------------------------- 一般電話（SIM 卡）來電
    /**
     * 有電話打來：認得的家人說「小美打電話來了，要接嗎？」；不認得的提醒小心詐騙。
     * 長輩說「接」或按「接聽」就接起來（家人開擴音；陌生號碼不開擴音）。跌倒詢問中不打擾；警報中家人打來直接接起來開擴音。
     */
    private fun onPhoneRinging(number: String?) {
        if (!started) return
        val caller = Phones.who(number, ReminderStore.contacts(prefs))
        log("來電：${caller?.name ?: "不在家人名單的號碼"}")
        if (care.inAlert && caller != null) {
            if (phone?.accept() == true) { phone?.speaker(true); log("警報中 ${caller.name} 來電，已自動接聽並開擴音") }
            return
        }
        if (videoCall != null || !care.interruptForPhone()) return
        ringKind = "phone"; phoneCallerKnown = caller != null
        ringText.text = if (caller != null) "${caller.name}\n打電話來" else "不認識的號碼\n小心詐騙"
        ringLayer.visibility = View.VISIBLE
        phoneAskJob?.cancel()
        phoneAskJob = lifecycleScope.launch {
            val yn = care.askYesNo(Phones.ringLine(prefs.elderName.ifBlank { "您" }, caller, number), 5)
            if (ringKind != "phone" || phone?.ringing != true) return@launch
            when (yn) {
                YesNo.YES -> acceptPhone(caller != null)
                YesNo.NO -> declinePhone()
                YesNo.UNKNOWN -> {} // 沒回答就讓它繼續響，長輩也可以按按鈕
            }
        }
    }

    private fun hidePhoneRing() {
        if (ringKind != "phone") return
        ringKind = null; ringLayer.visibility = View.GONE
        phoneAskJob?.cancel(); phoneAskJob = null
    }

    private fun acceptPhone(speaker: Boolean) {
        hidePhoneRing(); voice.stopSpeaking(); voice.cancelListening()
        val p = phone ?: return
        if (p.accept()) { if (speaker) p.speaker(true) } else log("沒辦法幫忙接聽：請允許「接聽電話」權限")
    }

    private fun declinePhone() {
        hidePhoneRing(); voice.stopSpeaking(); voice.cancelListening()
        if (phone?.decline() != true) log("這支手機不能幫忙拒接，讓它響到停")
    }

    /** 通話中（接起來或自己撥出去）：讓出麥克風、暫停離線聆聽。 */
    private fun onPhoneOffhook() {
        hidePhoneRing(); voice.stopSpeaking(); voice.cancelListening()
        care.inCall = true
        wake?.pause(true)
    }

    private fun onPhoneIdle() {
        hidePhoneRing()
        phone?.speaker(false)
        if (videoCall == null) { care.inCall = false; wake?.pause(micTaken()) }
    }

    // ---------------------------------------------------------------- 人臉辨識（家屬同意才啟動）
    private var faces: FaceRecognizer? = null
    private var wakeTestUntil = 0L
    private var wakeTestCount = 0
    private var wake: WakeListener? = null

    private suspend fun faceLoop() {
        while (true) {
            delay(1500)
            if (!prefs.faceConsent) {
                // 家屬關掉同意：刪掉手機上的臉部資料
                faces?.let { it.wipe(); it.close(); faces = null; log("已關閉人臉辨識並刪除臉部資料") }
                if (FaceRecognizer.enrolledNames(this).isNotEmpty()) java.io.File(filesDir, "faces.json").delete()
                prefs.enrollName = ""
                continue
            }
            val fr = faces ?: runCatching { FaceRecognizer(this, prefs) }.onFailure { log("人臉辨識無法啟動：${it.message}") }.getOrNull()?.also { faces = it } ?: continue
            // 設定頁刪掉某人時檔案會變，重新載入
            if (FaceRecognizer.enrolledNames(this) != fr.names) { fr.close(); faces = null; continue }
            if (prefs.enrollName.isNotBlank()) { enroll(fr, prefs.enrollName); prefs.enrollName = ""; continue }
            if (fr.names.isEmpty() || care.state != tw.neara.core.CareState.MONITOR && care.state != tw.neara.core.CareState.CHAT) continue
            val bmp = analyzer?.lastBitmap ?: continue
            val res = withContext(Dispatchers.Default) { runCatching { fr.recognizeAt(bmp) }.getOrDefault(emptyList()) }
            if (res.isNotEmpty()) { care.onFaces(res.map { it.first }); care.onFacesAt(res, fr.names) }
        }
    }

    /** 登記一個人：請他看著螢幕，收 15 組正面的臉（最多等 25 秒）。 */
    private suspend fun enroll(fr: FaceRecognizer, name: String) {
        val hello = "${name}，請看著我的臉，保持不動幾秒鐘。"
        bubble(hello); voice.speak(hello)
        val samples = mutableListOf<DoubleArray>()
        val until = System.currentTimeMillis() + 25_000
        while (samples.size < 15 && System.currentTimeMillis() < until) {
            delay(400)
            val bmp = analyzer?.lastBitmap ?: continue
            val sigs = withContext(Dispatchers.Default) { runCatching { fr.signatures(bmp) }.getOrDefault(emptyList()) }
            if (sigs.size == 1) samples += sigs[0] // 畫面裡只有一張臉才收，避免收到別人
            infoView.text = "登記 $name：${samples.size} / 15"
        }
        val done = if (samples.size >= 8) { fr.enroll(name, samples); "好，我記住${name}了！" } else "我看不清楚，請靠近一點、臉朝著我，再試一次。"
        bubble(done); voice.speak(done); delay(3000); bubble(null)
        log("登記人臉 $name：${samples.size} 組${if (samples.size >= 8) "，完成" else "，失敗"}")
    }

    private fun connectChassis() {
        val ch = Chassis.create(this, prefs)
        care.chassis = ch
        if (ch is NoChassis) { showChassis("沒有底盤（只用手機）"); return }
        showChassis("${ch.name} 連線中…")
        lifecycleScope.launch {
            runCatching { ch.connect() }
                .onSuccess {
                    log("${ch.name} 已連線"); showChassis("${ch.name} 已連線")
                    muteChassis(ch)
                    if (prefs.chassisPaused) runCatching { ch.endRemote() } // 重開 App 時還是暫停中
                }
                .onFailure { log("${ch.name} 連線失敗：${it.message}"); showChassis("${ch.name} 連線失敗：${it.message}") }
        }
    }

    /** 喚醒詞聆聽：遠距離收音放大、收音模式都看設定頁；辨識紀錄開著時每秒記一筆音量。 */
    private fun newWake() = WakeListener(this, prefs.wakeWord,
        onWake = { runOnUiThread {
            if (wakeTestUntil > System.currentTimeMillis()) { wakeTestCount++; wakeHeard() } // 喚醒測試中：只數、叮一聲，不開始聊天
            else care.onWakeWord()
        } },
        onEmergency = { w -> runOnUiThread { care.onHeardEmergency(w) } },
        log = { log(it) },
        agcOn = { prefs.wakeAgc },
        sourceName = { prefs.micSource },
        sensitivity = { prefs.wakeSensitivity },
    ).also { w ->
        w.meter = { row -> care.vision?.recordWake(row) }
        w.trace = { line -> care.vision?.recordLine(System.currentTimeMillis(), line) }
        w.ignore = { label -> voice.speakingText?.contains(label) == true } // 機器人自己正在說這個詞
        w.onHangUp = { // 通話中或等對方接時說「小安，掛掉」
            if (videoCall != null) { log("長輩說要掛掉視訊"); endCall(notify = true); lifecycleScope.launch { voice.speak("好，掛掉了。") } }
        }
    }

    private fun voiceStatusText(): String {
        val w = wake ?: return "離線語音還沒啟動"
        w.problem?.let { return it }
        return when {
            w.listening -> "待命中：叫「${w.wakeWord}」就會回應"
            care.inCall -> "忙碌：視訊／電話中，暫時不聽名字"
            care.liveActive -> "即時聊天中（直接說話就好，不用叫名字）"
            care.state == CareState.CHAT -> "忙碌：聊天中（機器人在說話或在聽你說）"
            care.state in setOf(CareState.SUSPECT, CareState.NAVIGATE, CareState.CONFIRM) -> "忙碌：跌倒詢問中，暫時不聽名字"
            care.state == CareState.ALERT -> "忙碌：警報中"
            else -> "忙碌：機器人說話中"
        }
    }

    /** 維護面板固定顯示底盤狀態，加上暫停中與否。 */
    private fun showChassis(state: String) = runOnUiThread {
        chassisState = state
        chassisStatus.text = "底盤：$state" + when { prefs.demoMode -> "（展示模式：底座不動；跌倒照常通知家人，不打電話）"; prefs.chassisPaused -> "（暫停中：不動；鏡頭偵測的跌倒不通知家人，長輩自己求救照常通知）"; else -> "" }
        btnPause.text = if (prefs.chassisPaused) "恢復底盤" else "暫停底盤"
    }

    /**
     * 連上底盤就把 S6 本身的語音關掉（它一直報「開始遙控」很吵）；先記下原本的音量，App 關閉時還原。
     * 讀到 0（例如上次 App 當掉沒還原）就不覆蓋記下的音量。
     */
    private suspend fun muteChassis(ch: Chassis) {
        runCatching { ch.volume()?.let { if (it > 0) prefs.s6SavedVolume = it }; ch.setVolume(0) }
            .onFailure { log("關掉 S6 語音失敗：${it.message}") }
    }

    /**
     * 暫停底盤（調整 App、測試時用）：S6 不動；跌倒照常偵測，但不通知家人、不打電話。
     * 重開 App 也維持暫停，要按「恢復底盤」才恢復。（S6 語音平常就是關的，不用在這裡處理。）
     */
    private fun setChassisPaused(paused: Boolean) {
        prefs.chassisPaused = paused
        val ch = care.chassis
        lifecycleScope.launch {
            if (paused) { runCatching { ch.endRemote() }; log("底盤已暫停") } else log("底盤已恢復")
            showChassis(chassisState)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val previewView = findViewById<PreviewView>(R.id.preview)
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(cameraExec) { proxy -> analyzer?.analyze(proxy) ?: proxy.close() }
            // 設定的鏡頭沒有（例如模擬器、某些手機沒有前鏡頭）就改用另一顆；兩顆都沒有也不閃退，只是無法偵測
            val front = CameraSelector.DEFAULT_FRONT_CAMERA; val back = CameraSelector.DEFAULT_BACK_CAMERA
            val has = { s: CameraSelector -> runCatching { provider.hasCamera(s) }.getOrDefault(false) }
            val want = if (prefs.useFrontCamera) front else back
            val other = if (prefs.useFrontCamera) back else front
            val selector = when {
                has(want) -> want
                has(other) -> other.also { log("找不到${if (prefs.useFrontCamera) "前" else "後"}鏡頭，改用另一顆") }
                else -> null
            }
            if (selector == null) {
                log("這支手機沒有可用的鏡頭：跌倒偵測無法運作")
                bubble("找不到鏡頭，請聯絡安裝人員。")
                return@addListener
            }
            overlay.mirror = selector == front
            care.frontCamera = selector == front
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview, analysis)
            }.onFailure { log("鏡頭無法啟動：${it.message}"); bubble("鏡頭無法啟動，請聯絡安裝人員。") }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------------------------------------------------------------- 表情臉
    private data class Look(val bg: String, val accent: String, val label: String)
    private fun lookOf(s: CareState) = when (moodFor(s)) {
        Mood.WORRIED -> Look("#2A2416", "#F2B84B", if (s == CareState.NAVIGATE) "偵測到疑似跌倒・正在過去" else "偵測到疑似跌倒・正在確認")
        Mood.ALARM -> Look("#B3261E", "#FFFFFF", "已通知家人")
        Mood.HAPPY -> Look("#10201E", "#5FC79A", "聊天中")
        Mood.SLEEP -> Look("#10201E", "#8FB8B1", "啟動中")
        Mood.CALM -> Look("#10201E", "#5FC79A", "守護中")
    }

    private fun styleButton(b: Button, fb: FaceButton) {
        val (bg, fg) = when (fb) {
            FaceButton.CHAT -> "#1F6F66" to "#FFFFFF"
            FaceButton.END_CHAT -> "#24403C" to "#E3F1EE"
            FaceButton.OK -> "#2E7D4F" to "#FFFFFF"
            FaceButton.HELP -> "#B3261E" to "#FFFFFF"
            FaceButton.CALL_119 -> "#FFFFFF" to "#B3261E"
            FaceButton.OK_NOW -> "#8C1D18" to "#FFFFFF"
        }
        b.text = fb.label
        b.backgroundTintList = ColorStateList.valueOf(Color.parseColor(bg))
        b.setTextColor(Color.parseColor(fg))
    }

    override fun state(s: CareState) = runOnUiThread {
        current = s
        wake?.pause(micTaken()) // 進出警報時，重新決定離線聆聽要不要讓出麥克風
        val look = lookOf(s)
        face.mood = moodFor(s)
        stateView.text = look.label
        stateView.setTextColor(Color.parseColor(if (s == CareState.ALERT) "#FFFFFF" else "#8FB8B1"))
        statusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor(look.accent))
        val (l, r) = buttonsFor(s)
        styleButton(btnLeft, l); styleButton(btnRight, r)
        flash?.cancel(); flash = null
        if (s == CareState.ALERT) {
            // 警報：背景在深紅與紅之間閃（1.6 秒一次）
            flash = ValueAnimator.ofObject(ArgbEvaluator(), Color.parseColor("#8C1D18"), Color.parseColor("#B3261E")).apply {
                duration = 800; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
                addUpdateListener { root.setBackgroundColor(it.animatedValue as Int) }
                start()
            }
        } else {
            root.setBackgroundColor(Color.parseColor(look.bg))
            detailView.visibility = View.GONE
        }
        bubbleView.setTextColor(Color.parseColor(if (moodFor(s) == Mood.WORRIED) "#FFF1D6" else if (s == CareState.ALERT) "#FFFFFF" else "#E3F1EE"))
        refreshIdleCaption()
        refreshPairing()
    }

    private fun refreshIdleCaption() {
        if (bubbleText.isNullOrBlank()) {
            bubbleView.text = if (current in setOf(CareState.MONITOR, CareState.COOLDOWN))
                idleCaption(prefs.elderName.ifBlank { "您" }, Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) else ""
        }
    }

    private fun refreshPairing() {
        pairingView.text = when {
            current == CareState.ALERT -> ""
            isPaired == false && pairingCode != null -> "家屬配對碼：$pairingCode\n請在家屬 App 輸入（10 分鐘內有效）"
            else -> "鏡頭只分析身體姿勢，不錄影"
        }
    }

    /** 麥克風被占用（機器人說話或在聽、即時語音、通話中）時，離線喚醒詞要暫停。 */
    @Volatile private var voiceBusy = false
    @Volatile private var liveBusy = false
    // 警報中機器人說話時，離線聆聽照樣聽（才聽得到「救護車」；機器人自己說出口的詞會略過）
    private fun micTaken() = (voiceBusy && !(::care.isInitialized && care.alerting)) || liveBusy || care.inCall
    override fun micBusy(busy: Boolean) = runOnUiThread { liveBusy = busy; wake?.pause(micTaken()) }
    /** 撥 119 前倒數：大按鈕「取消」，sec 秒內沒按就回傳 true（撥）。 */
    override suspend fun ambulanceCountdown(sec: Int): Boolean {
        val result = kotlinx.coroutines.CompletableDeferred<Boolean>()
        runOnUiThread {
            val btn = Button(this).apply {
                text = "取消撥打 119（$sec）"; textSize = 32f; setPadding(48, 48, 48, 48)
                backgroundTintList = ColorStateList.valueOf(Color.parseColor("#B3261E")); setTextColor(Color.WHITE)
            }
            val dlg = android.app.AlertDialog.Builder(this).setTitle("正在幫您打 119").setView(btn).setCancelable(false).create()
            btn.setOnClickListener { result.complete(false); dlg.dismiss() }
            dlg.show()
            lifecycleScope.launch {
                for (left in sec downTo 1) { if (result.isCompleted) return@launch; btn.text = "取消撥打 119（$left）"; delay(1000) }
                if (result.complete(true)) dlg.dismiss()
            }
        }
        return result.await()
    }

    override fun wakeHeard() {
        runCatching {
            val t = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 70)
            t.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 200)
            lifecycleScope.launch { delay(400); t.release() }
        }
        runOnUiThread { info("聽到了，連線中…") }
    }

    override fun paired(yes: Boolean) = runOnUiThread {
        if (isPaired == yes) return@runOnUiThread
        isPaired = yes
        if (!yes && pairingCode == null) lifecycleScope.launch { pairingCode = cloud.ensureRegistered(); refreshPairing() }
        refreshPairing()
    }

    override fun info(text: String) = runOnUiThread { infoView.text = text }
    override fun bubble(text: String?) = runOnUiThread {
        bubbleText = text
        if (text.isNullOrBlank()) refreshIdleCaption() else bubbleView.text = text
    }
    override fun alarm(show: Boolean, text: String) = runOnUiThread {
        detailView.visibility = if (show && text.isNotBlank()) View.VISIBLE else View.GONE
        detailView.text = text
    }
    override fun log(text: String) {
        Log.i(CareController.TAG, text)
        if (::care.isInitialized) care.vision?.recordLine(System.currentTimeMillis(), text) // 辨識紀錄打開時，另存一份到檔案
        runOnUiThread { infoView.text = text }
    }

    /** 有 SIM 卡、而且連上電信網路（有電信業者代碼）才算能打電話；插了卡但沒開通、沒訊號都不算。 */
    override fun canPhoneCall(): Boolean = runCatching {
        val tm = getSystemService(android.telephony.TelephonyManager::class.java)
        tm.simState == android.telephony.TelephonyManager.SIM_STATE_READY && !tm.networkOperator.isNullOrBlank()
    }.getOrDefault(false)

    override fun placeCall(name: String, phone: String): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return false
        // 沒插 SIM 卡（或還沒開通）就不撥一般電話：不然會解除螢幕固定、跳出撥號畫面又馬上失敗。家人仍會收到推播與 LINE。
        // 緊急電話（119／112／110）沒有 SIM 卡也能撥，照撥。
        val emergency = phone in setOf("119", "112", "110")
        if (!emergency && !canPhoneCall()) return false // 沒卡、沒開通、沒訊號：不撥（不然會跳出撥號畫面又馬上失敗）
        return runCatching {
            // 螢幕固定模式下系統可能擋住通話畫面，撥號前先解除固定（回到 App 時 onResume 會再固定）
            if (prefs.kioskLock) runCatching { stopLockTask() }
            val tm = getSystemService(TelecomManager::class.java)
            val extras = Bundle().apply { putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true) } // 開擴音，長輩不用拿手機
            tm.placeCall(Uri.fromParts("tel", phone, null), extras)
        }.isSuccess
    }

    // ---------------------------------------------------------------- 視訊通話
    private fun onIncoming(c: IncomingCall) {
        if (!started || outgoing || c.callId == callId || videoCall?.active == true) return
        callId = c.callId; callFrom = c.fromName
        ringKind = "video"
        if (c.autoAnswer) { answer(c.callId); return } // 警報中：家人直接看到現場
        val canAsk = care.interruptForPhone() // 聊天中（含即時語音）先停下來，麥克風和喇叭讓給視訊；跌倒詢問中不問
        ringText.text = "${c.fromName}\n想跟您視訊"
        ringLayer.visibility = View.VISIBLE
        ringtone = runCatching { RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)) }.getOrNull()
        ringtone?.play()
        val id = c.callId
        // 用說的接聽：問的時候先停鈴聲（才聽得到），說「好／接」就接、「不要」就拒接；沒聽到就繼續響，約 10 秒後再問，直到 45 秒沒接。按鈕照常可用
        videoAskJob?.cancel()
        if (canAsk) videoAskJob = lifecycleScope.launch {
            var first = true
            while (callId == id && videoCall == null && ringKind == "video") {
                ringtone?.stop()
                val yn = care.askYesNo(
                    if (first) "${prefs.elderName.ifBlank { "您" }}，${c.fromName}打視訊來了，要接嗎？" else "${c.fromName}還在等您，要接視訊嗎？", 6)
                first = false
                if (callId != id || videoCall != null || ringKind != "video") break
                when (yn) {
                    YesNo.YES -> { log("長輩說要接 ${c.fromName} 的視訊"); answer(id); break }
                    YesNo.NO -> { log("長輩說不接 ${c.fromName} 的視訊"); decline(); break }
                    YesNo.UNKNOWN -> { ringtone?.play(); delay(10_000) }
                }
            }
        }
        lifecycleScope.launch { delay(45_000); if (callId == id && videoCall == null) stopRinging().also { callId = null } } // 45 秒沒接
    }

    /**
     * 機器人打視訊給家人（家人有裝家屬 App）：先加入頻道等，家人手機收到推播、打開 App 接聽就接通。
     * 響 45 秒沒接、或家人按拒接 → 掛掉，跟長輩說晚點再打。長輩可以按「掛斷」取消。
     */
    override fun videoCallFamily(name: String, to: String) {
        runOnUiThread {
            if (videoCall != null || callId != null) { lifecycleScope.launch { voice.speak("現在正在通話中喔。") }; return@runOnUiThread }
            care.inCall = true
            wake?.pause(true)
            outgoing = true; callFrom = name
            callText.text = "正在打視訊給 $name…"
            callLayer.visibility = View.VISIBLE
            lifecycleScope.launch {
                val r = cloud.outgoingCall(to)
                if (r == null || !r.has("token")) {
                    log("打視訊給 $name 失敗：${cloud.lastError}")
                    endCall(notify = false)
                    val err = cloud.lastError ?: ""
                    voice.speak(when {
                        err.contains("收不到通知") -> "${name}的家屬 App 現在收不到通知，我沒辦法打視訊給他。請家人打開 App 檢查通知。"
                        err.contains("App") -> "${name}還沒有裝家屬 App，我沒辦法打視訊給他。"
                        else -> "現在打不過去，晚點再試試看好嗎？"
                    })
                    return@launch
                }
                val id = r.getString("callId")
                callId = id
                var joined = false
                val vc = VideoCall(this@MainActivity, findViewById<FrameLayout>(R.id.remoteVideo),
                    onEvent = { msg -> runOnUiThread { if (joined) callText.text = "與 $callFrom 視訊中｜$msg" } },
                    onRemoteLeft = { endCall(notify = true) },
                    onRemoteJoined = { joined = true; stopRingback(); callText.text = "與 $callFrom 視訊中" },
                    onMicPcm = { pcm, n, rate -> wake?.feedCall(pcm, n, rate) })
                runCatching { vc.join(r.getString("appId"), r.getString("channel"), r.getString("token"), r.getInt("uid")) }
                    .onFailure { log("視訊無法啟動：${it.message}"); endCall(notify = true); voice.speak("現在打不過去，晚點再試試看好嗎？"); return@launch }
                videoCall = vc
                wake?.startCallListening() // 等對方接、通話中都可以說「小安，掛掉」
                analyzer?.frameTap = { vc.pushFrame(it) } // 家人接起來就看得到長輩；跌倒偵測繼續
                ringback = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 60).also { it.startTone(ToneGenerator.TONE_SUP_RINGTONE) } }.getOrNull()
                log("打視訊給 $name（推播 ${r.optInt("pushed")} 支手機）")
                // 每 3 秒看一次：家人拒接、沒接（45 秒）
                val start = System.currentTimeMillis()
                while (callId == id && !joined) {
                    delay(3000)
                    if (callId != id || joined) break
                    val st = cloud.callAction(id, "status")?.optString("status")
                    val timeUp = System.currentTimeMillis() - start > 46_000
                    if (st == "declined" || st == "missed" || st == "ended" || timeUp) {
                        endCall(notify = st != "declined")
                        voice.speak(if (st == "declined") "${name}現在不方便接，晚點再打好嗎？" else "${name}現在沒接，晚點再打好嗎？")
                        break
                    }
                }
            }
        }
    }

    private fun stopRingback() { ringback?.let { runCatching { it.stopTone(); it.release() } }; ringback = null }

    private fun stopRinging() {
        ringtone?.stop(); ringtone = null
        if (ringKind == "video") { ringKind = null; ringLayer.visibility = View.GONE }
        videoAskJob?.cancel(); videoAskJob = null // 按了按鈕、接起來或響完：停止用說的詢問
    }

    private fun answer(id: String) {
        stopRinging()
        lifecycleScope.launch {
            val r = cloud.callAction(id, "answer")
            if (r == null || !r.has("token")) {
                Toast.makeText(this@MainActivity, "這通視訊已經結束了", Toast.LENGTH_LONG).show(); callId = null; return@launch
            }
            voice.stopSpeaking(); voice.cancelListening()
            val vc = VideoCall(this@MainActivity, findViewById<FrameLayout>(R.id.remoteVideo),
                onEvent = { msg -> runOnUiThread { callText.text = "與 $callFrom 視訊中｜$msg" } },
                onRemoteLeft = { endCall(notify = true) },
                onMicPcm = { pcm, n, rate -> wake?.feedCall(pcm, n, rate) })
            runCatching { vc.join(r.getString("appId"), r.getString("channel"), r.getString("token"), r.getInt("uid")) }
                .onFailure { log("視訊無法啟動：${it.message}"); cloud.callAction(id, "end"); callId = null; return@launch }
            videoCall = vc
            wake?.startCallListening()
            analyzer?.frameTap = { vc.pushFrame(it) } // 同一個鏡頭畫面給視訊；跌倒偵測繼續
            care.inCall = true
            wake?.pause(true)
            callText.text = "與 $callFrom 視訊中"
            callLayer.visibility = View.VISIBLE
        }
    }

    private fun decline() {
        val id = callId ?: return
        stopRinging(); callId = null
        lifecycleScope.launch { cloud.callAction(id, "decline") }
    }

    private fun endCall(notify: Boolean) {
        val id = callId
        stopRingback(); outgoing = false
        analyzer?.frameTap = null
        wake?.stopCallListening()
        videoCall?.leave(); videoCall = null
        care.inCall = false
        wake?.pause(micTaken())
        callLayer.visibility = View.GONE
        callId = null
        if (notify && id != null) lifecycleScope.launch { cloud.callAction(id, "end") }
    }

    override fun onDestroy() {
        endCall(notify = true)
        stopRinging()
        flash?.cancel()
        phone?.stop()
        care.chassis.closeAndRestore(prefs.s6SavedVolume.coerceIn(10, 100)) // App 關閉：S6 音量還原
        care.vision?.close()
        care.stop(); wake?.close(); voice.shutdown(); analyzer?.close(); cameraExec.shutdown(); care.segmenter?.close()
        super.onDestroy()
    }

    /** 從設定頁回來：重新套用底盤設定。 */
    override fun onRestart() {
        super.onRestart()
        if (started) {
            // 換掉 S6（改成別的底盤或不用底盤）才把 S6 音量還原；還是 S6 的話新連線會再關掉
            if (care.chassis is S6Chassis && prefs.chassis != "s6") care.chassis.closeAndRestore(prefs.s6SavedVolume.coerceIn(10, 100))
            else care.chassis.close()
            connectChassis()
        }
    }
}
