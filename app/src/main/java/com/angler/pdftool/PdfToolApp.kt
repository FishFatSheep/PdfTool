package com.angler.pdftool

import android.app.Application
import android.util.Log
import com.angler.pdftool.core.checkpoint.OverwriteJournal
import com.angler.pdftool.core.settings.SettingsStore
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlin.concurrent.thread

/**
 * PDFBox-Android 必须先初始化资源加载器，否则字体等内置资源不可用。
 *
 * 另外启动时在后台线程检查「覆盖原文件」的 journal：
 * 上次覆盖若被中断，这里自动判断并恢复（读写文件不能放主线程）。
 */
class PdfToolApp : Application() {

    companion object {
        private const val TAG = "PdfToolApp"

        /** 启动时的恢复结果，供 UI 取一次 */
        @Volatile
        private var recoveryMessage: String? = null

        /** 取走恢复提示（只提示一次） */
        fun consumeRecoveryMessage(): String? {
            val m = recoveryMessage
            recoveryMessage = null
            return m
        }
    }

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
        SettingsStore.init(this)

        thread(name = "journal-recover") {
            runCatching {
                val msg = OverwriteJournal.recoverIfNeeded(applicationContext)
                if (msg != null) {
                    recoveryMessage = msg
                    Log.i(TAG, msg)
                }
            }.onFailure { Log.w(TAG, "journal 恢复异常: ${it.message}") }
        }
    }
}