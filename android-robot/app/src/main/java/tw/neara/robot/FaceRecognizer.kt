package tw.neara.robot

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import org.json.JSONArray
import tw.neara.core.FaceMatch
import tw.neara.core.FaceMatcher
import tw.neara.core.FaceSignature
import tw.neara.core.Point3
import java.io.File

/**
 * 人臉辨識（只在這支手機上）：MediaPipe 臉部特徵點 → 臉型比例數字 → 跟登記過的人比對。
 * 存檔 faces.json 在 App 私有空間，只有名字和數字，沒有照片；家屬關掉同意時整個刪掉。
 * 每 1.5 秒才看一次（不是每一幀），省電也不搶姿勢辨識的效能。
 */
class FaceRecognizer(ctx: Context, private val prefs: Prefs) {
    private val file = File(ctx.filesDir, "faces.json")
    val matcher = FaceMatcher(threshold = prefs.faceThreshold.toDouble())
    private val landmarker: FaceLandmarker = FaceLandmarker.createFromOptions(ctx,
        FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("face_landmarker.task").build())
            .setRunningMode(RunningMode.IMAGE)
            .setNumFaces(2)
            .setMinFaceDetectionConfidence(0.5f)
            .build())

    init { load() }

    /** 畫面裡每張「正面」的臉的特徵（側臉、太小的臉略過）。 */
    fun signatures(b: Bitmap): List<DoubleArray> {
        val r = landmarker.detect(BitmapImageBuilder(b).build())
        val aspect = b.width.toDouble() / b.height
        return r.faceLandmarks().mapNotNull { lm ->
            val pts = lm.map { Point3(it.x().toDouble(), it.y().toDouble(), it.z().toDouble()) }
            val w = (pts[263].x - pts[33].x) * aspect
            if (w < 0.04) null else FaceSignature.of(pts, aspect) // 兩眼距離不到畫面寬 4% → 太遠，不比
        }
    }

    /** 認臉＋臉在畫面的位置（鼻尖，0–1）：給「只跟某一個人」對到骨架用。 */
    fun recognizeAt(b: Bitmap): List<Triple<FaceMatch, Float, Float>> {
        matcher.threshold = prefs.faceThreshold.toDouble()
        val r = landmarker.detect(BitmapImageBuilder(b).build())
        val aspect = b.width.toDouble() / b.height
        return r.faceLandmarks().mapNotNull { lm ->
            val pts = lm.map { Point3(it.x().toDouble(), it.y().toDouble(), it.z().toDouble()) }
            val w = (pts[263].x - pts[33].x) * aspect
            if (w < 0.04) null else FaceSignature.of(pts, aspect)?.let { Triple(matcher.match(it), lm[1].x(), lm[1].y()) }
        }
    }

    fun recognize(b: Bitmap): List<FaceMatch> {
        matcher.threshold = prefs.faceThreshold.toDouble()
        return signatures(b).map { matcher.match(it) }
    }

    fun enroll(name: String, samples: List<DoubleArray>) { matcher.enroll(name, samples); save() }
    fun remove(name: String) { matcher.remove(name); save() }
    fun wipe() { matcher.clear(); file.delete() }
    val names: List<String> get() = matcher.people.map { it.name }

    private fun save() { file.writeText(matcher.toJson()) }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            matcher.load((0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val ss = o.getJSONArray("samples")
                o.getString("name") to (0 until ss.length()).map { k -> val a = ss.getJSONArray(k); DoubleArray(a.length()) { a.getDouble(it) } }
            })
        }.onFailure { file.delete() } // 檔案壞了就當沒登記
    }

    fun close() = landmarker.close()

    companion object {
        /** 只讀檔看登記了誰（設定頁用，不用載入模型）。 */
        fun enrolledNames(ctx: Context): List<String> = runCatching {
            val arr = JSONArray(File(ctx.filesDir, "faces.json").readText())
            (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }
        }.getOrDefault(emptyList())

        fun removeFromFile(ctx: Context, name: String) {
            val f = File(ctx.filesDir, "faces.json")
            runCatching {
                val arr = JSONArray(f.readText()); val out = JSONArray()
                for (i in 0 until arr.length()) if (arr.getJSONObject(i).getString("name") != name) out.put(arr.getJSONObject(i))
                f.writeText(out.toString())
            }
        }
    }
}
