package com.neuroskill.muserecorder.ui

import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.neuroskill.muserecorder.R
import com.neuroskill.muserecorder.core.MuseHub
import kotlinx.coroutines.launch

/**
 * 「结束」事件前的备注框（只有「确定」，可以留空）。
 * 手动点事件面板上的「结束」，和在页面上点「停止」结束脑电，共用这一个。
 *
 * @param expected 弹框时正在进行的事件。按「确定」时它已经不是进行中的事件了（比如中途自己结束），就什么都不做
 * @param after 备注记下、事件收尾之后要做的事
 */
internal fun Fragment.showEventEndNoteDialog(expected: Pair<String, Long>, after: () -> Unit = {}) {
    val ctx = context ?: return
    val input = EditText(ctx).apply {
        text.insert(0, MuseHub.tracker.activeNote.value)
        hint = getString(R.string.event_note)
    }
    AlertDialog.Builder(ctx)
        .setTitle(expected.first)
        .setView(input)
        .setCancelable(false)
        .setPositiveButton(R.string.ok) { _, _ ->
            if (MuseHub.tracker.active.value == expected) {
                MuseHub.tracker.setNote(input.text.toString().trim())
                MuseHub.tracker.closeCurrent()
            }
            after()
        }
        .show()
}

/**
 * 在页面上点「停止」结束脑电。
 * 有事件正在进行：先弹备注框（和手动点「结束」一样），按「确定」后事件随记录一起结束，事件保持「已选」；
 * 没有就直接停止。
 * 通知栏的「停止记录」、断开连接、记录出错不走这里——那边事件直接结束，不弹框。
 *
 * @param after 记录完全停下之后要做的事（刷新页面）
 */
internal fun Fragment.stopRecordingFromUi(after: () -> Unit = {}) {
    val active = MuseHub.tracker.active.value
    if (active != null) {
        showEventEndNoteDialog(active) { stopRecordingNow(after) }
    } else {
        stopRecordingNow(after)
    }
}

private fun Fragment.stopRecordingNow(after: () -> Unit) {
    if (view == null) return          // 弹框期间页面已经被关掉
    viewLifecycleOwner.lifecycleScope.launch {
        MuseHub.stopRecording()
        MuseHub.maybeStopService()
        after()
    }
}
