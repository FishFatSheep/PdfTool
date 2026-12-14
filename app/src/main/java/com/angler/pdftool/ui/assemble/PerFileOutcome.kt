package com.angler.pdftool.ui.assemble

/** 单个文件的保存决策（保存三选项之一） */
enum class SaveAction { SAVE_AS, OVERWRITE, SKIP }

/** 逐文件保存的一条结果 */
data class PerFileOutcome(
    val sourceName: String,
    val action: SaveAction,
    val outputName: String? = null,
    val backup: java.io.File? = null,
    val error: String? = null,
)