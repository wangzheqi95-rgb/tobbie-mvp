package tw.neara.robot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import tw.neara.core.Landmark
import tw.neara.core.Pose

/**
 * 相機畫面 → MediaPipe 姿勢辨識（最多 2 人）→ 回呼 onPoses。
 * 只在記憶體中處理，影像不存檔、不上傳；事件發生時才另外截一張照片。
 */
class PoseAnalyzer(ctx: Context, private val onPoses: (List<Pose>, Int, Int) -> Unit) {
    private val landmarker: PoseLandmarker = create(ctx, Delegate.GPU) ?: create(ctx, Delegate.CPU)
        ?: error("姿勢辨識模型載入失敗（assets/pose_landmarker_lite.task 不存在？）")
    @Volatile var lastBitmap: Bitmap? = null; private set
    /** 視訊通話中：同一個鏡頭畫面也送去視訊（偵測繼續進行）。 */
    @Volatile var frameTap: ((Bitmap) -> Unit)? = null
    private var lastTs = 0L

    private fun create(ctx: Context, d: Delegate): PoseLandmarker? = runCatching {
        val base = BaseOptions.builder().setModelAssetPath("pose_landmarker_lite.task").setDelegate(d).build()
        val opts = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumPoses(2)
            .setMinPoseDetectionConfidence(0.5f) // 0.3 太寬鬆，椅子、衣服也會被當成人
            .setMinPosePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.3f)
            .setResultListener { result, image ->
                var poses: List<Pose> = result.landmarks().map { lm ->
                    lm.map { Landmark(it.x(), it.y(), it.visibility().orElse(1f)) }
                }
                val now = SystemClock.uptimeMillis()
                if (poses.isEmpty()) poses = rotatedRetry(result.timestampMs(), now)
                if (poses.isNotEmpty()) lastPersonMs = now
                onPoses(poses, image.width, image.height)
            }
            .setErrorListener { /* 單幀錯誤略過 */ }
            .build()
        PoseLandmarker.createFromOptions(ctx, opts)
    }.getOrNull()

    // ---- 找不到人時把畫面轉 90° 再找（躺著的人轉正後，姿勢模型比較抓得到）----
    // 只在剛看過人的 60 秒內、而且隔一幀才做，房間沒人時不多耗電。
    // 2026-12-23 公開資料集測過：UR Fall 躺著的畫面認出率再多約 4～5 個百分點，誤報不變。
    @Volatile private var lastPersonMs = 0L
    /** 轉 90° 後找到人的次數（診斷用）。 */
    @Volatile var rotatedHits = 0; private set
    private var retryTick = 0
    private val recentFrames = object : LinkedHashMap<Long, Bitmap>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, Bitmap>?) = size > 3
    }
    private val imageLandmarker: PoseLandmarker? by lazy { createImageMode(ctxApp) }
    private val ctxApp = ctx.applicationContext

    private fun createImageMode(ctx: Context): PoseLandmarker? = runCatching {
        val base = BaseOptions.builder().setModelAssetPath("pose_landmarker_lite.task").setDelegate(Delegate.CPU).build()
        PoseLandmarker.createFromOptions(ctx, PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(base).setRunningMode(RunningMode.IMAGE).setNumPoses(2)
            .setMinPoseDetectionConfidence(0.5f).setMinPosePresenceConfidence(0.5f).build())
    }.getOrNull()

    private fun rotatedRetry(ts: Long, now: Long): List<Pose> {
        if (now - lastPersonMs > ROTATE_WINDOW_MS) return emptyList()
        if (retryTick++ % 2 != 0) return emptyList()
        val bmp = synchronized(recentFrames) { recentFrames[ts] } ?: return emptyList()
        val lm = imageLandmarker ?: return emptyList()
        for (deg in intArrayOf(90, 270)) {
            val rot = runCatching {
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
            }.getOrNull() ?: continue
            val res = runCatching { lm.detect(BitmapImageBuilder(rot).build()) }.getOrNull() ?: continue
            if (res.landmarks().isEmpty()) continue
            rotatedHits++
            // 轉回原畫面座標：順轉 90° 時 (x', y') → (y', 1 - x')；逆轉（270°）時 (x', y') → (1 - y', x')
            return res.landmarks().map { pl ->
                pl.map {
                    val v = it.visibility().orElse(1f)
                    if (deg == 90) Landmark(it.y(), 1f - it.x(), v) else Landmark(1f - it.y(), it.x(), v)
                }
            }
        }
        return emptyList()
    }

    /** CameraX ImageAnalysis 的每一幀。 */
    fun analyze(proxy: ImageProxy) {
        try {
            val raw = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees
            val bmp = if (rot != 0) Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rot.toFloat()) }, true) else raw
            lastBitmap = bmp
            frameTap?.invoke(bmp)
            var ts = SystemClock.uptimeMillis()
            if (ts <= lastTs) ts = lastTs + 1 // MediaPipe 規定時間戳要遞增
            lastTs = ts
            synchronized(recentFrames) { recentFrames[ts] = bmp }
            landmarker.detectAsync(BitmapImageBuilder(bmp).build(), ts)
        } finally {
            proxy.close()
        }
    }

    fun close() { landmarker.close(); runCatching { imageLandmarker?.close() } }

    companion object { const val ROTATE_WINDOW_MS = 60_000L }
}
