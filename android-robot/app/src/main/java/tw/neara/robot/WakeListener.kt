package tw.neara.robot

import android.annotation.SuppressLint
import android.content.Context
import android.icu.text.Transliterator
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import tw.neara.core.AutoGain
import tw.neara.core.WakeRow
import tw.neara.core.WakeWords

/**
 * 一直在聽（離線，在這支手機上）：只認「喚醒詞」和幾個緊急詞，其他聲音一律忽略、不存、不上傳。
 *  - 聽到喚醒詞（預設「小安」）→ onWake：開始聊天
 *  - 聽到緊急詞（救命、跌倒、好痛…）→ onEmergency：走跌倒詢問流程
 * 用開源的 sherpa-onnx 關鍵詞偵測（KWS，Keyword Spotting）：專門做喚醒詞的小模型（WenetSpeech 3.3M，Apache 2.0，
 * 建置時下載到 assets/kws），可以調靈敏度。比原本的 Vosk 一般辨識模型準，不會把雜音湊成字。
 * 機器人自己說話、用 Google 辨識聊天、視訊通話時，要先 pause(true) 把麥克風讓出來。
 * 遠距離收音：自己讀麥克風，先做自動增益（AutoGain，最多 8 倍）再交給模型；設定頁可關、可換收音模式。
 */
