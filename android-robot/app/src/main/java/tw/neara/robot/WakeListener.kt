package tw.neara.robot

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import tw.neara.core.AutoGain
import tw.neara.core.WakeRow

/**
 * 一直在聽（離線，在這支手機上）：只認「喚醒詞」和幾個緊急詞，其他聲音一律忽略、不存、不上傳。
 *  - 聽到喚醒詞（預設「小安」）→ onWake：開始聊天
 *  - 聽到緊急詞（救命、跌倒、好痛…）→ onEmergency：走跌倒詢問流程
 * 用開源的 Vosk 中文小模型（Apache 2.0，建置時下載到 assets/model-cn）。模型是簡體字，所以比對用簡體。
 * 機器人自己說話、用 Google 辨識聊天、視訊通話時，要先 pause(true) 把麥克風讓出來。
 * 遠距離收音：自己讀麥克風，先做自動增益（AutoGain，最多 8 倍）再交給 Vosk；設定頁可關、可換收音模式。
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
) {
    private val wake = toSimplified(wakeWord)
    private var model: Model? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var record: AudioRecord? = null
    @Volatile private var paused = false
    private val agc = AutoGain()
    /** 收音在背景執行緒；回呼（喚醒、緊急、日誌）一律切回主執行緒，跟原本 Vosk SpeechService 一樣。 */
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

    /** 只讓辨識器在這幾個詞裡選（其他聲音會被當成 [unk]），比較不會誤觸發。一個字一個字分開，確保都在模型的詞庫裡。 */
    private val grammar: String = (listOf(wake) + EMERGENCY).joinToString(",", "[", ",\"[unk]\"]") { w ->
        "\"" + w.toList().joinToString(" ") + "\""
    }

    fun start() {
        StorageService.unpack(ctx, "model-cn", "model",
            { m -> model = m; problem = null; if (!paused) listen(); log("離線語音待命：叫「$wake」就會回應") },
            { e -> problem = "語音模型載入失敗：${e.message}"; log("離線語音模型載入失敗：${e.message}（聊天仍可按按鈕）") })
    }

    @SuppressLint("MissingPermission") // 開機時 MainActivity 已經要過麥克風權限
    @Synchronized private fun listen() {
        val m = model ?: return
        if (closed || worker != null) return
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
        val recognizer = Recognizer(m, rate.toFloat(), grammar)
        record = rec
        val t = Thread({
            val buf = ShortArray(chunk)
            var secStart = System.currentTimeMillis()
            var secRaw = 0.0; var secOut = 0.0; var secGain = 0.0; var nChunks = 0
            try {
                rec.startRecording()
                while (!Thread.currentThread().isInterrupted && !paused && !closed) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) { if (n < 0) break else continue }
                    val on = agcOn()
                    val st = agc.process(buf, n, on)
                    levelDb = st.rawDb
                    secRaw += st.rawDb; secOut += st.outDb; secGain += st.gain; nChunks++
                    if (recognizer.acceptWaveForm(buf, n)) handle(recognizer.result, "text") else handle(recognizer.partialResult, "partial")
                    val now = System.currentTimeMillis()
                    if (now - secStart >= 1000 && nChunks > 0) {
                        meter?.invoke(WakeRow(now, secRaw / nChunks, secGain / nChunks, secOut / nChunks, heardThisSec, src, on))
                        heardThisSec = ""; secStart = now; secRaw = 0.0; secOut = 0.0; secGain = 0.0; nChunks = 0
                    }
                }
            } catch (e: Exception) {
                ui { log("離線語音錯誤：${e.message}") }
            } finally {
                runCatching { rec.stop() }; rec.release(); recognizer.close(); levelDb = null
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

    fun close() { closed = true; pause(true); model?.close() }

    // 句子還沒結束就先比對（partial）：聽到「小安」馬上回應，不用等它判斷句子說完（反應快約 0.5～1 秒）

    @Volatile private var lastFireAt = 0L

    private fun handle(json: String?, key: String) {
        if (json == null || paused) return
        val heard = runCatching { JSONObject(json).optString(key) }.getOrDefault("").replace(" ", "")
        if (heard.isBlank() || heard == "[unk]" && key == "partial") return
        // 同一句話的「說到一半」和「說完」都會比對到，3 秒內只算一次
        val now = System.currentTimeMillis()
        if (now - lastFireAt < 3000) return
        // 除錯用：記下聽到什麼（只在這支手機的日誌，不上傳）。只會是喚醒詞、緊急詞或 [unk]（聽不懂的聲音），不會有其他對話內容
        android.util.Log.i(CareController.TAG, "離線語音聽到：$heard（要找「$wake」）")
        if (key == "text" || heard != "[unk]") heardThisSec = heard
        when {
            heard.contains(wake) -> { lastFireAt = now; ui { if (!paused) onWake() } }
            else -> EMERGENCY.firstOrNull { heard.contains(it) }?.let { w -> lastFireAt = now; ui { onEmergency(w) } }
        }
    }

    companion object {
        /** 緊急詞（簡體，對應 core Replies.EMERGENCY_WORDS）。 */
        val EMERGENCY = listOf("救命", "跌倒", "好痛", "救护车", "起不来", "帮帮我")

        /** 喚醒詞常用字的繁轉簡（模型輸出是簡體）。 */
        fun toSimplified(s: String) = s.map { mapOf('護' to '护', '車' to '车', '來' to '来', '幫' to '帮', '這' to '这', '個' to '个').getOrDefault(it, it) }.joinToString("")
    }
}
