package com.neuroskill.muserecorder.core

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 蓝牙开关状态变化。
 * 关闭：不断掉重连意愿，蓝牙层会等到重新打开后自动继续；
 * 打开：立刻唤醒重连循环，不必等到下一轮定时。
 */
class BluetoothStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // 进程只是被这条广播拉起（App 没在运行）：内部还没初始化，没有连接需要处理，直接返回
        if (!MuseHub.isInitialized) return
        if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF ->
                    MuseHub.onBluetoothOff()
                BluetoothAdapter.STATE_ON -> MuseHub.onBluetoothOn()
            }
        }
    }
}
