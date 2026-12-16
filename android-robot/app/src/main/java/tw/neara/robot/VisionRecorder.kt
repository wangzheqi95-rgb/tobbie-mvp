package tw.neara.robot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import tw.neara.core.Pose
import tw.neara.core.VisionLogRules
import tw.neara.core.VisionRow
import tw.neara.core.WakeRow
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * 辨識紀錄（除錯用）：設定頁打開才記。
 *  - 每秒最多 5 筆數字 → vision-YYYY-MM-DD.csv
 *  - 「確認是人」改變、開始找人時，存一張寬 320 的小圖（畫上骨架）→ vision-YYYY-MM-DD-HHMMSS-事件.jpg
 *  - 喚醒詞收音音量每秒一筆 → vision-YYYY-MM-DD-wake.csv
 *  - 維護面板上那種一行一行的狀態（聽到小安、開始聊天、長輩說了什麼、警報…）→ vision-YYYY-MM-DD-app.log
 *  - 只留最近 3 天
 * 檔案在 /sdcard/Android/data/tw.neara.robot/files/vision-log/，只在手機上，不上傳；
 * Mac 上用 scripts/pull-vision-log.sh 抓回來。寫檔在背景執行緒，不拖慢相機。
 */
class VisionRecorder(ctx: Context) {
    val dir: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "vision-log").apply { mkdirs() }
    private val io = Executors.newSingleThreadExecutor()
    private var lastRowAt = 0L
    private var prevConfirmed: Boolean? = null
    private val lastSnapAt = mutableMapOf<String, Long>()
    private var cleanedDay = ""

    /** 每一幀呼叫；自己控制頻率。frame 只有要存小圖時才會用到。 */
    fun record(row: VisionRow, poses: List<Pose>, frame: () -> Bitmap?) {
        val event = VisionLogRules.snapEvent(prevConfirmed, row)
        prevConfirmed = row.confirmed
        // 有動作或狀態改變的那一幀一定記，其他每 0.2 秒最多一筆
        if (event == null && row.move.isEmpty() && row.t - lastRowAt < VisionLogRules.MIN_GAP_MS) return
        lastRowAt = row.t
        val line = row.csv()
        val day = VisionRow.day(row.t)
        io.execute {
            runCatching {
                val f = File(dir, "vision-$day.csv")
                val isNew = !f.exists()
                f.appendText((if (isNew) VisionRow.HEADER + "\n" else "") + line + "\n")
                if (cleanedDay != day) { cleanedDay = day; cleanup(day) }
            }
        }
        if (event != null && row.t - (lastSnapAt[event] ?: 0L) >= VisionLogRules.SNAP_GAP_MS) {
            lastSnapAt[event] = row.t
            val bmp = frame() ?: return
            val hhmmss = VisionRow.isoTime(row.t).substring(11, 19).replace(":", "")
            val copy = poses.map { it.toList() }
            io.execute { runCatching { saveSnap(bmp, copy, File(dir, "vision-$day-$hhmmss-$event.jpg"), event) } }
        }
    }

    /** 喚醒詞收音：每秒一筆（從收音執行緒呼叫，丟到寫檔執行緒）。 */
    fun recordWake(row: WakeRow) {
        val line = row.csv(); val day = VisionRow.day(row.t)
        io.execute {
            runCatching {
                val f = File(dir, "vision-$day-wake.csv")
                f.appendText((if (!f.exists()) WakeRow.HEADER + "\n" else "") + line + "\n")
            }
        }
    }

    /** 一行狀態紀錄（手機內建的紀錄只留得下最後幾十秒，偶發問題要靠這個查）。 */
    fun recordLine(t: Long, text: String) {
        val day = VisionRow.day(t)
        val line = VisionRow.isoTime(t).substring(11) + "  " + text.replace("\n", " ")
        io.execute { runCatching { File(dir, "vision-$day-app.log").appendText(line + "\n") } }
    }

    /** 骨架被分割模型判定「不像人」：存一張小圖（畫出骨架），檔名帶頭、身體的比例。 */
    fun snapNotPerson(t: Long, frame: Bitmap, pose: Pose, head: Double, body: Double) {
        val day = VisionRow.day(t)
        val hhmmss = VisionRow.isoTime(t).substring(11, 19).replace(":", "")
        val copy = frame.copy(Bitmap.Config.ARGB_8888, false) ?: return
        val event = "notperson-head%02d-body%02d".format((head * 100).toInt().coerceAtMost(99), (body * 100).toInt().coerceAtMost(99))
        io.execute { runCatching { saveSnap(copy, listOf(pose), File(dir, "vision-$day-$hhmmss-$event.jpg"), event) } }
    }

    private fun saveSnap(src: Bitmap, poses: List<Pose>, out: File, event: String) {
        val w = 320; val h = (src.height * w.toFloat() / src.width).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createScaledBitmap(src, w, h, true).copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(bmp)
        val dot = Paint().apply { isAntiAlias = true }
        val line = Paint().apply { color = Color.YELLOW; strokeWidth = 2f; isAntiAlias = true }
        val bones = listOf(11 to 12, 11 to 23, 12 to 24, 23 to 24, 11 to 13, 13 to 15, 12 to 14, 14 to 16, 23 to 25, 25 to 27, 24 to 26, 26 to 28, 0 to 11, 0 to 12)
        for (p in poses) {
            if (p.size < 29) continue
            for ((a, b) in bones) if (p[a].visibility >= 0.3f && p[b].visibility >= 0.3f)
                c.drawLine(p[a].x * w, p[a].y * h, p[b].x * w, p[b].y * h, line)
            for (lm in p) {
                // 可信度：綠＝高、橘＝中、紅＝低
                dot.color = when { lm.visibility >= 0.6f -> Color.GREEN; lm.visibility >= 0.3f -> Color.rgb(255, 160, 0); else -> Color.RED }
                c.drawCircle(lm.x * w, lm.y * h, 2.5f, dot)
            }
        }
        val text = Paint().apply { color = Color.WHITE; textSize = 14f; isAntiAlias = true; setShadowLayer(2f, 0f, 0f, Color.BLACK) }
        c.drawText(event, 6f, 18f, text)
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) }
        bmp.recycle()
    }

    private fun cleanup(today: String) {
        val names = dir.list()?.toList() ?: return
        VisionLogRules.expired(names, today).forEach { File(dir, it).delete() }
    }

    fun close() { io.shutdown() }
}
