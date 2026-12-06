package tw.neara.robot

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * 一般電話（SIM 卡）的來電與通話狀態。
 *  - 響鈴：拿到來電號碼（需要「通話紀錄」權限），交給 onRinging
 *  - 通話中／掛斷：onOffhook／onIdle（通話中要讓出麥克風、暫停離線聆聽）
 * 接聽、拒接、開擴音用系統的 TelecomManager／AudioManager（需要「接聽電話」權限）。
 *
 * ⚠️ 還沒有 SIM 卡實測過：各家手機（尤其小米）的來電畫面、擴音行為可能不同。
 */
class PhoneWatcher(
    private val ctx: Context,
    private val onRinging: (number: String?) -> Unit,
    private val onOffhook: () -> Unit,
    private val onIdle: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var last = TelephonyManager.EXTRA_STATE_IDLE
    private var ringSeen = false
    private var pending: Runnable? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val st = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            @Suppress("DEPRECATION")
            val number = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            when (st) {
                TelephonyManager.EXTRA_STATE_RINGING -> {
                    // Android 9 以後同一通來電會收到兩次：先沒有號碼、再有號碼。等 0.8 秒，有號碼就用有號碼的那次
                    if (ringSeen && number == null) return
                    pending?.let { main.removeCallbacks(it) }
                    val r = Runnable { ringSeen = true; onRinging(number) }
                    pending = r
                    if (number != null) { main.post(r) } else main.postDelayed(r, 800)
                }
                TelephonyManager.EXTRA_STATE_OFFHOOK -> { cancelPending(); if (last != st) onOffhook() }
                TelephonyManager.EXTRA_STATE_IDLE -> { cancelPending(); ringSeen = false; if (last != st) onIdle() }
            }
            last = st
        }
    }

    private fun cancelPending() { pending?.let { main.removeCallbacks(it) }; pending = null }

    fun start() {
        if (!has(Manifest.permission.READ_PHONE_STATE)) return
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
    }

    fun stop() { cancelPending(); runCatching { ctx.unregisterReceiver(receiver) } }

    val ringing: Boolean get() = last == TelephonyManager.EXTRA_STATE_RINGING

    /** 接起來（需要「接聽電話」權限）。 */
    @Suppress("MissingPermission")
    fun accept(): Boolean {
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) return false
        return runCatching { ctx.getSystemService(TelecomManager::class.java).acceptRingingCall(); true }.getOrDefault(false)
    }

    /** 拒接（Android 9 以上才做得到；做不到就讓它響到停）。 */
    @Suppress("MissingPermission", "DEPRECATION")
    fun decline(): Boolean {
        if (Build.VERSION.SDK_INT < 28 || !has(Manifest.permission.ANSWER_PHONE_CALLS)) return false
        return runCatching { ctx.getSystemService(TelecomManager::class.java).endCall() }.getOrDefault(false)
    }

    /** 開擴音（長輩不用拿手機）。接起來後一點點時間才切得過去，所以會再試一次。 */
    @Suppress("DEPRECATION")
    fun speaker(on: Boolean) {
        val am = ctx.getSystemService(AudioManager::class.java)
        val route = {
            runCatching {
                if (Build.VERSION.SDK_INT >= 31) {
                    if (on) am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { am.setCommunicationDevice(it) }
                    else am.clearCommunicationDevice()
                } else {
                    am.isSpeakerphoneOn = on
                }
            }
        }
        route(); main.postDelayed({ route() }, 1200)
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
}
