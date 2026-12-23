package tw.neara.robot

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tw.neara.core.Incident
import tw.neara.core.Json
import tw.neara.core.Lines
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 雲端後端用戶端（規格見 docs/api.md）。機器人是 IoT 裝置：用 HTTPS＋裝置金鑰，不用 Firebase SDK。
 * 後端網址沒設定時，一律只存本機（事件檔案在 App 的 files/incidents/）。
 */
class Cloud(private val prefs: Prefs, private val filesDir: File) {
    val enabled get() = prefs.backendUrl.isNotBlank()
    var lastError: String? = null; private set

    private fun req(method: String, path: String, body: String?, auth: Boolean = true): JSONObject {
        val url = URL(prefs.backendUrl.trimEnd('/') + path)
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = if (method == "PATCH") "POST" else method
        if (method == "PATCH") c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        c.connectTimeout = 8000; c.readTimeout = 15000
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        if (auth) c.setRequestProperty("Authorization", "Device ${prefs.deviceId}:${prefs.deviceKey ?: ""}")
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) } }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "{}"
        if (code !in 200..299) throw IllegalStateException("後端錯誤 $code：$text")
        return JSONObject(text)
    }

    /** 第一次開機向後端註冊，拿到裝置金鑰與配對碼。 */
    suspend fun ensureRegistered(): String? = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext null
        runCatching {
            if (prefs.deviceKey == null) {
                val r = req("POST", "/api/device/register", Json.value(mapOf("deviceId" to prefs.deviceId, "model" to android.os.Build.MODEL, "appVersion" to BuildConfig.VERSION_NAME)), auth = false)
                prefs.deviceKey = r.getString("deviceKey")
                r.optString("pairingCode")
            } else {
                req("POST", "/api/device/pairing-code", "{}").optString("pairingCode")
            }
        }.onFailure { lastError = it.message }.getOrNull()
    }

    /** 心跳結果：被遠端結案的事件、被家人按「我來處理」的事件（事件 ID → 誰）。 */
    data class Beat(
        val resolved: List<String> = emptyList(), val acked: Map<String, String> = emptyMap(), val paired: Boolean? = null, val incoming: IncomingCall? = null,
        /** 雲端的提醒（家屬 App 和機器人共用）；null＝連不上，或雲端還沒有提醒欄位。 */
        val reminders: JSONArray? = null, val ok: Boolean = false,
        /** 家屬 App 按「模擬跌倒（展示）」的時間（推播沒送到時的備援）。 */
        val demoFallAt: Long? = null,
    )

    /** 撥號清單（依監護人順序）：名字＋電話。 */
    fun callList(): List<Pair<String, String>> = runCatching {
        val a = JSONArray(prefs.callListJson)
        List(a.length()) { a.getJSONObject(it).let { o -> o.optString("name") to o.optString("phone") } }.filter { it.second.isNotBlank() }
    }.getOrDefault(emptyList())

    /** 心跳：回報狀態，順便拿家屬在 App 改的設定（稱呼、長者資料、撥號清單）。 */
    suspend fun heartbeat(state: String, chassis: String, healthStatus: String, lastTalkAt: Long, activity: String = ""): Beat = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext Beat()
        runCatching {
            val body = JSONObject().put("state", state).put("chassis", chassis).put("appVersion", BuildConfig.VERSION_NAME)
            if (activity.isNotEmpty()) body.put("activity", activity) // 長輩現在在做什麼（家屬 App 首頁顯示）
                .put("integrations", JSONObject().put("healthConnect", healthStatus))
            if (lastTalkAt > 0) body.put("lastTalkAt", lastTalkAt)
            prefs.fcmToken?.let { body.put("fcmToken", it) } // 視訊來電用的推播 token
            val r = req("POST", "/api/device/heartbeat", body.toString())
            r.optJSONObject("config")?.let { cfg ->
                cfg.optString("elderName").takeIf { it.isNotBlank() }?.let { prefs.elderName = it }
                if (cfg.has("profile")) prefs.profile = cfg.optString("profile")
                cfg.optJSONArray("callList")?.let { prefs.callListJson = it.toString() }
                if (cfg.has("faceRecognition")) prefs.faceConsent = cfg.optBoolean("faceRecognition")
                cfg.optJSONArray("people")?.let { prefs.peopleJson = it.toString() }
                cfg.optJSONArray("contacts")?.let { prefs.contactsJson = it.toString() } // 辨認來電是哪位家人
                // 家屬在 App 設定的所在縣市、機器人名字（會蓋過機器人設定頁）
                cfg.optString("city").takeIf { it.isNotBlank() }?.let { prefs.city = it }
                cfg.optString("robotName").takeIf { it.isNotBlank() }?.let { prefs.wakeWord = it }
            }
            val cloudReminders = r.optJSONObject("config")?.optJSONArray("reminders")
            val ids = r.optJSONArray("resolvedIncidents")
            val acks = r.optJSONArray("ackedIncidents")
            Beat(
                List(ids?.length() ?: 0) { ids!!.getString(it) },
                (0 until (acks?.length() ?: 0)).associate { acks!!.getJSONObject(it).let { o -> o.optString("id") to o.optString("by", "家人") } },
                if (r.has("paired")) r.optBoolean("paired") else null,
                r.optJSONObject("incomingCall")?.let { IncomingCall(it.optString("callId"), it.optString("fromName", "家人"), it.optBoolean("autoAnswer")) },
                cloudReminders, ok = true,
                demoFallAt = r.optLong("demoFallAt", 0L).takeIf { it > 0 },
            )
        }.onFailure { lastError = it.message }.getOrDefault(Beat())
    }

    /** 視訊來電：answer 接聽（回傳 appId、channel、token、uid）／decline 拒接／end 掛斷。 */
    /** 跌倒原因：骨架線索（JSON）＋跌倒前後幾張小圖（base64 JPEG）→ 後端交給 AI，回傳 {cause}。圖片後端不保存。 */
    suspend fun fallCause(id: String, cuesJson: String, images: List<String>): JSONObject? = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext null
        runCatching {
            req("POST", "/api/device/incidents/$id/cause", JSONObject().put("cues", JSONObject(cuesJson)).put("images", JSONArray(images)).toString())
        }.onFailure { lastError = it.message }.getOrNull()
    }

    /** 警報中的新消息（elderOk 長輩說沒事、ambulance 要叫救護車）：後端馬上通知家人。 */
    suspend fun incidentUpdate(id: String, kind: String, text: String): Boolean = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext false
        runCatching { req("POST", "/api/device/incidents/$id/update", JSONObject().put("kind", kind).put("text", text).toString()) }
            .onFailure { lastError = it.message }.isSuccess
    }

    /** 機器人打視訊給家人（家人有裝家屬 App）：回傳 callId 和加入頻道的憑證；失敗回 null，原因在 lastError。 */
    suspend fun outgoingCall(to: String): JSONObject? = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext null
        runCatching { req("POST", "/api/device/calls/outgoing", JSONObject().put("to", to).toString()) }.onFailure { lastError = it.message }.getOrNull()
    }

    suspend fun callAction(callId: String, action: String): JSONObject? = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext null
        runCatching { req("POST", "/api/device/calls/$callId/$action", "{}") }.onFailure { lastError = it.message }.getOrNull()
    }

    /** 上傳每小時活動摘要（站／走／坐／躺／不在畫面各幾分鐘）。成功才回 true，失敗呼叫端保留下次再傳。 */
    suspend fun postActivity(hours: List<tw.neara.core.HourSummary>): Boolean = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null || hours.isEmpty()) return@withContext hours.isEmpty()
        runCatching {
            val a = JSONArray()
            hours.takeLast(48).forEach { h ->
                val m = JSONObject(); h.minutes.forEach { (k, v) -> m.put(k.name, v) }
                a.put(JSONObject().put("hourStart", h.hourStart).put("minutes", m))
            }
            req("POST", "/api/device/activity", JSONObject().put("hours", a).toString())
        }.onFailure { lastError = it.message }.isSuccess
    }

    /** 主動關心的結果要讓家人知道（一般通知，不是緊急）：inactive＝久坐沒回應、notSeen＝很久沒看到。 */
    suspend fun notice(kind: String, text: String): Boolean = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext false
        runCatching { req("POST", "/api/device/notice", JSONObject().put("kind", kind).put("text", text).toString()) }
            .onFailure { lastError = it.message }.isSuccess
    }

    /** 上傳手錶資料（心率樣本、今天步數）。 */
    suspend fun postHealth(hr: List<Pair<Long, Long>>, stepsToday: Long?): Boolean = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext false
        runCatching {
            val a = JSONArray(); hr.takeLast(500).forEach { (t, bpm) -> a.put(JSONObject().put("t", t).put("bpm", bpm)) }
            val body = JSONObject().put("hr", a)
            if (stepsToday != null) body.put("stepsToday", stepsToday)
            req("POST", "/api/device/health", body.toString())
        }.onFailure { lastError = it.message }.isSuccess
    }

    /** 事件先存本機，再上傳；上傳失敗會留在 pending，下次心跳時補傳。 */
    suspend fun saveIncident(inc: Incident, snapshotJpeg: ByteArray?, isNew: Boolean) = withContext(Dispatchers.IO) {
        val dir = File(filesDir, "incidents").apply { mkdirs() }
        File(dir, "${inc.id}.json").writeText(inc.toJson())
        if (snapshotJpeg != null) File(dir, "${inc.id}.jpg").writeBytes(snapshotJpeg)
        if (!enabled || prefs.deviceKey == null) return@withContext
        val ok = runCatching { upload(inc, snapshotJpeg, isNew) }.onFailure { lastError = it.message }.isSuccess
        val flag = File(dir, "${inc.id}.pending")
        if (ok) flag.delete() else flag.writeText(if (isNew) "new" else "update")
    }

    private fun upload(inc: Incident, jpeg: ByteArray?, isNew: Boolean) {
        val body = JSONObject(inc.toJson())
        if (isNew && jpeg != null) body.put("snapshotJpegBase64", Base64.encodeToString(jpeg, Base64.NO_WRAP))
        if (isNew) req("POST", "/api/device/incidents", body.toString())
        else req("PATCH", "/api/device/incidents/${inc.id}", body.toString())
    }

    /** 補傳先前失敗的事件。 */
    suspend fun retryPending() = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext
        val dir = File(filesDir, "incidents")
        dir.listFiles { f -> f.name.endsWith(".pending") }?.forEach { flag ->
            val id = flag.name.removeSuffix(".pending")
            val json = File(dir, "$id.json").takeIf { it.exists() }?.readText() ?: return@forEach
            val jpg = File(dir, "$id.jpg").takeIf { it.exists() }?.readBytes()
            runCatching {
                val body = JSONObject(json)
                val isNew = flag.readText() == "new"
                if (isNew && jpg != null) body.put("snapshotJpegBase64", Base64.encodeToString(jpg, Base64.NO_WRAP))
                if (isNew) req("POST", "/api/device/incidents", body.toString())
                else req("PATCH", "/api/device/incidents/$id", body.toString())
            }.onSuccess { flag.delete() }.onFailure { lastError = it.message }
        }
    }

    /** AI 回覆：要說的話＋要做的事（打電話、傳 LINE、提醒；只有走後端時才有）。 */
    data class ChatReply(val reply: String, val action: JSONObject? = null)

    /**
     * AI 聊天：有後端就走後端（金鑰不在機器人上，也聽得懂指令）；沒有後端才用本機設定的 Gemini 金鑰（只能聊天）。
     * 會一起送所在縣市（問天氣）和手機上的提醒（「我有哪些提醒」）。
     */
    suspend fun chat(name: String, history: List<Pair<String, String>>): ChatReply? = withContext(Dispatchers.IO) {
        runCatching {
            if (enabled && prefs.deviceKey != null) {
                val h = JSONArray(); history.forEach { (role, text) -> h.put(JSONObject().put("role", role).put("text", text)) }
                val body = JSONObject().put("name", name).put("history", h).put("city", prefs.city)
                    .put("reminders", runCatching { JSONArray(prefs.remindersJson) }.getOrDefault(JSONArray()))
                val r = req("POST", "/api/device/chat", body.toString())
                r.optString("reply").ifBlank { null }?.let { ChatReply(it, r.optJSONObject("action")) }
            } else if (prefs.geminiKey.isNotBlank()) gemini(name, history)?.let { ChatReply(it) } else null
        }.onFailure { lastError = it.message }.getOrNull()
    }

    // ---- 即時語音（Gemini Live）
    data class LiveInfo(val token: String, val model: String, val url: String)

    /** 向後端拿一張即時語音的臨時通行證（設定都鎖在裡面）。resume：接續上一段。失敗回傳 null。 */
    suspend fun liveSession(name: String, resume: String? = null, mode: String? = null, reason: String? = null): LiveInfo? = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext null
        runCatching {
            val body = JSONObject().put("name", name).put("city", prefs.city).put("voice", prefs.liveVoice)
                .put("reminders", runCatching { JSONArray(prefs.remindersJson) }.getOrDefault(JSONArray()))
            if (resume != null) body.put("resume", resume)
            if (mode != null) body.put("mode", mode) // "confirm"＝跌倒詢問（只問狀況，長輩可以插話）
            if (reason != null) body.put("reason", reason)
            val r = req("POST", "/api/device/live-session", body.toString())
            LiveInfo(r.getString("token"), r.getString("model"), r.getString("url"))
        }.onFailure { lastError = it.message }.getOrNull()
    }

    /** 即時語音中 AI 要用的功能：後端回傳要給 AI 的結果（result）和機器人要做的事（action）。 */
    suspend fun liveTool(name: String, args: JSONObject): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("name", name).put("args", args).put("city", prefs.city)
                .put("reminders", runCatching { JSONArray(prefs.remindersJson) }.getOrDefault(JSONArray()))
            req("POST", "/api/device/live-tool", body.toString())
        }.onFailure { lastError = it.message }.getOrNull()
    }

    /** 即時語音的一輪逐字稿（後端看家屬有沒有同意才記）。 */
    suspend fun liveLog(user: String, reply: String, action: String?) = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("user", user).put("reply", reply)
            if (action != null) body.put("action", action)
            req("POST", "/api/device/live-log", body.toString())
        }.onFailure { lastError = it.message }
    }

    /** 把提醒的變動（新增、取消、刪除）傳上雲端；成功回傳雲端最新的整份提醒。 */
    suspend fun postReminders(ops: JSONArray): JSONArray? = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext null
        runCatching { req("POST", "/api/device/reminders", JSONObject().put("ops", ops).toString()).optJSONArray("reminders") }
            .onFailure { lastError = it.message }.getOrNull()
    }

    /** 長輩說好之後，把話傳到家人的 LINE。 */
    suspend fun lineMessage(to: String, text: String): Boolean = withContext(Dispatchers.IO) {
        if (!enabled || prefs.deviceKey == null) return@withContext false
        runCatching { req("POST", "/api/device/line-message", JSONObject().put("to", to).put("text", text).toString()) }
            .onFailure { lastError = it.message }.isSuccess
    }

    private fun gemini(name: String, history: List<Pair<String, String>>): String? {
        val models = listOf(prefs.geminiModel, "gemini-flash-lite-latest", "gemini-flash-latest").distinct()
        for (m in models) {
            val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 8000; c.readTimeout = 20000
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("x-goog-api-key", prefs.geminiKey)
            val contents = JSONArray()
            history.forEach { (role, text) -> contents.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", text)))) }
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", Lines.systemPrompt(name)))))
                .put("contents", contents)
                .put("generationConfig", JSONObject().put("temperature", 0.8).put("maxOutputTokens", 1024))
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code == 404 || code == 400) continue
            if (code != 200) return null
            val j = JSONObject(c.inputStream.bufferedReader().readText())
            val parts = j.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return null
            val sb = StringBuilder(); for (i in 0 until parts.length()) sb.append(parts.optJSONObject(i)?.optString("text") ?: "")
            return sb.toString().replace(Regex("[*#>`]"), "").trim().ifBlank { null }
        }
        return null
    }
}
