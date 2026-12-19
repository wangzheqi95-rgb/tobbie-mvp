package tw.neara.core

/**
 * 喚醒詞與緊急詞（給 sherpa-onnx 關鍵詞偵測模型用）。
 * 模型的單位是拼音的「聲母＋韻母」（例如「小安」＝ x iǎo ān），所以每個詞都要先換成這種格式。
 *  - 緊急詞固定，事先換好（用 sherpa-onnx 的 text2token 產生、核對過）
 *  - 喚醒詞（機器人的名字）家屬可以改：手機上用 Android 內建的「漢字轉拼音」再拆成聲母＋韻母
 */
object WakeWords {
    const val DEFAULT_WAKE = "小安"
    const val DEFAULT_WAKE_TOKENS = "x iǎo ān"

    /** 緊急詞（繁體，對應 Replies.EMERGENCY_WORDS）→ 拼音單位。 */
    val EMERGENCY: Map<String, String> = linkedMapOf(
        "救命" to "j iù m ìng",
        // 「跌倒」拿掉了（2026-12-16）：聊天、看新聞提到這兩個字也會觸發跌倒詢問
        "好痛" to "h ǎo t òng",
        "救護車" to "j iù h ù ch ē",
        "起不來" to "q ǐ b ù l ái",
        "幫幫我" to "b āng b āng w ǒ",
    )

    private val INITIALS = listOf("zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w")

    /** 一個音節（帶聲調，例如 xiǎo）拆成聲母＋韻母；沒有聲母的（ān）就只有韻母。 */
    fun syllable(s0: String): List<String> {
        val s = s0.trim().lowercase()
        if (s.isEmpty()) return emptyList()
        val ini = INITIALS.firstOrNull { s.startsWith(it) && s.length > it.length }
        return if (ini == null) listOf(s) else listOf(ini, s.substring(ini.length))
    }

    /** 「xiǎo ān」→「x iǎo ān」。 */
    fun tokensFromPinyin(pinyin: String): String =
        pinyin.trim().split(Regex("[\\s']+")).flatMap { syllable(it) }.joinToString(" ")

    /**
     * 組成模型要的關鍵詞字串：「x iǎo ān @小安/j iù m ìng @救命/…」。
     * known＝模型認得的拼音單位（tokens.txt）；有不認得的單位就跳過那個詞（並回報），不讓整個模型載入失敗。
     */
    fun keywords(wakeLabel: String, wakeTokens: String, known: Set<String>?): Pair<String, List<String>> {
        val all = linkedMapOf(wakeLabel to wakeTokens).apply { EMERGENCY.forEach { (k, v) -> if (k != wakeLabel) put(k, v) } }
        val skipped = mutableListOf<String>()
        val lines = all.mapNotNull { (label, tokens) ->
            val ok = tokens.isNotBlank() && (known == null || tokens.split(" ").all { it in known })
            if (!ok) { skipped += label; null } else "$tokens @${label.replace(" ", "_")}"
        }
        return lines.joinToString("/") to skipped
    }

    /**
     * 分成兩組，各自用一個模型實例（同一段聲音餵兩份）：喚醒詞照設定的靈敏度（預設高），緊急詞固定「中」，
     * 這樣喚醒詞可以放寬、緊急詞不會因此在看電視時誤觸發警報。
     * （sherpa 單一關鍵詞的「:加分 #門檻」寫法在執行時傳進去實測沒有效果，所以用兩個實例。）
     */
    fun wakeOnly(wakeLabel: String, wakeTokens: String, known: Set<String>?): String? =
        wakeTokens.takeIf { it.isNotBlank() && (known == null || it.split(" ").all { t -> t in known }) }?.let { "$it @${wakeLabel.replace(" ", "_")}" }
    /** 通話中、等對方接時用說的掛斷：喚醒詞＋這些詞（例如「小安，掛掉」）。只說「掛掉」不算，免得聊天時誤掛。 */
    val HANG_UP: Map<String, String> = linkedMapOf(
        "掛掉" to "g uà d iào",
        "掛電話" to "g uà d iàn h uà",
        "不要打了" to "b ù y ào d ǎ l e",
        "結束通話" to "j ié sh ù t ōng h uà",
    )
    fun hangUpOnly(wakeLabel: String, wakeTokens: String, known: Set<String>?): String =
        HANG_UP.map { (k, v) -> "$wakeTokens $v" to "${wakeLabel.replace(" ", "_")}$k" }
            .filter { (t, _) -> wakeTokens.isNotBlank() && (known == null || t.split(" ").all { it in known }) }
            .joinToString("/") { (t, l) -> "$t @$l" }

    fun emergencyOnly(wakeLabel: String, known: Set<String>?): String =
        EMERGENCY.filter { (k, v) -> k != wakeLabel && (known == null || v.split(" ").all { it in known }) }.map { (k, v) -> "$v @$k" }.joinToString("/")

    /**
     * 喚醒靈敏度：低＝比較不會誤叫醒、高＝遠處比較叫得到。threshold 越低越容易觸發，score 越高越容易觸發。
     * 2026-12-16 用模型附的測試錄音加雜音實測：「高」在吵的時候抓到最多；再放寬（0.08／2.5）反而變少，所以沒有「最高」。
     */
    data class Sensitivity(val threshold: Float, val score: Float)
    fun sensitivity(level: String): Sensitivity = when (level) {
        "high" -> Sensitivity(0.15f, 2.0f)
        "low" -> Sensitivity(0.35f, 1.0f)
        else -> Sensitivity(0.25f, 1.5f)
    }
}
