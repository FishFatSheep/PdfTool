package com.angler.pdftool.ui.assemble

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.angler.pdftool.databinding.ItemDocBinding

/** 文件列表行数据 */
data class DocRow(
    val key: String,
    val name: String,
    val pages: Int,
    val sizeBytes: Long,
    val checked: Boolean,
)

/**
 * 阶段 1 的文件列表适配器（反馈 #5）。
 * 每行带复选框；勾选 = 参与本次处理。
 */
class DocAdapter(
    private val onToggle: (index: Int, checked: Boolean) -> Unit,
) : RecyclerView.Adapter<DocAdapter.VH>() {

    private val items = mutableListOf<DocRow>()

    fun submit(rows: List<DocRow>) {
        items.clear()
        items.addAll(rows)
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemDocBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = items[position]
        val b = holder.binding
        b.cbDoc.isChecked = row.checked
        b.tvDocName.text = row.name
        // 页数与体积合并显示在一行右侧，避免额外占一行高度
        b.tvDocPages.text = "${row.pages} 页 · ${fmtSize(row.sizeBytes)}"

        // 整行点击 = 切换勾选（复选框本身不接管点击）
        b.root.setOnClickListener {
            onToggle(position, !row.checked)
        }
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    class VH(val binding: ItemDocBinding) : RecyclerView.ViewHolder(binding.root)
}