class WakeListener(
    private val ctx: Context,
    val wakeWord: String,
    private val onWake: () -> Unit,
    private val onEmergency: (String) -> Unit,
    private val log: (String) -> Unit,
    /** 設定頁「遠距離收音放大」。 */
    private val agcOn: () -> Boolean = { true },
    /** 設定頁「收音模式」：voice_recognition／mic／unprocessed。換了之後下一次重新開始聽時生效。 */
    private val sourceName: () -> String = { "voice_recognition" },
    /** 設定頁「喚醒靈敏度」：low／mid／high。換了之後下一次重新開始聽時生效。 */
    private val sensitivity: () -> String = { "mid" },
) {
    @Volatile private var spotter: KeywordSpotter? = null        // 喚醒詞（照設定的靈敏度）
    @Volatile private var emergSpotter: KeywordSpotter? = null   // 緊急詞（固定「中」）
    private var emergKeywords = ""
    @Volatile private var spotterLevel = ""
    private var keywords = ""
    @Volatile private var worker: Thread? = null
    @Volatile private var record: AudioRecord? = null
    @Volatile private var paused = false
    private val agc = AutoGain()
    /** 收音在背景執行緒；回呼（喚醒、緊急、日誌）一律切回主執行緒。 */
    private val main = Handler(Looper.getMainLooper())
    private fun ui(block: () -> Unit) { main.post(block) }
    /** 現在的收音音量（dBFS，0 最大、-90 沒聲音），給維護面板看；null＝沒在聽。 */
    @Volatile var levelDb: Double? = null; private set
    /** 每秒一筆收音紀錄（辨識紀錄開著時，MainActivity 交給 VisionRecorder 存）。 */
    @Volatile var meter: ((WakeRow) -> Unit)? = null
    @Volatile private var heardThisSec = ""
    @Volatile private var closed = false
    /** 給維護面板的狀態列：模型還沒載好／載入失敗的原因；null＝正常。 */
    @Volatile var problem: String? = "語音模型載入中…"; private set
    /** 現在麥克風是不是在聽喚醒詞。 */
    val listening: Boolean get() = worker != null && !paused

    fun start() {
        Thread({
            runCatching {
                keywords = buildKeywords()
                emergKeywords = WakeWords.emergencyOnly(wakeWord, knownTokens())
                loadSpotter(sensitivity())
            }.onSuccess {
                problem = null
                ui { log("離線語音待命：叫「$wakeWord」就會回應"); if (!paused) listen() }
            }.onFailure { e ->
                problem = "語音模型載入失敗：${e.message}"
                ui { log("離線語音模型載入失敗：${e.message}（聊天仍可按按鈕）") }
            }
        }, "wake-load").start()
    }

    /** 喚醒詞（機器人的名字）＋緊急詞 → 模型要的拼音格式。名字換不出拼音時用預設的「小安」。 */
    private fun knownTokens(): Set<String>? = runCatching {
        ctx.assets.open("kws/tokens.txt").bufferedReader().readLines().map { it.substringBefore(' ') }.toSet()
    }.getOrNull()

    /** 只有喚醒詞（緊急詞另外一個實例）。 */
    private fun buildKeywords(): String {
        val known = knownTokens()
        val wakeTokens = if (wakeWord == WakeWords.DEFAULT_WAKE) WakeWords.DEFAULT_WAKE_TOKENS else runCatching {
            WakeWords.tokensFromPinyin(Transliterator.getInstance("Han-Latin").transliterate(wakeWord))
        }.getOrDefault("")
        WakeWords.wakeOnly(wakeWord, wakeTokens, known)?.let { hangUpKeywords = WakeWords.hangUpOnly(wakeWord, wakeTokens, known); return it }
        ui { log("「$wakeWord」換不出模型認得的拼音，先用「${WakeWords.DEFAULT_WAKE}」當喚醒詞") }
        hangUpKeywords = WakeWords.hangUpOnly(WakeWords.DEFAULT_WAKE, WakeWords.DEFAULT_WAKE_TOKENS, known)
        return WakeWords.wakeOnly(WakeWords.DEFAULT_WAKE, WakeWords.DEFAULT_WAKE_TOKENS, null)!!
    }

    @Synchronized private fun loadSpotter(level: String) {
        if (emergSpotter == null) emergSpotter = KeywordSpotter(ctx.assets, configFor("mid"))
        if (spotter != null && spotterLevel == level) return
        val old = spotter
        spotter = KeywordSpotter(ctx.assets, configFor(level))
        spotterLevel = level
        old?.release()
    }

    private fun configFor(level: String, dir: String = "kws", keywordsFile: String = "$dir/keywords.txt"): KeywordSpotterConfig {
        val s = WakeWords.sensitivity(level)
        val cfg = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$dir/encoder.int8.onnx",
                    decoder = "$dir/decoder.onnx",
                    joiner = "$dir/joiner.int8.onnx",
                ),
                tokens = "$dir/tokens.txt",
                numThreads = 1,
                modelType = "zipformer2",
            ),
            maxActivePaths = 4,
            keywordsFile = keywordsFile,
            keywordsScore = s.score,
            keywordsThreshold = s.threshold,
            numTrailingBlanks = 1,
        )
        return cfg
    }

    @SuppressLint("MissingPermission") // 開機時 MainActivity 已經要過麥克風權限
    @Synchronized private fun listen() {
        if (closed || worker != null || spotter == null) return
        val level = sensitivity()
        if (level != spotterLevel) runCatching { loadSpotter(level) }.onFailure { ui { log("換喚醒靈敏度失敗：${it.message}") } }
        val kws = spotter ?: return
        val src = sourceName()
        val audioSource = when (src) {
            "mic" -> MediaRecorder.AudioSource.MIC
            "unprocessed" -> MediaRecorder.AudioSource.UNPROCESSED
            else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val rate = 16000
        val chunk = rate / 10 // 每次 0.1 秒
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = runCatching { AudioRecord(audioSource, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, chunk * 2 * 4)) }.getOrNull()
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            problem = "麥克風啟動失敗（收音模式：$src）"; ui { log("麥克風啟動失敗（收音模式：$src），可在設定頁換收音模式") }
            return
        }
        val stream: OnlineStream = kws.createStream(keywords)
        if (stream.ptr == 0L) {
            rec.release()
            problem = "喚醒詞設定失敗"; ui { log("喚醒詞設定失敗（$keywords）") }
            return
        }
        val ekws = emergSpotter
        val estream: OnlineStream? = if (ekws != null && emergKeywords.isNotBlank()) ekws.createStream(emergKeywords).takeIf { it.ptr != 0L } else null
        record = rec
        val t = Thread({
            val buf = ShortArray(chunk)
            val f = FloatArray(chunk)
            var secStart = System.currentTimeMillis()
            var secRaw = 0.0; var secOut = 0.0; var secGain = 0.0; var nChunks = 0
            // 記「有人在說話、但沒聽到喚醒詞」：只看音量（比背景大 12 dB 以上連續 0.5 秒），不錄音、不記內容
            var floor = -60.0; var loudFrom = 0L; var loudMax = -90.0; var lastHitAt = 0L; var lastMissLog = 0L
            // 最近 1.5 秒的音量（緊急詞關卡用：真的有人開口，音量會比背景大）
            val recent = ArrayDeque<Pair<Long, Double>>()
            try {
                rec.startRecording()
                while (!Thread.currentThread().isInterrupted && !paused && !closed) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) { if (n < 0) break else continue }
                    val on = agcOn()
                    val st = agc.process(buf, n, on)
                    levelDb = st.rawDb
                    run { val tt = System.currentTimeMillis(); recent.addLast(tt to st.rawDb); while (recent.isNotEmpty() && tt - recent.first().first > EMERG_WINDOW_MS) recent.removeFirst() }
                    secRaw += st.rawDb; secOut += st.outDb; secGain += st.gain; nChunks++
                    for (i in 0 until n) f[i] = buf[i] / 32768f
                    stream.acceptWaveform(if (n == f.size) f else f.copyOf(n), rate)
                    while (kws.isReady(stream)) {
                        kws.decode(stream)
                        val hit = kws.getResult(stream).keyword
                        if (hit.isNotBlank()) { kws.reset(stream); lastHitAt = System.currentTimeMillis(); handle(hit) } // 偵測到之後要重設，不然會一直回報同一個
                    }
                    if (estream != null && ekws != null) {
                        estream.acceptWaveform(if (n == f.size) f else f.copyOf(n), rate)
                        while (ekws.isReady(estream)) {
                            ekws.decode(estream)
                            val hit = ekws.getResult(estream).keyword
                            if (hit.isNotBlank()) {
                                ekws.reset(estream)
                                // 音量關卡：安靜房間把底噪放大後，模型會把雜訊誤認成「救命」（實機 12/22 10:18、10:23）
                                val peak = recent.maxOfOrNull { it.second } ?: -90.0
                                if (peak < floor + EMERG_ABOVE_FLOOR_DB) {
                                    trace?.invoke("離線語音偵測到「$hit」，但沒有人說話的音量（最大 %.0f dB、背景 %.0f dB），當成雜訊略過".format(peak, floor))
                                } else { lastHitAt = System.currentTimeMillis(); handle(hit) }
                            }
                        }
                    }
                    // 背景音量慢慢跟著走；有人說話一段結束後 1.5 秒內沒偵測到喚醒詞就記一筆
                    val tNow = System.currentTimeMillis()
                    if (st.rawDb < floor + 3) floor = floor * 0.95 + st.rawDb * 0.05 else floor += 0.02
                    if (st.rawDb > floor + 12) { if (loudFrom == 0L) { loudFrom = tNow; loudMax = st.rawDb } else loudMax = maxOf(loudMax, st.rawDb) }
                    else if (loudFrom != 0L) {
                        val dur = tNow - loudFrom
                        if (dur >= 500 && dur <= 4000 && tNow - lastHitAt > 1500 && tNow - lastMissLog > 5000) {
                            val (from, peak, fl) = Triple(loudFrom, loudMax, floor)
                            main.postDelayed({
                                if (lastHitAt < from) { lastMissLog = System.currentTimeMillis(); trace?.invoke("有人說話但沒聽到喚醒詞（%.1f 秒、最大 %.0f dB、背景 %.0f dB）".format(dur / 1000.0, peak, fl)) }
                            }, 1500)
                        }
                        loudFrom = 0L
                    }
                    val now = System.currentTimeMillis()
                    if (now - secStart >= 1000 && nChunks > 0) {
                        meter?.invoke(WakeRow(now, secRaw / nChunks, secGain / nChunks, secOut / nChunks, heardThisSec, src, on))
                        heardThisSec = ""; secStart = now; secRaw = 0.0; secOut = 0.0; secGain = 0.0; nChunks = 0
                    }
                }
            } catch (e: Exception) {
                ui { log("離線語音錯誤：${e.message}") }
            } finally {
                runCatching { rec.stop() }; rec.release(); stream.release(); estream?.release(); levelDb = null
                // 自己結束的（麥克風出錯）：清掉並在 1 秒後重新開始聽；被 pause 停掉的不用
                val me = Thread.currentThread()
                synchronized(this@WakeListener) { if (worker === me) { worker = null; record = null } }
                if (!paused && !closed) main.postDelayed({ if (!paused && !closed) listen() }, 1000)
            }
        }, "wake-listener")
        worker = t
        t.start()
    }

    /** true：讓出麥克風（機器人說話、聊天、視訊時）；false：繼續待命。 */
    fun pause(p: Boolean) {
        if (p != paused) trace?.invoke(if (p) "離線語音暫停（讓出麥克風）" else "離線語音恢復待命")
        paused = p
        if (p) stopWorker() else listen()
    }

    private fun stopWorker() {
        val t: Thread
        synchronized(this) {
            t = worker ?: return
            worker = null
            runCatching { record?.stop() } // 讓卡在 read() 的執行緒馬上返回
            record = null
        }
        t.interrupt()
        // 等收音執行緒放掉麥克風，才讓聊天／視訊拿走（不能拿著鎖等，收音執行緒結束時也要用到鎖）
        if (Thread.currentThread() !== t) runCatching { t.join(1000) }
    }

    fun close() { closed = true; pause(true); stopCallListening(); spotter?.release(); spotter = null; emergSpotter?.release(); emergSpotter = null; callSpotter?.release(); callSpotter = null }

    // ---------------- 通話中用說的掛斷 ----------------
    // 通話時麥克風被視訊占住，這裡不自己開麥克風，改由視訊把錄到的聲音（16kHz 單聲道）一段一段餵進來。
    private var hangUpKeywords = ""
    @Volatile private var callSpotter: KeywordSpotter? = null
    @Volatile private var callStream: OnlineStream? = null
    /** 聽到「小安，掛掉」等：在主執行緒呼叫。 */
    @Volatile var onHangUp: (() -> Unit)? = null
    @Volatile private var lastHangUpAt = 0L

    private var callSpotterKeywords = ""
    @Synchronized fun startCallListening() {
        if (closed || callStream != null || hangUpKeywords.isBlank()) return
        if (callSpotterKeywords != hangUpKeywords) { callSpotter?.release(); callSpotter = null; callSpotterKeywords = hangUpKeywords }
        runCatching {
            // 不能用 App 內建的關鍵詞檔：裡面有「小安」，sherpa 會把它跟掛斷詞合在一起，結果只叫名字就掛斷。
            // 所以把模型複製到手機的檔案區，另外寫一份「只有掛斷詞」的關鍵詞檔。
            val kws = callSpotter ?: KeywordSpotter(null, configFor("high", callModelDir(), callKeywordsFile())).also { callSpotter = it }
            callStream = kws.createStream().takeIf { it.ptr != 0L }
        }.onFailure { ui { log("通話中語音掛斷啟動失敗：${it.message}") } }
        if (callStream != null) {
            trace?.invoke("通話中語音掛斷待命（說「$wakeWord，掛掉」）｜關鍵詞：${hangUpKeywords.replace("/", "；")}")
            callStartedAt = System.currentTimeMillis(); callGotAudio = false; diagAt = 0L
            ui { android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (callStream != null && !callGotAudio) trace?.invoke("通話中 6 秒都沒收到麥克風聲音（視訊沒把聲音交過來）") }, 6000) }
        }
    }

    private fun callModelDir(): String {
        val dir = java.io.File(ctx.filesDir, "kws-call").apply { mkdirs() }
        for (f in listOf("tokens.txt", "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx")) {
            val out = java.io.File(dir, f)
            if (!out.exists() || out.length() == 0L) ctx.assets.open("kws/$f").use { i -> out.outputStream().use { i.copyTo(it) } }
        }
        return dir.absolutePath
    }
    private fun callKeywordsFile(): String {
        val f = java.io.File(ctx.filesDir, "kws-call/hangup.txt")
        f.writeText(hangUpKeywords.replace("/", "\n") + "\n")
        return f.absolutePath
    }
    private fun isHangUpLabel(hit: String) = WakeWords.HANG_UP.keys.any { hit.endsWith(it) }

    @Synchronized fun stopCallListening() { callStream?.release(); callStream = null }

    // 診斷：每 5 秒記一次收到多少聲音、多大聲，方便查「說了沒反應」
    private var diagAt = 0L; private var diagSamples = 0L; private var diagPeak = 0; private var diagRate = 0
    private var callStartedAt = 0L; private var callGotAudio = false

    /** 視訊的錄音執行緒呼叫：pcm 是 16 位元單聲道，rate 是取樣率（負數＝格式不支援）。 */
    @Synchronized fun feedCall(pcm: ShortArray, n: Int, rate: Int) {
        if (rate <= 0) { trace?.invoke("通話中收音格式不支援（每個樣本 ${-rate} 位元組）"); return }
        val st = callStream ?: return
        val kws = callSpotter ?: return
        callGotAudio = true
        val now0 = System.currentTimeMillis()
        diagSamples += n; diagRate = rate
        for (i in 0 until n) { val a = kotlin.math.abs(pcm[i].toInt()); if (a > diagPeak) diagPeak = a }
        if (now0 - diagAt > 5000) {
            if (diagAt != 0L) {
                val db = if (diagPeak > 0) (20 * kotlin.math.log10(diagPeak / 32768.0)).toInt() else -99
                trace?.invoke("通話中收音：${"%.1f".format(diagSamples.toDouble() / rate)} 秒、${rate}Hz、最大 $db dB")
            }
            diagAt = now0; diagSamples = 0; diagPeak = 0
        }
        val f = FloatArray(n) { pcm[it] / 32768f }
        st.acceptWaveform(f, rate)
        while (kws.isReady(st)) {
            kws.decode(st)
            val hit = kws.getResult(st).keyword
            if (hit.isNotBlank()) {
                kws.reset(st)
                if (!isHangUpLabel(hit)) { trace?.invoke("通話中聽到「$hit」，不是掛斷詞，略過"); continue }
                val now = System.currentTimeMillis()
                if (now - lastHangUpAt < 3000) continue
                lastHangUpAt = now
                trace?.invoke("通話中聽到「$hit」：掛斷")
                ui { onHangUp?.invoke() }
            }
        }
    }

    @Volatile private var lastFireAt = 0L
    /** 除錯紀錄：每次偵測到關鍵詞、為什麼略過（辨識紀錄打開時存到檔案）。 */
    @Volatile var trace: ((String) -> Unit)? = null
    /** 這個詞要不要略過（機器人自己正在說這個詞，免得聽到自己）。 */
    @Volatile var ignore: ((String) -> Boolean)? = null

    /** 模型偵測到一個關鍵詞（label＝「@」後面的字，例如「小安」「救命」）。 */
    private fun handle(label: String) {
        if (paused) { trace?.invoke("離線語音偵測到「$label」，但正在讓出麥克風，略過"); return }
        if (ignore?.invoke(label) == true) { trace?.invoke("離線語音偵測到「$label」，但機器人自己正在說這個詞，略過"); return }
        val now = System.currentTimeMillis()
        // 除錯用：記下偵測到什麼（只在這支手機的日誌，不上傳）。只會是喚醒詞或緊急詞，不會有其他對話內容
        android.util.Log.i(CareController.TAG, "離線語音偵測到：$label")
        heardThisSec = label
        if (now - lastFireAt < 3000) { trace?.invoke("離線語音偵測到「$label」（3 秒內重複，略過）"); return } // 3 秒內只算一次
        lastFireAt = now
        trace?.invoke("離線語音偵測到「$label」")
        if (label in WakeWords.EMERGENCY.keys) ui { onEmergency(label) } else ui { if (!paused) onWake() }
    }
}

/** 緊急詞音量關卡：聽到緊急詞前 1.5 秒內，要有比背景大 10 dB 以上的聲音才算（真的有人開口）。 */
private const val EMERG_WINDOW_MS = 1500L
private const val EMERG_ABOVE_FLOOR_DB = 10.0
