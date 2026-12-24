package tw.neara.robot

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import tw.neara.core.MiioCodec
import tw.neara.core.ReminderBook

/**
 * 設定頁（由安裝人員或家屬操作）。用程式產生畫面，欄位一目了然、好維護。
 * 部分設定（稱呼、長者資料）之後會由家屬 App 透過雲端同步覆蓋。
 */
class SettingsActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private val saves = mutableListOf<() -> Unit>()
    private val askHealth = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        val ok = granted.containsAll(HealthSync.PERMISSIONS)
        Toast.makeText(this, if (ok) "已授權讀取手錶的心率與步數" else "沒有授權，手錶資料不會上傳", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        setContentView(ScrollView(this).apply { addView(main) })
        // 「進階設定」收在這裡，預設收起來（安裝人員才需要動）
        val adv = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var col = main

        fun title(t: String) = col.addView(TextView(this).apply { text = t; textSize = 18f; setTextColor(INK); setPadding(0, 32, 0, 8) })
        fun hint(t: String) = col.addView(TextView(this).apply { text = t; textSize = 12f; setTextColor(MUTED) })
        fun caption(t: String) = col.addView(TextView(this).apply { text = t; setTextColor(INK) })
        fun text(label: String, get: () -> String, set: (String) -> Unit, type: Int = InputType.TYPE_CLASS_TEXT, lines: Int = 1) {
            caption(label)
            val e = EditText(this).apply { setText(get()); inputType = type; if (lines > 1) { minLines = lines; inputType = type or InputType.TYPE_TEXT_FLAG_MULTI_LINE } }
            col.addView(e, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            saves += { set(e.text.toString().trim()) }
        }
        fun num(label: String, get: () -> Number, set: (String) -> Unit) =
            text(label, { get().toString() }, set, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        fun check(label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            val c = CheckBox(this).apply { text = label; setTextColor(INK); isChecked = get() }
            col.addView(c); saves += { set(c.isChecked) }
        }
        fun spinner(label: String, items: List<String>, selected: Int, onSave: (Int) -> Unit) {
            caption(label)
            val sp = Spinner(this).apply {
                adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item, items)
                setSelection(selected.coerceAtLeast(0))
            }
            col.addView(sp); saves += { onSave(sp.selectedItemPosition) }
        }

        // ================================================================ 常用
        title("長者")
        hint("家屬在家屬 App 設定過的稱呼、所在縣市、機器人名字，會在一分鐘內蓋過這裡。")
        text("稱呼", { prefs.elderName }, { prefs.elderName = it })
        text("機器人的名字（叫它才回應；說「救命」「跌倒了」「好痛」不用叫名字）", { prefs.wakeWord }, { prefs.wakeWord = it.trim().ifBlank { "小安" } })
        val cities = listOf("臺北市", "新北市", "基隆市", "桃園市", "新竹市", "新竹縣", "苗栗縣", "臺中市", "彰化縣", "南投縣", "雲林縣",
            "嘉義市", "嘉義縣", "臺南市", "高雄市", "屏東縣", "宜蘭縣", "花蓮縣", "臺東縣", "澎湖縣", "金門縣", "連江縣")
        spinner("所在縣市（問天氣用）", cities, cities.indexOf(prefs.city)) { prefs.city = cities[it] }
        text("基本資料、慣用藥物、過敏、緊急聯絡人（印在事件報告上）", { prefs.profile }, { prefs.profile = it }, lines = 4)

        title("聊天")
        val modes = listOf("live" to "即時語音（推薦）：說話自然、可以隨時打斷它", "classic" to "一句一句（舊的）：它說完你再說")
        spinner("聊天方式（即時語音連不上時會自動改用一句一句）", modes.map { it.second }, modes.indexOfFirst { it.first == prefs.chatMode }) { prefs.chatMode = modes[it].first }
        val voices = LiveChat.VOICES.entries.toList()
        spinner("即時語音的聲音（存好後叫一次「${prefs.wakeWord}」聽聽看）", voices.map { "${it.value}（${it.key}）" }, voices.indexOfFirst { it.key == prefs.liveVoice }) { prefs.liveVoice = voices[it].key }

        title("家屬配對")
        col.addView(Button(this).apply {
            text = "產生家屬配對碼"
            setOnClickListener {
                lifecycleScope.launch {
                    val cloud = Cloud(prefs, filesDir)
                    val code = cloud.ensureRegistered()
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(if (code != null) "家屬配對碼" else "無法產生配對碼")
                        .setMessage(if (code != null) "$code\n\n請在家屬 App 的「新增長輩」輸入，10 分鐘內有效。" else (cloud.lastError ?: "請先到進階設定填後端網址並確認網路"))
                        .setPositiveButton("好", null).show()
                }
            }
        })

        title("提醒")
        val reminders = ReminderStore(prefs)
        val list = reminders.all()
        hint(if (list.isEmpty()) "還沒有提醒。對機器人說「小安，每天早上八點提醒我吃藥」就會加在這裡。" else "跟機器人說「小安，吃藥的提醒不用了」也可以取消。")
        for (r in list) col.addView(Button(this).apply {
            text = "刪除：${ReminderBook.describe(r)}"
            setOnClickListener { reminders.remove(r.id); Toast.makeText(this@SettingsActivity, "已刪除", Toast.LENGTH_SHORT).show(); recreate() }
        })

        title("底盤")
        val kinds = listOf("none" to "無底盤（只用手機）", "s6" to "石頭 S6（區網控制）", "tobbie" to "Tobbie II（藍牙）")
        spinner("底盤種類", kinds.map { it.second }, kinds.indexOfFirst { it.first == prefs.chassis }) { prefs.chassis = kinds[it].first }
        text("石頭 S6 的 IP", { prefs.s6Ip }, { prefs.s6Ip = it }, InputType.TYPE_CLASS_TEXT)
        // 金鑰：自動去掉多複製到的「TOKEN:」、空白、冒號、橫線
        text("石頭 S6 金鑰（32 個字，0–9、a–f）", { prefs.s6Token }, { prefs.s6Token = cleanToken(it) }, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        check("平常跟著長輩轉向、靠近", { prefs.follow }, { prefs.follow = it })
        hint("人偏離畫面中間就轉過去；離太遠會慢慢往前一小段（最快 0.15 m/s）。跌倒詢問與警報時不會動。")
        check("使用前鏡頭（跟表情臉同一面，建議）", { prefs.useFrontCamera }, { prefs.useFrontCamera = it })

        title("人臉辨識（認得是誰）")
        if (!prefs.faceConsent) {
            hint("家屬還沒在家屬 App「長輩資料 → 人臉辨識」同意，所以目前不會辨識、也不能登記。")
        } else {
            hint("只存臉型比例數字、不存照片，資料只在這支手機上。家屬在 App 關掉同意，這裡的資料會全部刪除。")
            val enrolled = FaceRecognizer.enrolledNames(this)
            hint(if (enrolled.isEmpty()) "還沒有登記任何人。" else "已登記：${enrolled.joinToString("、")}")
            col.addView(Button(this).apply {
                text = "登記人臉"
                setOnClickListener {
                    val people = runCatching { org.json.JSONArray(prefs.peopleJson).let { a -> List(a.length()) { a.getString(it) } } }.getOrDefault(emptyList())
                        .ifEmpty { listOf(prefs.elderName.ifBlank { "長輩" }) }
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("要登記誰？")
                        .setItems(people.toTypedArray()) { _, i ->
                            prefs.enrollName = people[i]
                            Toast.makeText(this@SettingsActivity, "回到表情臉後，請${people[i]}看著螢幕幾秒鐘", Toast.LENGTH_LONG).show()
                            finish()
                        }.show()
                }
            })
            if (enrolled.isNotEmpty()) {
                val opts = listOf("" to "自動（長輩有登記就跟長輩）") + enrolled.map { it to it } + listOf("-" to "不鎖定，跟最近的人")
                spinner("只跟著這個人（近處認出臉就鎖定，之後靠衣服顏色跟著；約 1.5 公尺內才認得出臉）", opts.map { it.second },
                    opts.indexOfFirst { it.first == prefs.followName }.coerceAtLeast(0)) { prefs.followName = opts[it].first }
            }
            for (n in enrolled) col.addView(Button(this).apply {
                text = "刪除「$n」的臉部資料"
                setOnClickListener { FaceRecognizer.removeFromFile(this@SettingsActivity, n); Toast.makeText(this@SettingsActivity, "已刪除 $n", Toast.LENGTH_SHORT).show(); recreate() }
            })
        }

        // ================================================================ 進階（預設收起來）
        val showAdv = intent.getBooleanExtra("advanced", false) || savedInstanceState?.getBoolean("advanced") == true
        adv.visibility = if (showAdv) View.VISIBLE else View.GONE
        main.addView(Button(this).apply {
            text = if (showAdv) "進階設定 ▾" else "進階設定 ▸"
            setOnClickListener {
                val open = adv.visibility != View.VISIBLE
                adv.visibility = if (open) View.VISIBLE else View.GONE
                text = if (open) "進階設定 ▾" else "進階設定 ▸"
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 48 })
        main.addView(adv)
        col = adv

        title("雲端後端")
        text("後端網址", { prefs.backendUrl }, { prefs.backendUrl = it }, InputType.TYPE_TEXT_VARIATION_URI)
        hint("裝置 ID：${prefs.deviceId}")

        title("底盤微調")
        num("轉向時間（毫秒）", { prefs.turnMs }, { prefs.turnMs = it.toIntOrNull() ?: 800 })
        num("跌倒時靠近長者（毫秒，0＝不靠近，上限 3000）", { prefs.approachMs }, { prefs.approachMs = (it.toIntOrNull() ?: 1000).coerceIn(0, 3000) })
        check("左右對調（轉錯方向時勾選）", { prefs.swapLR }, { prefs.swapLR = it })
        num("跟隨距離：長輩肩寬小於畫面高度幾 ‰ 才往前（預設 125 ≈ 2–3 公尺外才靠近、停在約 1.3 公尺；數字越小，保持的距離越遠）", { prefs.followShoulderPermil }, { prefs.followShoulderPermil = (it.toIntOrNull() ?: 125).coerceIn(80, 250) })
        check("長輩太近（約 1 公尺內）時慢慢往後退（S6 後退時不會避障，後面要淨空）", { prefs.followBackUp }, { prefs.followBackUp = it })
        check("辨識紀錄（除錯用）：記下模型每一幀看到什麼、跟隨怎麼動，狀態改變時存小圖；只存在手機、保留 3 天，用 pull-vision-log.sh 抓到 Mac", { prefs.visionLog }, { prefs.visionLog = it })

        title("跌倒偵測")
        num("躺平持續幾秒才確認", { prefs.confirmSec }, { prefs.confirmSec = it.toFloatOrNull() ?: 3f })
        check("必須是快速倒下才算跌倒", { prefs.requireFastFall }, { prefs.requireFastFall = it })

        title("對話與聲音")
        check("遠距離收音放大：叫名字時，遠處小聲的聲音先自動放大（最多 8 倍）再辨識", { prefs.wakeAgc }, { prefs.wakeAgc = it })
        val levels = listOf("low" to "低（比較不會誤叫醒）", "mid" to "中", "high" to "高（預設，遠處比較叫得到）")
        spinner("喚醒靈敏度（只影響叫名字；救命等緊急詞固定「中」）", levels.map { it.second }, levels.indexOfFirst { it.first == prefs.wakeSensitivity }.coerceAtLeast(2)) { prefs.wakeSensitivity = levels[it].first }
        val sources = listOf("voice_recognition" to "語音辨識（預設）", "mic" to "一般麥克風", "unprocessed" to "原始收音（不經手機處理）")
        spinner("收音模式（遠處叫不到時可以換換看；下次開始聽時生效）", sources.map { it.second }, sources.indexOfFirst { it.first == prefs.micSource }.coerceAtLeast(0)) { prefs.micSource = sources[it].first }
        check("對話收音放大：聊天、跌倒詢問時，小聲的話先自動放大（最多 8 倍）再送給 AI", { prefs.liveAgc }, { prefs.liveAgc = it })
        val liveMics = listOf("call" to "通話模式（預設：有回音消除，可以插話）", "recognition" to "語音辨識模式（收得比較遠；機器人說話時不能插話）")
        spinner("對話收音模式（聽不清楚時可以換換看；下次對話生效）", liveMics.map { it.second }, liveMics.indexOfFirst { it.first == prefs.liveMic }.coerceAtLeast(0)) { prefs.liveMic = liveMics[it].first }
        num("語速（0.6–1.2）", { prefs.speechRate }, { prefs.speechRate = (it.toFloatOrNull() ?: 0.9f).coerceIn(0.6f, 1.2f) })
        num("音調（0.8–1.5）", { prefs.speechPitch }, { prefs.speechPitch = (it.toFloatOrNull() ?: 1.1f).coerceIn(0.8f, 1.5f) })
        text("Gemini 金鑰（只在沒有雲端後端時使用）", { prefs.geminiKey }, { prefs.geminiKey = it }, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        if (faceThresholdVisible()) num("人臉辨識嚴格度（臉型差距門檻，預設 0.05；常認錯人就調小，常認不出來就調大）", { prefs.faceThreshold }, { prefs.faceThreshold = (it.toFloatOrNull() ?: 0.05f).coerceIn(0.01f, 0.2f) })

        title("智慧裝置與緊急撥號")
        check("串接手錶（Health Connect：心率、步數）", { prefs.healthConnect }, { prefs.healthConnect = it })
        hint("手錶要先配對在這支手機上，並在手錶的 App 裡開啟「同步到 Health Connect」。")
        col.addView(Button(this).apply {
            text = "授權讀取手錶資料"
            setOnClickListener {
                if (HealthConnectClient.getSdkStatus(this@SettingsActivity) == HealthConnectClient.SDK_AVAILABLE) askHealth.launch(HealthSync.PERMISSIONS)
                else runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.apps.healthdata")))
                }.onFailure { Toast.makeText(this@SettingsActivity, "這支手機沒有 Health Connect，請先安裝", Toast.LENGTH_LONG).show() }
            }
        })
        check("警報時用這支手機的 SIM 卡撥給家人（開擴音）", { prefs.autoCall }, { prefs.autoCall = it })
        check("展示模式（demo 用）：鏡頭偵測到的跌倒照常推播家屬 App、傳 LINE（暫停底盤時也一樣）；不打電話給家人、不通報 119", { prefs.demoMode }, { prefs.demoMode = it })
        hint("撥號順序和電話由家屬 App 的「通知與監護人」設定，每 3 分鐘沒人接手就撥下一位。需要插 SIM 卡並允許「電話」權限。")
        CheckBox(this).apply {
            text = "允許真的撥 119（正式交給長輩使用時才打開）"
            setTextColor(INK)
            isChecked = prefs.real119
            setOnCheckedChangeListener { box, on ->
                if (!on) return@setOnCheckedChangeListener
                // 打開前再確認一次，避免測試時不小心撥到真的急難專線
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("確定要允許真的撥 119？")
                    .setMessage("打開後，警報畫面的「打 119」會真的撥給消防局（沒有 SIM 卡也撥得出去）。\n\n測試、展示期間請保持關閉。")
                    .setPositiveButton("確定允許", null)
                    .setNegativeButton("取消") { _, _ -> box.isChecked = false }
                    .setOnCancelListener { box.isChecked = false }
                    .show()
            }
            col.addView(this); saves += { prefs.real119 = isChecked }
        }
        hint("關閉時（預設）是測試模式：按「打 119」只會說「測試模式，沒有真的撥打」，並記在事件報告裡。")

        title("專用裝置")
        check("螢幕固定（長者無法跳出 App）", { prefs.kioskLock }, { prefs.kioskLock = it })
        hint("要開機直接進入：系統設定 → 應用程式 → 預設應用程式 → 主畫面，選「Neara 照護機器人」。")

        // ================================================================ 儲存
        main.addView(Button(this).apply {
            text = "儲存"
            setOnClickListener {
                saves.forEach { it() }
                if (prefs.chassis == "s6" && runCatching { MiioCodec.tokenFromHex(prefs.s6Token) }.isFailure) {
                    // 說清楚哪裡不對（不顯示金鑰內容）
                    val t = prefs.s6Token
                    val bad = t.any { it !in "0123456789abcdef" }
                    val msg = "S6 金鑰格式不對：要剛好 32 個字，現在是 ${t.length} 個字" +
                        (if (bad) "，而且有不是 0–9、a–f 的字（可能複製到別的欄位，例如 BLE KEY）" else "") + "。其他設定已經存好了。"
                    AlertDialog.Builder(this@SettingsActivity).setTitle("金鑰格式不對").setMessage(msg).setPositiveButton("好", null).show()
                    return@setOnClickListener
                }
                Toast.makeText(this@SettingsActivity, "已儲存，部分設定重開 App 後生效", Toast.LENGTH_SHORT).show()
                finish()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 48 })
        advRef = adv
    }

    private var advRef: View? = null
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("advanced", advRef?.visibility == View.VISIBLE)
    }

    /** 去掉「TOKEN:」字樣與所有不是英文數字的字（空白、冒號、橫線、換行），轉小寫。 */
    private fun cleanToken(s: String) = s.replace(Regex("(?i)token"), "").filter { it.isLetterOrDigit() }.lowercase()

    /** 人臉辨識嚴格度只在家屬同意後才有意義。 */
    private fun faceThresholdVisible() = prefs.faceConsent

    companion object {
        // 品牌色（跟家屬 App 同一套）
        private val INK = Color.parseColor("#1D2B2A")
        private val MUTED = Color.parseColor("#5B6B68")
    }
}
