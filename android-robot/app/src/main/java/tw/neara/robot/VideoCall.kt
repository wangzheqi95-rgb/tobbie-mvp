package tw.neara.robot

import android.content.Context
import android.graphics.Bitmap
import android.view.SurfaceView
import android.view.ViewGroup
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IAudioFrameObserver
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.audio.AudioParams
import java.nio.ByteOrder
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineConfig
import io.agora.rtc2.video.AgoraVideoFrame
import io.agora.rtc2.video.VideoCanvas
import java.nio.ByteBuffer

/**
 * 機器人端視訊通話（Agora）。
 * 鏡頭同時要做跌倒偵測，所以不讓 Agora 自己開鏡頭，而是把姿勢辨識用的同一張畫面「推」給 Agora（自訂影像來源）。
 * 畫面約每秒 10 張、縮到 640 寬以內，省流量也省電。
 */
class VideoCall(
    private val ctx: Context,
    private val remoteContainer: ViewGroup,
    private val onEvent: (String) -> Unit,
    private val onRemoteLeft: () -> Unit,
    /** 對方加入頻道（機器人打出去時＝家人接起來了）。 */
    private val onRemoteJoined: () -> Unit = {},
    /** 麥克風錄到的聲音（16kHz、單聲道、16 位元），給「小安，掛掉」用；在視訊的錄音執行緒呼叫。 */
    private val onMicPcm: ((ShortArray, Int, Int) -> Unit)? = null,
) {
    private var engine: RtcEngine? = null
    private var lastPush = 0L
    @Volatile var active = false; private set

    fun join(appId: String, channel: String, token: String, uid: Int) {
        val handler = object : IRtcEngineEventHandler() {
            override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) { onEvent("已接通") }
            override fun onUserJoined(remoteUid: Int, elapsed: Int) {
                remoteContainer.post {
                    val v = SurfaceView(ctx)
                    remoteContainer.removeAllViews(); remoteContainer.addView(v)
                    engine?.setupRemoteVideo(VideoCanvas(v, VideoCanvas.RENDER_MODE_HIDDEN, remoteUid))
                    onRemoteJoined()
                }
            }
            override fun onUserOffline(remoteUid: Int, reason: Int) { remoteContainer.post { onRemoteLeft() } }
            override fun onError(err: Int) { onEvent("視訊錯誤（代碼 $err）") }
        }
        val e = RtcEngine.create(RtcEngineConfig().apply { mContext = ctx.applicationContext; mAppId = appId; mEventHandler = handler })
        e.enableVideo()
        e.setExternalVideoSource(true, false, Constants.ExternalVideoSourceType.VIDEO_FRAME)
        e.setDefaultAudioRoutetoSpeakerphone(true) // 開擴音，長輩不用拿手機
        val opts = ChannelMediaOptions().apply {
            channelProfile = Constants.CHANNEL_PROFILE_COMMUNICATION
            clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
            publishCameraTrack = false
            publishCustomVideoTrack = true
            publishMicrophoneTrack = true
            autoSubscribeAudio = true
            autoSubscribeVideo = true
        }
        val tap = onMicPcm
        if (tap != null) runCatching {
            e.setRecordingAudioFrameParameters(16000, 1, Constants.RAW_AUDIO_FRAME_OP_MODE_READ_ONLY, 160)
            e.registerAudioFrameObserver(MicTap(tap))
        }.onFailure { onEvent("通話中語音掛斷無法啟動") }
        e.joinChannel(token, channel, uid, opts)
        engine = e
        active = true
    }

    /** 由姿勢辨識執行緒呼叫：把畫面送去視訊（最多每秒 10 張）。 */
    fun pushFrame(bmp: Bitmap) {
        val e = engine ?: return
        val now = System.currentTimeMillis()
        if (now - lastPush < 100) return
        lastPush = now
        val scale = minOf(1f, 640f / bmp.width)
        val src = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val buf = ByteBuffer.allocate(src.byteCount)
        src.copyPixelsToBuffer(buf) // ARGB_8888 在記憶體中的順序就是 RGBA
        val f = AgoraVideoFrame().apply {
            format = AgoraVideoFrame.FORMAT_RGBA
            timeStamp = now
            stride = src.width
            height = src.height
            this.buf = buf.array()
        }
        e.pushExternalVideoFrame(f)
    }

    fun leave() {
        active = false
        runCatching { engine?.registerAudioFrameObserver(null) }
        engine?.leaveChannel()
        engine = null
        RtcEngine.destroy()
        remoteContainer.post { remoteContainer.removeAllViews() }
    }
}

/** 只讀麥克風那一路的聲音（不改聲音），轉成 16 位元陣列交出去。 */
private class MicTap(private val sink: (ShortArray, Int, Int) -> Unit) : IAudioFrameObserver {
    private var buf = ShortArray(160)
    private var warned = false
    private val params = AudioParams(16000, 1, Constants.RAW_AUDIO_FRAME_OP_MODE_READ_ONLY, 160)
    override fun onRecordAudioFrame(channelId: String?, type: Int, samplesPerChannel: Int, bytesPerSample: Int, channels: Int, samplesPerSec: Int, buffer: ByteBuffer?, renderTimeMs: Long, avsyncType: Int): Boolean {
        val b = buffer ?: return true
        if (bytesPerSample != 2 || samplesPerSec <= 0) { if (!warned) { warned = true; sink(ShortArray(0), 0, -bytesPerSample) }; return true }
        val n = samplesPerChannel * channels
        if (buf.size < n) buf = ShortArray(n)
        val sb = b.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val m = minOf(n, sb.remaining())
        sb.get(buf, 0, m)
        if (channels <= 1) sink(buf, m, samplesPerSec) else { val mono = ShortArray(m / channels) { buf[it * channels] }; sink(mono, mono.size, samplesPerSec) }
        return true
    }
    override fun onPlaybackAudioFrame(channelId: String?, type: Int, samplesPerChannel: Int, bytesPerSample: Int, channels: Int, samplesPerSec: Int, buffer: ByteBuffer?, renderTimeMs: Long, avsyncType: Int) = true
    override fun onMixedAudioFrame(channelId: String?, type: Int, samplesPerChannel: Int, bytesPerSample: Int, channels: Int, samplesPerSec: Int, buffer: ByteBuffer?, renderTimeMs: Long, avsyncType: Int) = true
    override fun onEarMonitoringAudioFrame(type: Int, samplesPerChannel: Int, bytesPerSample: Int, channels: Int, samplesPerSec: Int, buffer: ByteBuffer?, renderTimeMs: Long, avsyncType: Int) = true
    override fun onPlaybackAudioFrameBeforeMixing(channelId: String?, uid: Int, type: Int, samplesPerChannel: Int, bytesPerSample: Int, channels: Int, samplesPerSec: Int, buffer: ByteBuffer?, renderTimeMs: Long, avsyncType: Int, rtpTimestamp: Int) = true
    override fun getObservedAudioFramePosition() = Constants.POSITION_RECORD
    override fun getRecordAudioParams() = params
    override fun getPlaybackAudioParams() = params
    override fun getMixedAudioParams() = params
    override fun getEarMonitoringAudioParams() = params
}
