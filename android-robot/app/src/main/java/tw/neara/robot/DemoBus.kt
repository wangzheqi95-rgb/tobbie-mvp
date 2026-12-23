package tw.neara.robot

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** 家屬 App「模擬跌倒（展示）」指令（從推播或心跳來），at＝家屬按下的時間，用來去重。 */
object DemoBus {
    private val flow = MutableSharedFlow<Long>(extraBufferCapacity = 4)
    val requests: SharedFlow<Long> = flow
    fun post(at: Long) { flow.tryEmit(at) }
}
