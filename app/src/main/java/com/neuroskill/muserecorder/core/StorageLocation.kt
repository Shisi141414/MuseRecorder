package com.neuroskill.muserecorder.core

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * 记录文件存放的位置（脑电数据、事件表、连接日志都在一起）：
 *  - Android 10 及以上：下载 / MuseRecorder
 *  - Android 7–9：本应用外部数据目录下的 MuseRecorder
 * 这里的「打开文件夹」没有统一标准，不同手机的文件管理器支持程度不同，
 * 所以给出按顺序尝试的几种方式，都打不开时由调用方把路径显示给用户。
 */
object StorageLocation {

    const val DIR_NAME = "MuseRecorder"

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    /** 文件夹的完整路径（给用户看的） */
    fun folderPath(ctx: Context): File =
        if (Build.VERSION.SDK_INT >= 29) {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DIR_NAME)
        } else {
            File(ctx.getExternalFilesDir(null), DIR_NAME)
        }

    /** 依次尝试的「打开这个文件夹」的方式（越靠前越直接） */
    fun openFolderIntents(ctx: Context): List<Intent> {
        // 在系统「文件」应用里打开某个文件夹：用的是系统文件库给这个文件夹的地址
        fun openFolder(relativePath: String): Intent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:$relativePath"),
                    DocumentsContract.Document.MIME_TYPE_DIR,
                )
            }

        return if (Build.VERSION.SDK_INT >= 29) {
            listOf(
                openFolder(Environment.DIRECTORY_DOWNLOADS + "/" + DIR_NAME),  // 下载 / MuseRecorder
                openFolder(Environment.DIRECTORY_DOWNLOADS),                    // 退一步：下载目录
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS),                  // 再退一步：系统的「下载」界面
            )
        } else {
            val appFiles = "Android/data/" + ctx.packageName + "/files"
            listOf(
                openFolder("$appFiles/$DIR_NAME"),
                openFolder(appFiles),
            )
        }
    }
}
