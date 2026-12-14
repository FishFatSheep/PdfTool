package com.angler.pdftool.ui.common

import android.content.Intent
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.angler.pdftool.R
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.ui.security.DecryptActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 统一的「此 PDF 需要密码」对话框与密码输入。
 *
 * 单文件入口：弹对话框，引导去「解密」。
 * 批量处理：用 [askPassword] 挂起等待用户输入。
 */
object PdfPasswordDialogs {

    /**
     * 显示「此 PDF 需要密码」。
     *
     * @param fileName 文件名
     * @param uri      源文件 URI（可为 null；有则「去解密」会直接带入）
     * @param onInputPassword 非 null 时额外提供「输入密码」按钮（批量用）
     */
    fun showNeedPassword(
        activity: AppCompatActivity,
        fileName: String,
        uri: android.net.Uri?,
        onInputPassword: ((String) -> Unit)? = null,
    ) {
        val builder = AlertDialog.Builder(activity)
            .setTitle("此 PDF 需要密码")
            .setMessage("$fileName\n\n${PdfError.HINT_GO_DECRYPT}")
            .setPositiveButton("去解密") { _, _ ->
                activity.startActivity(
                    Intent(activity, DecryptActivity::class.java).apply {
                        if (uri != null) putExtra(DecryptActivity.EXTRA_URI, uri.toString())
                    },
                )
            }
            .setNegativeButton(R.string.cancel, null)

        if (onInputPassword != null) {
            builder.setNeutralButton("输入密码") { _, _ ->
                val d = activity.resources.displayMetrics.density
                val et = EditText(activity).apply {
                    hint = "打开密码"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                val c = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
                }
                c.addView(et)
                AlertDialog.Builder(activity)
                    .setTitle("输入密码")
                    .setMessage(fileName)
                    .setView(c)
                    .setPositiveButton("确定") { _, _ ->
                        onInputPassword(et.text?.toString().orEmpty())
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
        builder.show()
    }

    /** 批量用：挂起等待输入密码；返回 null 表示跳过 */
    suspend fun askPassword(
        activity: AppCompatActivity,
        fileName: String,
        remembered: String? = null,
    ): String? = suspendCancellableCoroutine { cont ->
        activity.runOnUiThread {
            val d = activity.resources.displayMetrics.density
            val et = EditText(activity).apply {
                hint = "打开密码"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(remembered ?: "")
            }
            val c = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
            }
            c.addView(et)

            AlertDialog.Builder(activity)
                .setTitle("输入密码")
                .setMessage(fileName)
                .setView(c)
                .setPositiveButton("确定") { _, _ ->
                    cont.resume(et.text?.toString().orEmpty())
                }
                .setNegativeButton("跳过") { _, _ -> cont.resume(null) }
                .setCancelable(false)
                .show()
        }
    }

    /** 统一的错误提示（已中文化） */
    fun showOpenFailure(activity: AppCompatActivity, fileName: String, message: String) {
        AlertDialog.Builder(activity)
            .setTitle("无法打开")
            .setMessage("$fileName\n\n$message")
            .setPositiveButton("确定", null)
            .show()
    }
}