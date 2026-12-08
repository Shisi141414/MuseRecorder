package com.neuroskill.muserecorder.ble

/**
 * 链路断开是谁造成的——由系统给的蓝牙状态码推断。
 *
 * 这一段不依赖安卓，便于单元测试；文案见 MuseBle.describeGattStatus。
 */
enum class LinkEnd {
    /** 本 App 自己发起的断开 */
    APP,

    /** 信号超时：头环一侧突然没了声音（离开范围、突然断电、强干扰都可能） */
    SIGNAL_LOST,

    /** 头环主动断开 */
    HEADBAND,

    /** 手机一侧断开（例如手机蓝牙被关闭或重启） */
    PHONE,

    /** 连接没能建立起来 */
    FAILED,

    /** 其它系统错误 */
    SYSTEM,
}

object LinkStatus {

    /** 看门狗等不到系统的「已断开」回报时使用的内部状态码 */
    const val NO_CALLBACK = Int.MIN_VALUE + 1

    /**
     * 状态码 → 归类。
     *
     * - 0：本 App 调用了断开，系统正常回报
     * - 8：连接监督超时（对端沉默）
     * - 19：对端（头环）主动终止
     * - 22：本机终止
     * - 62：连接未能建立（链路搭上了但握不上手）
     * - 133：安卓的通用蓝牙错误，没有具体原因
     * - 147：安卓 15 起新增的「连接超时」
     * - 257：系统蓝牙内部错误（常见于客户端句柄耗尽）
     */
    fun classify(status: Int): LinkEnd = when (status) {
        0, NO_CALLBACK -> LinkEnd.APP
        8, 147 -> LinkEnd.SIGNAL_LOST
        19 -> LinkEnd.HEADBAND
        22 -> LinkEnd.PHONE
        62 -> LinkEnd.FAILED
        133, 257 -> LinkEnd.SYSTEM
        else -> LinkEnd.SYSTEM
    }
}
