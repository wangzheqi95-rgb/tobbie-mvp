package tw.neara.robot

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 即時語音（Gemini Live）：手機一直把麥克風的聲音串流上去，AI 一邊說一邊聽，長輩一開口它就停下來聽（插話／barge-in）。
 *
 *  - 連線用後端發的臨時通行證（ephemeral token），系統提示、工具、聲音都鎖在通行證裡；機器人上沒有 Gemini 金鑰。
 *  - 麥克風用「通話模式」（VOICE_COMMUNICATION）＋回音消除（AEC），才不會把機器人自己講的話當成長輩在說話。
 *  - 喇叭也用通話模式播放（回音消除要知道自己在播什麼），並強制走擴音喇叭。
 *  - 聲音格式：上傳 16kHz、下載 24kHz，16 位元單聲道 PCM。
 *
 * 只負責連線和聲音；聽到什麼、要做什麼由 [Events] 交給 CareController 決定。
 */
class LiveChat(private val ctx: Context, private val info: Cloud.LiveInfo, private val events: Events, private val mic: Mic = Mic()) {

    /**
     * 對話收音設定。
     *  - recognition＝false：通話模式（VOICE_COMMUNICATION＋回音消除），可以插話，但這支小米降噪很強，遠處人聲可能被削掉
     *  - recognition＝true：語音辨識模式（VOICE_RECOGNITION，不削人聲）；沒有回音消除，機器人說話時送靜音上去，免得 AI 聽到自己
     *  - agc：小聲就放大（最多 8 倍）；機器人說話時不放大，避免把殘留的回音也放大
     *  - meter：每秒一筆音量（辨識紀錄打開時記到 wake.csv，heard 欄寫「對話」）
     */
    data class Mic(val recognition: Boolean = false, val agc: Boolean = true, val meter: ((tw.neara.core.WakeRow) -> Unit)? = null)

    interface Events {
        /** 一輪對話結束：長輩說的（逐字稿）和機器人說的。 */
        fun onTurn(user: String, reply: String)
        /** 有人在說話或機器人在說話（給閒置計時用）。 */
        fun onActivity()
        /** AI 要用功能（打電話、提醒…）；回傳要告訴 AI 的結果。在背景執行緒呼叫。 */
        suspend fun onTool(name: String, args: JSONObject): String
        /** Google 說這段連線快到時間了（約 10 分鐘一段），要換新連線接續。 */
        fun onGoAway()
        /** 連線斷了（reason＝原因；正常關閉是 null）。 */
        fun onClosed(reason: String?)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var ws: WebSocket? = null
    private val ready = CompletableDeferred<Boolean>()
    @Volatile private var closed = false
    @Volatile private var micOn = false
    /** true＝暫時送靜音上去（例如警報聲在響，不要讓 AI 聽到警報聲）。 */
    @Volatile var muted = false

    /** 最新的接續代碼（換連線時用）。 */
    @Volatile var resumeHandle: String? = null; private set

    private val userBuf = StringBuilder()
    private val replyBuf = StringBuilder()

    // ---- 播放
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var oldMode = AudioManager.MODE_NORMAL
    private var oldVolume = -1
    private var track: AudioTrack? = null
    private val playQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var flushGen = 0
    /** 機器人現在有沒有聲音還沒播完。 */
    val speaking: Boolean get() = playQueue.isNotEmpty() || (track?.playbackHeadPosition ?: 0) < written
    @Volatile private var written = 0

    /** 連線並等 Google 回覆「設定好了」；timeoutMs 內沒好就回傳 false（呼叫端改用一般聊天）。 */
    suspend fun connect(timeoutMs: Long = 8000): Boolean {
        val url = info.url + "?access_token=" + URLEncoder.encode(info.token, "UTF-8")
        ws = http.newWebSocket(Request.Builder().url(url).build(), listener)
        val ok = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { ready.await() } ?: false
        if (!ok) close("連線逾時或被拒絕")
        return ok
    }

