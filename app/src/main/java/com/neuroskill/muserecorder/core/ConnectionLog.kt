package com.neuroskill.muserecorder.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.neuroskill.muserecorder.ble.LogKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * 连接日志：内存里留最近 [MAX_LINES] 条，同时写进
 * `Download/MuseRecorder/connection-log.txt`（旧系统写应用外部目录）。
 *
 * 以前日志只在内存里：App 一旦被系统结束，断线前后的记录就全没了，
 * 事后根本无从判断是头环先关机还是先丢的链接。现在重启后会把上次的记录读回来，
 * 接着显示这次的内容。
 */
object ConnectionLog {

    private const val TAG = "ConnectionLog"
    private const val DIR_NAME = "MuseRecorder"
    const val FILE_NAME = "connection-log.txt"

    /** 系统给重名文件改名后的前缀：connection-log (1).txt */
    private const val NUMBERED_PREFIX = "connection-log ("
    const val MAX_LINES = 400

    private val buf = ArrayDeque<MuseHub.LogLine>()
    private var saving: Job? = null
    @Volatile private var dirty = false

    fun snapshot(): List<MuseHub.LogLine> = synchronized(buf) { buf.toList() }

    fun add(line: MuseHub.LogLine): List<MuseHub.LogLine> = synchronized(buf) {
        buf.addLast(line)
        trimLocked()
        dirty = true
        buf.toList()
    }

    /** 把更早的记录（上次运行留下的）插到最前面 */
    fun prepend(older: List<MuseHub.LogLine>): List<MuseHub.LogLine> = synchronized(buf) {
        if (older.isNotEmpty()) {
            buf.addAll(0, older)
            trimLocked()
        }
        buf.toList()
    }

    private fun trimLocked() {
        while (buf.size > MAX_LINES) buf.removeFirst()
    }

    fun clear(): List<MuseHub.LogLine> = synchronized(buf) {
        buf.clear()
        dirty = false
        buf.toList()
    }

    // ---------------- 文本格式 ----------------

    /** 每行一条：时间 ⇥ 类别 ⇥ 内容 */
    fun serialize(lines: List<MuseHub.LogLine>): String {
        val sb = StringBuilder()
        for (l in lines) {
            sb.append(l.time).append('\t').append(l.kind.name).append('\t')
                .append(l.text.replace('\n', ' ').replace('\r', ' ')).append('\n')
        }
        return sb.toString()
    }

    fun parse(text: String): List<MuseHub.LogLine> {
        val out = ArrayList<MuseHub.LogLine>()
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty()) continue
            val p = line.split('\t', limit = 3)
            if (p.size != 3) continue
            val kind = try { LogKind.valueOf(p[1]) } catch (_: Exception) { LogKind.INFO }
            out.add(MuseHub.LogLine(p[0], p[2], kind))
        }
        return out
    }

    // ---------------- 落盘 ----------------

    /** 有新内容就尽快写盘（重要日志用；已有一写在途则交给周期落盘） */
    fun saveSoon(context: Context, scope: CoroutineScope) {
        if (saving?.isActive == true) return
        dirty = false
        val text = serialize(snapshot())
        saving = scope.launch(Dispatchers.IO) { writeAll(context, text) }
    }

    /** 周期落盘（IO 线程调用） */
    fun flush(context: Context) {
        if (!dirty || saving?.isActive == true) return
        dirty = false
        writeAll(context, serialize(snapshot()))
    }

    /** 读回上次留下的日志（IO 线程调用） */
    fun load(context: Context): List<MuseHub.LogLine> {
        val external = File(context.getExternalFilesDir(null), DIR_NAME).let { dir ->
            File(dir, FILE_NAME).takeIf { it.isFile }?.readText()
        }
        val text = external ?: readDownloads(context)
        return try { text?.let { parse(it) } ?: emptyList() } catch (_: Exception) { emptyList() }
    }

    private fun writeAll(context: Context, text: String) {
        // 1) 应用外部目录：必定可写，留底
        try {
            val dir = File(context.getExternalFilesDir(null), DIR_NAME).apply { mkdirs() }
            File(dir, FILE_NAME).writeText(text)
        } catch (e: Exception) {
            Log.w(TAG, "write external copy failed", e)
        }
        // 2) Download/MuseRecorder：用户用文件管理器就能取走
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                writeDownloads(context, text)
            } catch (e: Exception) {
                Log.w(TAG, "write downloads copy failed", e)
            }
        }
    }

    /**
     * 在 Download/MuseRecorder 里找连接日志。
     * 文件夹里已经有同名文件、但不是本应用写的（比如用户从别处拷进来的）时，系统会把新文件改名成
     * 「connection-log (1).txt」；带序号的也要认出来，否则之后每次落盘都会新建一个文件
     */
    private fun findDownloads(context: Context): Uri? {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val where = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND (" +
            "${MediaStore.Downloads.DISPLAY_NAME} = ? OR ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?)"
        val args = arrayOf("%/$DIR_NAME/%", FILE_NAME, NUMBERED_PREFIX + "%")
        return context.contentResolver.query(
            collection, arrayOf(MediaStore.Downloads._ID), where, args,
            "${MediaStore.Downloads._ID} ASC",      // 最早建的那个
        )?.use { c -> if (c.moveToFirst()) Uri.withAppendedPath(collection, c.getLong(0).toString()) else null }
    }

    private fun readDownloads(context: Context): String? = try {
        findDownloads(context)?.let { uri ->
            context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }
    } catch (_: Exception) {
        null
    }

    private fun writeDownloads(context: Context, text: String): Boolean {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val existing = findDownloads(context)
        if (existing != null) {
            resolver.openOutputStream(existing, "wt")?.use { it.write(text.toByteArray()) }
            return true
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DIR_NAME)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return false
        var ok = false
        try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()); ok = true }
        } finally {
            resolver.update(
                uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null,
            )
        }
        return ok
    }
}
