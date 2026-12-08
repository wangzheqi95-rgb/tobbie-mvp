package tw.neara.robot

import android.content.Context
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService

/**
 * 一直在聽（離線，在這支手機上）：只認「喚醒詞」和幾個緊急詞，其他聲音一律忽略、不存、不上傳。
 *  - 聽到喚醒詞（預設「小安」）→ onWake：開始聊天
 *  - 聽到緊急詞（救命、跌倒、好痛…）→ onEmergency：走跌倒詢問流程
 * 用開源的 Vosk 中文小模型（Apache 2.0，建置時下載到 assets/model-cn）。模型是簡體字，所以比對用簡體。
 * 機器人自己說話、用 Google 辨識聊天、視訊通話時，要先 pause(true) 把麥克風讓出來。
 */
class WakeListener(
    private val ctx: Context,
    val wakeWord: String,
    private val onWake: () -> Unit,
    private val onEmergency: (String) -> Unit,
    private val log: (String) -> Unit,
) {
    private val wake = toSimplified(wakeWord)
    private var model: Model? = null
    private var service: SpeechService? = null
    @Volatile private var paused = false
    @Volatile private var closed = false
    /** 給維護面板的狀態列：模型還沒載好／載入失敗的原因；null＝正常。 */
    @Volatile var problem: String? = "語音模型載入中…"; private set
    /** 現在麥克風是不是在聽喚醒詞。 */
    val listening: Boolean get() = service != null && !paused

    /** 只讓辨識器在這幾個詞裡選（其他聲音會被當成 [unk]），比較不會誤觸發。一個字一個字分開，確保都在模型的詞庫裡。 */
    private val grammar: String = (listOf(wake) + EMERGENCY).joinToString(",", "[", ",\"[unk]\"]") { w ->
        "\"" + w.toList().joinToString(" ") + "\""
    }

    fun start() {
        StorageService.unpack(ctx, "model-cn", "model",
            { m -> model = m; problem = null; if (!paused) listen(); log("離線語音待命：叫「$wake」就會回應") },
            { e -> problem = "語音模型載入失敗：${e.message}"; log("離線語音模型載入失敗：${e.message}（聊天仍可按按鈕）") })
    }

    private fun listen() {
        val m = model ?: return
        if (closed || service != null) return
        runCatching {
            val s = SpeechService(Recognizer(m, 16000f, grammar), 16000f)
            s.startListening(listener)
            service = s
        }.onFailure { problem = "麥克風啟動失敗：${it.message}"; log("麥克風啟動失敗：${it.message}") }
    }

    /** true：讓出麥克風（機器人說話、聊天、視訊時）；false：繼續待命。 */
    fun pause(p: Boolean) {
        paused = p
        if (p) { service?.stop(); service?.shutdown(); service = null } else listen()
    }

    fun close() { closed = true; pause(true); model?.close() }

    private val listener = object : RecognitionListener {
        override fun onResult(hypothesis: String?) = handle(hypothesis, "text")
        override fun onFinalResult(hypothesis: String?) = handle(hypothesis, "text")
        // 句子還沒結束就先比對：聽到「小安」馬上回應，不用等它判斷句子說完（反應快約 0.5～1 秒）
        override fun onPartialResult(hypothesis: String?) = handle(hypothesis, "partial")
        override fun onError(e: Exception?) { log("離線語音錯誤：${e?.message}"); pause(true); pause(false) }
        override fun onTimeout() { pause(true); pause(false) }
    }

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
        when {
            heard.contains(wake) -> { lastFireAt = now; onWake() }
            else -> EMERGENCY.firstOrNull { heard.contains(it) }?.let { lastFireAt = now; onEmergency(it) }
        }
    }

    companion object {
        /** 緊急詞（簡體，對應 core Replies.EMERGENCY_WORDS）。 */
        val EMERGENCY = listOf("救命", "跌倒", "好痛", "救护车", "起不来", "帮帮我")

        /** 喚醒詞常用字的繁轉簡（模型輸出是簡體）。 */
        fun toSimplified(s: String) = s.map { mapOf('護' to '护', '車' to '车', '來' to '来', '幫' to '帮', '這' to '这', '個' to '个').getOrDefault(it, it) }.joinToString("")
    }
}
