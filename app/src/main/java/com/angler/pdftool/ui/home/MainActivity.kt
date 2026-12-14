package com.angler.pdftool.ui.home

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.angler.pdftool.R
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.databinding.ActivityMainBinding
import com.angler.pdftool.ui.reader.PdfReaderActivity
import com.angler.pdftool.ui.settings.SettingsActivity

/**
 * 首页：功能区入口。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private data class Feature(
        val titleRes: Int,
        val descRes: Int,
        val ready: Boolean = false,
        val onClick: (() -> Unit)? = null,
    )

    /** 从首页选一个 PDF 打开阅读器 */
    private val pickForReading = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            startActivity(
                Intent(this, PdfReaderActivity::class.java)
                    .putExtra(PdfReaderActivity.EXTRA_URI, uri.toString())
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        buildFeatureList()
    }

    override fun onResume() {
        super.onResume()
        refreshMemoryModeHint()
        // 覆盖原文件被中断时的崩溃恢复提示（只提示一次）
        com.angler.pdftool.PdfToolApp.consumeRecoveryMessage()?.let { msg ->
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("覆盖恢复检查")
                .setMessage(msg)
                .setPositiveButton(R.string.ok, null)
                .show()
        }
    }

    private fun refreshMemoryModeHint() {
        val mode = SettingsStore.memoryMode
        binding.tvMemoryMode.text = buildString {
            append("处理模式：").append(MemoryProfile.describe(mode))
            append("　　临时上限：").append(SettingsStore.scratchLimit.label)
        }
    }

    private fun buildFeatureList() {
        val features = listOf(
            Feature(
                R.string.feature_assemble, R.string.feature_assemble_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.assemble.AssembleActivity::class.java)) },
            ),
            Feature(
                R.string.feature_ink, R.string.feature_ink_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.ink.InkActivity::class.java)) },
            ),
            Feature(
                R.string.feature_image2pdf, R.string.feature_image2pdf_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.image2pdf.Image2PdfActivity::class.java)) },
            ),
            Feature(
                R.string.feature_whiteboard, R.string.feature_whiteboard_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.whiteboard.WhiteboardStartActivity::class.java)) },
            ),
            Feature(
                R.string.feature_watermark, R.string.feature_watermark_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.watermark.WatermarkStartActivity::class.java)) },
            ),
            Feature(
                R.string.feature_decrypt, R.string.feature_decrypt_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.security.DecryptActivity::class.java)) },
            ),
            Feature(
                R.string.feature_encrypt, R.string.feature_encrypt_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.security.EncryptActivity::class.java)) },
            ),
            Feature(
                R.string.feature_batch, R.string.feature_batch_desc,
                ready = true,
                onClick = { startActivity(Intent(this, com.angler.pdftool.ui.batch.BatchActivity::class.java)) },
            ),
            Feature(
                R.string.feature_reader, R.string.feature_reader_desc,
                ready = true,
                onClick = { pickPdfForReading() },
            ),
        )

        val inflater = LayoutInflater.from(this)
        binding.featureList.removeAllViews()
        features.forEach { f ->
            val item = com.angler.pdftool.databinding.ItemFeatureCardBinding.inflate(
                inflater, binding.featureList, false
            )
            item.tvTitle.setText(f.titleRes)
            item.tvDesc.setText(
                if (f.ready) getString(f.descRes)
                else getString(f.descRes) + "　·　计划中"
            )
            item.root.setOnClickListener {
                val action = f.onClick
                if (action != null && f.ready) action()
                else toast(getString(R.string.coming_soon))
            }
            binding.featureList.addView(item.root)
        }
    }

    private fun pickPdfForReading() {
        // 放宽 MIME：部分来源的 PDF 会被报成 octet-stream
        pickForReading.launch(arrayOf("application/pdf", "application/octet-stream", "*/*"))
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}