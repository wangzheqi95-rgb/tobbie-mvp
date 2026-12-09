package tw.neara.robot

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import tw.neara.core.PersonCheck
import tw.neara.core.Pose

/**
 * 確認「這副骨架真的是人」的第二個模型：Google MediaPipe 多類別人像分割（Selfie Multiclass，Apache 2.0）。
 * 把骨架附近的畫面裁下來，模型把每個點分成 背景／頭髮／身體皮膚／臉／衣服／其他，
 * 再由 core 的 PersonCheck 檢查：頭的位置有沒有頭髮或臉、身體的位置有沒有衣服或皮膚。
 * 只在「還沒確認是人」的那幾秒才跑（每 0.4 秒最多一次），確認之後就不跑，幾乎不耗電。
 * 影像只在記憶體處理，不存檔、不上傳。
 */
class PersonSegmenter private constructor(private val seg: ImageSegmenter) {

    data class Result(val ok: Boolean, val head: Double, val body: Double)

    /** 在背景執行緒呼叫。frame：跟骨架同一張（已轉正的）畫面。 */
    fun check(frame: Bitmap, pose: Pose): Result? {
        val box = PersonCheck.cropBox(pose) ?: return null
        val x = (box.l * frame.width).toInt(); val y = (box.t * frame.height).toInt()
        val w = (box.w * frame.width).toInt().coerceAtMost(frame.width - x)
        val h = (box.h * frame.height).toInt().coerceAtMost(frame.height - y)
        if (w < 16 || h < 16) return null
        val crop = Bitmap.createBitmap(frame, x, y, w, h)
        val result = seg.segment(BitmapImageBuilder(crop).build())
        val mask = result.categoryMask().orElse(null) ?: return null
        val buf = ByteBufferExtractor.extract(mask)
        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
        val (head, body) = PersonCheck.segmentScores(bytes, mask.width, mask.height, pose, box) ?: return null
        return Result(head >= PersonCheck.HEAD_MIN && body >= PersonCheck.BODY_MIN, head, body)
    }

    fun close() = seg.close()

    companion object {
        const val MODEL = "selfie_multiclass_256x256.tflite"
        /** 模型不在（例如建置時沒下載到）就回傳 null，App 照舊只用骨架判斷。 */
        fun create(ctx: Context): PersonSegmenter? = runCatching {
            val opts = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.IMAGE)
                .setOutputCategoryMask(true)
                .setOutputConfidenceMasks(false)
                .build()
            PersonSegmenter(ImageSegmenter.createFromOptions(ctx, opts))
        }.getOrNull()
    }
}
