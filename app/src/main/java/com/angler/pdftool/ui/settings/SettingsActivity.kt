package com.angler.pdftool.ui.settings

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.BuildConfig
import com.angler.pdftool.R
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemorySelfCheck
import com.angler.pdftool.core.settings.MemoryMode
import com.angler.pdftool.core.settings.ScratchLimit
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var fileAccess: FileAccess

    private val limitLabels = arrayOf("256 MB", "512 MB", "1 GB", "2 GB")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        fileAccess = FileAccess(this)

        setupMemoryMode()
        setupScratchLimit()
        setupClearCache()
        setupSelfCheck()
        setupAbout()
    }

    private fun setupMemoryMode() {
        val current = SettingsStore.memoryMode
        binding.rgMemoryMode.check(
            when (current) {
                MemoryMode.AUTO -> R.id.rbAuto
                MemoryMode.SPEED -> R.id.rbSpeed
                MemoryMode.LOW_MEMORY -> R.id.rbLow
            }
        )
        binding.rgMemoryMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbSpeed -> MemoryMode.SPEED
                R.id.rbLow -> MemoryMode.LOW_MEMORY
                else -> MemoryMode.AUTO
            }
            SettingsStore.memoryMode = mode
            if (mode == MemoryMode.SPEED) {
                Toast.makeText(
                    this,
                    "速度优先对大于 100 MB 的合并有崩溃风险",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun setupScratchLimit() {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, limitLabels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spScratchLimit.adapter = adapter

        val entries = ScratchLimit.entries
        binding.spScratchLimit.setSelection(entries.indexOf(SettingsStore.scratchLimit).coerceAtLeast(0))

        binding.spScratchLimit.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                SettingsStore.scratchLimit = entries[pos]
            }

            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
    }

    private fun setupClearCache() {
        binding.btnClearCache.setOnClickListener {
            fileAccess.clearAllCaches()
            // 检查点（未完成的续传）与覆盖备份也一并清掉
            com.angler.pdftool.core.checkpoint.CheckpointStore(fileAccess).clearAll()
            com.angler.pdftool.core.checkpoint.OverwriteJournal.clearAllBackups(this)
            refreshCacheUsage()
            Toast.makeText(this, "已清理（含检查点与备份）", Toast.LENGTH_SHORT).show()
        }
        refreshCacheUsage()
    }

    private fun setupSelfCheck() {
        // 文案从自检清单动态生成，避免图标写死（曾出现「写 4 项实际 5 项」）
        binding.btnSelfCheck.text = "运行内存自检（${MemorySelfCheck.checkCount} 项）"
        binding.tvSelfCheck.text = buildString {
            append("将检查：\n")
            MemorySelfCheck.itemNames.forEach { append(it).append('\n') }
        }

        binding.btnSelfCheck.setOnClickListener {
            binding.btnSelfCheck.isEnabled = false
            binding.tvSelfCheck.text = "自检运行中（会生成约 30MB 测试文件，需 10–60 秒）…"
            lifecycleScope.launch(Dispatchers.IO) {
                val results = runCatching { MemorySelfCheck.run(fileAccess) }
                withContext(Dispatchers.Main) {
                    binding.btnSelfCheck.isEnabled = true
                    results.fold(
                        onSuccess = { list ->
                            val okCount = list.count { it.ok }
                            binding.tvSelfCheck.text = buildString {
                                append("自检结果：").append(okCount).append("/").append(list.size).append(" 通过\n\n")
                                list.forEach { r ->
                                    append(if (r.ok) "✅ " else "❌ ").append(r.name).append("\n")
                                    append("    ").append(r.detail).append("\n\n")
                                }
                            }
                            // 同时写 logcat 便于命令行观察
                            list.forEach { android.util.Log.i("SelfCheck", "${if (it.ok) "PASS" else "FAIL"} | ${it.name} | ${it.detail}") }
                            refreshCacheUsage()
                        },
                        onFailure = { e ->
                            binding.tvSelfCheck.text = "自检异常：${e.message}"
                        }
                    )
                }
            }
        }
    }

    private fun refreshCacheUsage() {
        val used = fileAccess.cacheUsageBytes()
        val free = fileAccess.availableCacheBytes()
        binding.tvCacheUsage.text = buildString {
            append("缓存占用：").append(formatBytes(used))
            append("\n可用空间：").append(formatBytes(free))
        }
    }

    private fun setupAbout() {
        binding.tvAbout.text = getString(R.string.settings_about_text, BuildConfig.VERSION_NAME)
    }

    private fun formatBytes(b: Long): String = when {
        b >= 1L shl 30 -> String.format("%.1f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format("%.1f MB", b / 1048576.0)
        b >= 1L shl 10 -> String.format("%.1f KB", b / 1024.0)
        else -> "$b B"
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}