    /** 送一段文字給 AI（例如「長輩剛叫了你的名字，請打招呼」），AI 會用語音回應。 */
    fun sendText(text: String) {
        send(JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("turnComplete", true)))
    }

    fun close(reason: String? = null) {
        if (closed) return
        closed = true
        micOn = false
        runCatching { ws?.close(1000, "bye") }
        ws = null
        stopAudio()
        scope.cancel()
        http.dispatcher.executorService.shutdown()
        events.onClosed(reason)
    }

    private fun send(o: JSONObject) { if (!closed) ws?.send(o.toString()) }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // 設定都鎖在通行證裡，這裡只要說用哪個模型
            webSocket.send(JSONObject().put("setup", JSONObject().put("model", "models/${info.model}")).toString())
        }
        override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(CareController.TAG, "即時語音連線失敗：${t.message} ${response?.code ?: ""}")
            if (!ready.isCompleted) ready.complete(false)
            close("連線失敗：${t.message}")
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Log.i(CareController.TAG, "即時語音連線關閉：$code $reason")
            if (!ready.isCompleted) ready.complete(false)
            close(if (code == 1000) null else "連線被關閉（$code $reason）")
        }
    }

    private fun handle(raw: String) {
        val m = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (m.has("setupComplete")) {
            startAudio()
            ready.complete(true)
            return
        }
        m.optJSONObject("serverContent")?.let { sc ->
            sc.optJSONObject("inputTranscription")?.optString("text")?.let { if (it.isNotBlank()) { userBuf.append(it); events.onActivity() } }
            sc.optJSONObject("outputTranscription")?.optString("text")?.let { replyBuf.append(it) }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val data = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data") ?: continue
                    if (data.isNotEmpty()) { playQueue.offer(Base64.decode(data, Base64.DEFAULT)); events.onActivity() }
                }
            }
            if (sc.optBoolean("interrupted")) flushPlayback() // 長輩插話：馬上停止播放
            if (sc.optBoolean("turnComplete")) {
                val u = userBuf.toString().trim(); val r = replyBuf.toString().trim()
                userBuf.clear(); replyBuf.clear()
                if (u.isNotEmpty() || r.isNotEmpty()) events.onTurn(u, r)
            }
        }
        m.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val fc = calls.getJSONObject(i)
                val id = fc.optString("id"); val name = fc.optString("name")
                val args = fc.optJSONObject("args") ?: JSONObject()
                scope.launch {
                    val result = runCatching { events.onTool(name, args) }.getOrElse { "現在做不到，請晚點再試。" }
                    send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(
                        JSONObject().put("id", id).put("name", name).put("response", JSONObject().put("result", result))))))
                }
            }
        }
        m.optJSONObject("sessionResumptionUpdate")?.let { u ->
            if (u.optBoolean("resumable")) u.optString("newHandle").takeIf { it.isNotBlank() }?.let { resumeHandle = it }
        }
        if (m.has("goAway")) events.onGoAway()
    }

    // ---------------------------------------------------------------- 聲音
    @SuppressLint("MissingPermission") // 麥克風權限 MainActivity 一開始就要了
    private fun startAudio() {
        if (micOn) return
        // 通話模式＋擴音：回音消除才會作用，聲音從大喇叭出來
        oldMode = am.mode
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        speakerOn(true)
        oldVolume = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (max * 0.85).toInt().coerceAtLeast(1), 0)

        val outMin = AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(OUT_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(outMin * 4).setTransferMode(AudioTrack.MODE_STREAM).build()
        t.play(); track = t
        micOn = true

        // 播放：從佇列拿聲音寫進喇叭
        Thread({
            while (micOn) {
                val chunk = runCatching { playQueue.poll(200, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                val gen = flushGen
                var off = 0
                while (off < chunk.size && micOn && gen == flushGen) {
                    val n = t.write(chunk, off, minOf(4096, chunk.size - off))
                    if (n <= 0) break
                    off += n; written += n / 2
                }
            }
        }, "live-play").start()

        // 錄音：每 100 毫秒送一段上去
        Thread({
            val inMin = AudioRecord.getMinBufferSize(IN_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = runCatching {
                val src = if (mic.recognition) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION
                AudioRecord(src, IN_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(inMin, CHUNK * 4))
            }.getOrNull()
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) { close("麥克風打不開"); return@Thread }
            val aec = if (!mic.recognition && AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
            val ns = if (!mic.recognition && NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
            Log.i(CareController.TAG, if (mic.recognition) "即時語音：語音辨識模式收音（沒有回音消除）" else "即時語音：回音消除${if (aec != null) "有" else "沒有（這支手機不支援，機器人可能會被自己的聲音打斷）"}")
            val samples = ShortArray(CHUNK / 2)
            val buf = ByteArray(CHUNK)
            val agc = tw.neara.core.AutoGain()
            val srcName = if (mic.recognition) "live_recognition" else "live_call"
            var secStart = System.currentTimeMillis(); var secRaw = 0.0; var secOut = 0.0; var secGain = 0.0; var nChunks = 0
            rec.startRecording()
            try {
                while (micOn) {
                    val ns2 = rec.read(samples, 0, samples.size)
                    if (ns2 <= 0) continue
                    val talking = speaking
                    val st = agc.process(samples, ns2, mic.agc && !talking)
                    secRaw += st.rawDb; secOut += st.outDb; secGain += st.gain; nChunks++
                    val now = System.currentTimeMillis()
                    if (now - secStart >= 1000 && nChunks > 0) {
                        mic.meter?.invoke(tw.neara.core.WakeRow(now, secRaw / nChunks, secGain / nChunks, secOut / nChunks, if (talking) "對話（機器人說話中）" else "對話", srcName, mic.agc))
                        secStart = now; secRaw = 0.0; secOut = 0.0; secGain = 0.0; nChunks = 0
                    }
                    // 語音辨識模式沒有回音消除：機器人說話時送靜音，免得 AI 把自己的聲音當成長輩在說話
                    val silent = muted || (mic.recognition && talking)
                    for (i in 0 until ns2) {
                        val v = if (silent) 0 else samples[i].toInt()
                        buf[i * 2] = (v and 0xFF).toByte(); buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                    val n = ns2 * 2
                    val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                    send(JSONObject().put("realtimeInput", JSONObject().put("audio",
                        JSONObject().put("data", b64).put("mimeType", "audio/pcm;rate=$IN_RATE"))))
                }
            } finally {
                runCatching { rec.stop() }; rec.release(); aec?.release(); ns?.release()
            }
        }, "live-mic").start()
    }

    private fun flushPlayback() {
        flushGen++
        playQueue.clear()
        track?.let { runCatching { it.pause(); it.flush(); written = 0; it.play() } }
    }

    private fun stopAudio() {
        val wasOn = track != null
        micOn = false
        playQueue.clear()
        track?.let { runCatching { it.stop() }; it.release() }
        track = null
        if (wasOn) {
            speakerOn(false)
            if (oldVolume >= 0) runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, oldVolume, 0) }
            am.mode = oldMode
        }
    }

    @Suppress("DEPRECATION")
    private fun speakerOn(on: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                if (on) am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { am.setCommunicationDevice(it) }
                else am.clearCommunicationDevice()
            } else am.isSpeakerphoneOn = on
        }
    }

    companion object {
        const val IN_RATE = 16000
        const val OUT_RATE = 24000
        const val CHUNK = IN_RATE / 10 * 2 // 100 毫秒（16 位元＝2 位元組）
        /** 設定頁給長輩挑的聲音（跟後端 LIVE_VOICES 一樣）。 */
        val VOICES = linkedMapOf("Aoede" to "輕快女聲", "Kore" to "穩重女聲", "Charon" to "沉穩男聲")
    }
}
