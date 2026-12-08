package com.neuroskill.muserecorder.core

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 一个已完成的事件区间（时间与脑电 CSV 同源毫秒时钟） */
data class EventRecord(
    val name: String,
    val startMs: Long,
    val endMs: Long,
    val note: String,
)

/**
 * 当前事件跟踪：下拉选择=「已选」（不计时），点「开始」才开启区间；
 * 事件结束后保持「已选」，可以直接再点「开始」或更换事件，不用回列表重选。
 * 脑电记录进行时，选中的事件立即开始计时（见 [isRecording]）。
 * 纯状态机（时间可注入，可单元测试）；落盘由 [EventFileStore] 负责。
 */
class EventTracker(
    private val clock: () -> Long,
    private val onClosed: (EventRecord) -> Unit,
    /** 此刻是否正在记录脑电：记录中选中的事件立即开始 */
    private val isRecording: () -> Boolean = { false },
) {
    /** 当前事件名（已选；进行中也一直保留，结束后回到「已选」） */
    val selectedName = MutableStateFlow<String?>(null)

    /** 进行中的事件：name to startMs */
    val active = MutableStateFlow<Pair<String, Long>?>(null)
    val activeNote = MutableStateFlow("")

    /** 当前事件组（当前打开的事件表文件）内已完成的事件 */
    val sessionEvents = MutableStateFlow<List<EventRecord>>(emptyList())

    /** 下拉列表里的「当前事件」：进行中的那个，否则是已选的那个 */
    val currentName: String?
        get() = active.value?.first ?: selectedName.value

    /**
     * 下拉选择：设为当前事件。
     * 脑电记录中 → 立即开始计时；否则只是「已选」。
     * 点的就是当前正在进行的事件 → 什么都不做（不重新计时）。
     */
    @Synchronized
    fun select(name: String) {
        if (active.value?.first == name) return
        closeCurrent()
        selectedName.value = name
        if (isRecording()) start()
    }

    /** 开始当前事件（「开始」按钮）；同名事件已在进行中则不动 */
    @Synchronized
    fun start() {
        val name = selectedName.value ?: return
        if (active.value?.first == name) return
        closeCurrent()
        active.value = name to clock()
        activeNote.value = ""
    }

    /** 结束当前事件：收尾落盘。事件保持「已选」，可以直接再点「开始」 */
    @Synchronized
    fun closeCurrent() {
        val cur = active.value ?: return
        val rec = EventRecord(cur.first, cur.second, clock(), activeNote.value)
        sessionEvents.value = sessionEvents.value + rec
        active.value = null
        activeNote.value = ""
        selectedName.value = cur.first
        onClosed(rec)
    }

    /** 修改当前事件备注（仅进行中有效） */
    fun setNote(text: String) {
        if (active.value != null) activeNote.value = text
    }

    /** 从当前会话内存中移除一条事件（单事件删除用） */
    fun removeEvent(rec: EventRecord) {
        sessionEvents.value = sessionEvents.value - rec
    }
}

/**
 * 事件旁路文件 <记录名去.csv>_events.csv：
 *   Event,Start,End,Duration,Note   （Start/End 与主 CSV TimeStamp 同格式毫秒）
 */
class EventFileStore(private val context: Context) {

    companion object {
        private const val TAG = "EventFileStore"
        const val SUFFIX = "_events.csv"
        val TIME_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS"
    }

    private var sink: BufferedWriter? = null
    private var outputStream: OutputStream? = null
    private var fileUri: android.net.Uri? = null
    private var filePath: File? = null
    var fileName: String? = null
        private set

    val isOpen: Boolean get() = sink != null

    /** 打开（写表头）；失败返回 false */
    fun open(baseCsvName: String): Boolean {
        close()
        val name = baseCsvName.removeSuffix(".csv") + SUFFIX
        fileName = name
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MuseRecorder")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                fileUri = uri
                outputStream = context.contentResolver.openOutputStream(uri, "wt")
            } else {
                val dir = File(context.getExternalFilesDir(null), "MuseRecorder").apply { mkdirs() }
                val f = File(dir, name)
                filePath = f
                outputStream = FileOutputStream(f)
            }
            val os = outputStream ?: return false
            sink = BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8))
            sink!!.write("Event,Start,End,Duration,Note\n")
            sink!!.flush()
            true
        } catch (e: Exception) {
            Log.e(TAG, "open failed", e)
            close()
            false
        }
    }

    /** 追加一行事件（在 IO 线程调用） */
    fun write(rec: EventRecord) {
        try {
            val fmt = SimpleDateFormat(TIME_FORMAT, Locale.US)
            val dur = String.format(Locale.US, "%.1f", (rec.endMs - rec.startMs) / 1000.0)
            sink?.let {
                it.write(csv(rec.name) + "," + csv(fmt.format(Date(rec.startMs))) + "," +
                    csv(fmt.format(Date(rec.endMs))) + "," + csv(dur) + "," + csv(rec.note) + "\n")
                it.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "write failed", e)
        }
    }

    fun close() {
        try { sink?.flush() } catch (_: Exception) {}
        try { sink?.close() } catch (_: Exception) {}
        sink = null
        try { outputStream?.close() } catch (_: Exception) {}
        outputStream = null
        fileUri = null
        filePath = null
    }

    private fun csv(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) {
            "\"" + s.replace("\"", "\"\"") + "\""
        } else s
}

/** 简单的带引号 CSV 行解析（事件表读取用） */
fun parseCsvLine(line: String): List<String> {
    val out = ArrayList<String>()
    val sb = StringBuilder()
    var inQuote = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        when {
            inQuote && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> {
                sb.append('"'); i++
            }
            c == '"' -> inQuote = !inQuote
            c == ',' && !inQuote -> {
                out.add(sb.toString()); sb.setLength(0)
            }
            else -> sb.append(c)
        }
        i++
    }
    out.add(sb.toString())
    return out
}
