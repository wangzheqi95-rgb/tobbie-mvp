package tw.neara.robot

import android.content.Context
import java.util.UUID

/** 本機設定（只存在這台機器人上）。家屬在 App 改的設定會由雲端 config 覆蓋 elderName / profile。 */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("neara", Context.MODE_PRIVATE)

    val deviceId: String
        get() = sp.getString("deviceId", null) ?: UUID.randomUUID().toString().also { sp.edit().putString("deviceId", it).apply() }

    var deviceKey: String? by str("deviceKey")
    var backendUrl: String by str("backendUrl", BuildConfig.DEFAULT_BACKEND_URL)
    var elderName: String by str("elderName", "阿嬤")
    var wakeWord: String by str("wakeWord", "小安")             // 叫它的名字才回應（離線辨識）
    var wakeAgc: Boolean by bool("wakeAgc", true)              // 遠距離收音放大（叫名字時小聲的聲音先放大，最多 8 倍）
    var wakeSensitivity: String by str("wakeSensitivity", "high") // 喚醒靈敏度：low／mid／high
    var liveMic: String by str("liveMic", "call") // 對話收音模式：call 通話模式（有回音消除）／recognition 語音辨識模式（不削人聲、收得遠）
    var liveAgc: Boolean by bool("liveAgc", true) // 對話也做軟體放大（跟叫名字同一套）
    var micSource: String by str("micSource", "voice_recognition") // 收音模式：voice_recognition 語音辨識／mic 一般麥克風／unprocessed 原始收音
    var chatMode: String by str("chatMode", "live")             // 聊天方式：live 即時語音（可打斷）／classic 一句一句（舊的）
    var liveVoice: String by str("liveVoice", "Aoede")          // 即時語音的聲音（Aoede 輕快女聲／Kore 穩重女聲／Charon 沉穩男聲）
    var profile: String by str("profile", "")
    var chassis: String by str("chassis", "none")          // none / s6 / tobbie
    var s6Ip: String by str("s6Ip", "")
    var s6Token: String by str("s6Token", "")
    var geminiKey: String by str("geminiKey", "")           // 只在沒有雲端後端時使用；商用版改由後端代管
    var geminiModel: String by str("geminiModel", "gemini-flash-lite-latest")
    var turnMs: Int by int("turnMs", 800)
    var approachMs: Int by int("approachMs", 1000)
    var swapLR: Boolean by bool("swapLR", false)
    var follow: Boolean by bool("follow", true)                // 平常跟著長輩轉向、靠近（S6；Tobbie 只轉向）
    var followShoulderPermil: Int by int("followShoulderPermil", 125) // 長輩肩寬小於畫面高度幾 ‰ 才往前（125 ≈ 2–3 公尺；停在約 1.3 公尺）
    var followTorsoPct: Int by int("followTorsoPct", 20)       // 長輩身體（軀幹）小於畫面高度幾 % 就往前（20 ≈ 2 公尺）
    var followBackUp: Boolean by bool("followBackUp", true)    // 長輩太近（約 1 公尺內）時慢慢往後退
    var visionLog: Boolean by bool("visionLog", false)         // 辨識紀錄（除錯用）：模型每一幀看到什麼、跟隨怎麼動，存在手機
    var demoMode: Boolean by bool("demoMode", false) // 展示模式：鏡頭偵測的跌倒照常通知家人（暫停底盤時也是）；不打電話給家人；底座照常動
    var chassisPaused: Boolean by bool("chassisPaused", false) // 暫停底盤（維護面板）：S6 不動；鏡頭偵測的跌倒不通知，長輩自己求救照常通知
    var s6SavedVolume: Int by int("s6SavedVolume", 50)         // 連上 S6 前它原本的語音音量（App 關閉時還原）
    var useFrontCamera: Boolean by bool("frontCamera2", true)  // 前鏡頭：跟表情臉同一面，看著長輩（換過 key，舊設定一律改成前鏡頭）
    var confirmSec: Float by float("confirmSec", 3f)
    var requireFastFall: Boolean by bool("fastFall", true)
    var speechRate: Float by float("speechRate", 0.9f)
    var speechPitch: Float by float("speechPitch", 1.1f)
    var kioskLock: Boolean by bool("kioskLock", false)
    var healthConnect: Boolean by bool("healthConnect", false)  // 串接手錶（Health Connect）
    var healthLastSync: Long by long("healthLastSync", 0L)
    var real119: Boolean by bool("real119", false)              // 測試模式：預設按「打 119」不會真的撥，正式交給長輩前才打開
    var autoCall: Boolean by bool("autoCall", true)             // 警報時用這支手機的 SIM 卡撥給家人
    var callListJson: String by str("callList", "[]")           // 後端心跳帶來的撥號清單（依監護人順序）
    var fcmToken: String? by str("fcmToken")                    // 視訊來電推播
    var faceConsent: Boolean by bool("faceConsent", false)      // 家屬在 App 同意人臉辨識（後端同步）
    var faceThreshold: Float by float("faceThreshold", 0.05f)  // 臉型差距小於這個才算認得（越小越嚴格）
    var peopleJson: String by str("people", "[]")              // 可以登記的名字（長輩＋家人，後端同步）
    var followName: String by str("followName", "")            // 只跟這個人（人臉鎖定＋衣服顏色）：""＝自動（長輩有登記就跟長輩，否則第一位）；"-"＝不鎖定，跟最近的人
    var enrollName: String by str("enrollName", "")            // 設定頁按「登記人臉」後，回到表情臉要登記的人
    var city: String by str("city", "臺北市")                    // 所在縣市（問天氣用）
    var remindersJson: String by str("reminders", "[]")        // 提醒（吃藥、看醫生…），只存在這支手機
    var remindersFiredJson: String by str("remindersFired", "{}") // 每則提醒上次提醒的日期
    var remindersPendingJson: String by str("remindersPending", "[]") // 還沒傳到雲端的提醒變動（沒網路時先存著）
    var remindersMigrated: Boolean by bool("remindersMigrated", false) // 手機上的舊提醒已經傳上雲端
    var contactsJson: String by str("contacts", "[]")          // 家人電話（後端心跳帶來；辨認來電是誰）

    // ---- 小工具：用屬性代理讀寫 SharedPreferences
    private fun str(k: String, d: String) = object : kotlin.properties.ReadWriteProperty<Any, String> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getString(k, d) ?: d
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: String) { sp.edit().putString(k, value).apply() }
    }
    private fun str(k: String) = object : kotlin.properties.ReadWriteProperty<Any, String?> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getString(k, null)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: String?) { sp.edit().putString(k, value).apply() }
    }
    private fun int(k: String, d: Int) = object : kotlin.properties.ReadWriteProperty<Any, Int> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getInt(k, d)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Int) { sp.edit().putInt(k, value).apply() }
    }
    private fun long(k: String, d: Long) = object : kotlin.properties.ReadWriteProperty<Any, Long> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getLong(k, d)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Long) { sp.edit().putLong(k, value).apply() }
    }
    private fun float(k: String, d: Float) = object : kotlin.properties.ReadWriteProperty<Any, Float> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getFloat(k, d)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Float) { sp.edit().putFloat(k, value).apply() }
    }
    private fun bool(k: String, d: Boolean) = object : kotlin.properties.ReadWriteProperty<Any, Boolean> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getBoolean(k, d)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Boolean) { sp.edit().putBoolean(k, value).apply() }
    }
}
