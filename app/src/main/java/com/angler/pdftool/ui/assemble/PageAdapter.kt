package com.angler.pdftool.ui.assemble

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.angler.pdftool.databinding.ItemPageBinding
import java.io.File

data class PageItem(
    val source: File,
    val sourceName: String,
    val pageIndex: Int,
    val label: String,
    val lengthBytes: Long,
)

/**
 * 页面网格适配器。
 *
 * 反馈 #6：取页模式下右上角显示「点击顺序」序号，
 * 让用户明确知道导出后的页面顺序。
 */
class PageAdapter(
    private val onToggle: (Int) -> Unit,
    private val thumbProvider: (File, Int) -> Bitmap?,
) : RecyclerView.Adapter<PageAdapter.VH>() {

    private val items = mutableListOf<PageItem>()
    private val selectedOrder = mutableListOf<Int>()   // 有序：点击顺序
    private var selectable = false
    private var showOrderBadge = false
    private val thumbCache = object : android.util.LruCache<String, Bitmap>(48) {}

    fun submit(
        newItems: List<PageItem>,
        newSelectedOrder: List<Int>,
        isSelectable: Boolean,
        showOrder: Boolean,
    ) {
        items.clear(); items.addAll(newItems)
        selectedOrder.clear(); selectedOrder.addAll(newSelectedOrder)
        selectable = isSelectable
        showOrderBadge = showOrder
        notifyDataSetChanged()
    }

    fun updateSelection(newSelectedOrder: List<Int>) {
        selectedOrder.clear(); selectedOrder.addAll(newSelectedOrder)
        notifyDataSetChanged()
    }


    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        b.tvBadge.text = "P${item.pageIndex + 1}"
        b.tvLabel.text = item.label

        val key = "${item.source.absolutePath}#${item.pageIndex}"
        val cached = thumbCache.get(key)
        if (cached != null) {
            b.ivThumb.setImageBitmap(cached)
        } else {
            b.ivThumb.setImageDrawable(null)
            val bmp = thumbProvider(item.source, item.pageIndex)
            if (bmp != null) {
                thumbCache.put(key, bmp)
                b.ivThumb.setImageBitmap(bmp)
            }
        }

        val order = selectedOrder.indexOf(position)
        val isSel = order >= 0
        b.vSelectedOverlay.visibility = if (isSel) View.VISIBLE else View.GONE

        // 右上角序号：仅取页模式显示，且只对已选中的页显示
        if (showOrderBadge && isSel) {
            b.tvOrder.visibility = View.VISIBLE
            b.tvOrder.text = (order + 1).toString()
        } else {
            b.tvOrder.visibility = View.GONE
        }

        b.root.setOnClickListener { if (selectable) onToggle(position) }
    }

    class VH(val binding: ItemPageBinding) : RecyclerView.ViewHolder(binding.root)
}