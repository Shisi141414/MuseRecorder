package com.neuroskill.muserecorder.ble

/**
 * 断线后的重连节奏（纯逻辑，不依赖安卓，便于单元测试）。
 *
 * 头环一旦与手机断开，大约只会再等 5 分钟；等不到重连就自己关机省电
 * （社区经验值，不是官方规格）。所以断线后的重连分两个阶段：
 *
 *  - **积极搜索**（断线后的 [ACTIVE_WINDOW_MS] 内）：先看头环是否还在线，
 *    然后直接连接；失败就按 [backoffMs] 稍等再试。这段时间里 App 保持不休眠。
 *  - **静候**（超过窗口之后）：改挂一个系统后台连接（头环一出现系统会自动连上），
 *    每 [rearmMs] 醒来重新探测一次，看到头环就直接连。这样不费电，
 *    用户按一下头环电源键开机后仍能自动连回来。
 */
object ReconnectPolicy {

    /** 断线后保持「积极搜索」的时间 */
    const val ACTIVE_WINDOW_MS = 5 * 60 * 1000L

    /** 每次探测头环是否在线的扫描时长 */
    const val PROBE_MS = 3000L

    /** 连续多少次「看到头环在线却连不上」后，提示用户重启手机蓝牙 */
    const val STUCK_AFTER = 3

    /** 静候阶段、正在录制时的唤醒间隔（秒级数据都在丢，探得勤一些） */
    const val REARM_RECORDING_MS = 30 * 1000L

    /** 静候阶段、未录制时的唤醒间隔 */
    const val REARM_IDLE_MS = 90 * 1000L

    /** 直接连接时，等系统回报「已连上」的上限 */
    const val CONNECT_WAIT_SEEN_MS = 20 * 1000L
    const val CONNECT_WAIT_UNSEEN_MS = 12 * 1000L

    private val BACKOFF_MS = longArrayOf(1000, 2000, 3000, 5000, 8000, 12000, 15000)

    /** 第 [retry] 次重连（≥1）之前等多久；逐步放慢，最长 15 秒 */
    fun backoffMs(retry: Int): Long =
        BACKOFF_MS[(retry - 1).coerceIn(0, BACKOFF_MS.size - 1)]

    /** 断线 [sinceDropMs] 之后是否该进入静候阶段 */
    fun isPassive(sinceDropMs: Long): Boolean = sinceDropMs >= ACTIVE_WINDOW_MS

    /** 静候阶段每次醒来的间隔 */
    fun rearmMs(recording: Boolean): Long =
        if (recording) REARM_RECORDING_MS else REARM_IDLE_MS

    /** 直接连接时等多久：看到头环在线就多给一点时间，没看到就早点收 */
    fun connectWaitMs(seen: Boolean): Long =
        if (seen) CONNECT_WAIT_SEEN_MS else CONNECT_WAIT_UNSEEN_MS
}
