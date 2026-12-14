package com.angler.pdftool.core.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * 轻量设置存储（SharedPreferences 足够，不引入 DataStore）。
 */
object SettingsStore {

    private const val PREF_NAME = "pdftool_settings"
    private const val KEY_MEMORY_MODE = "memory_mode"
    private const val KEY_SCRATCH_LIMIT = "scratch_limit"
    private const val KEY_OUT_TREE_URI = "out_tree_uri"

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        if (!::prefs.isInitialized) {
            prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        }
    }

    var memoryMode: MemoryMode
        get() {
            val name = prefs.getString(KEY_MEMORY_MODE, MemoryMode.AUTO.name) ?: MemoryMode.AUTO.name
            return runCatching { MemoryMode.valueOf(name) }.getOrDefault(MemoryMode.AUTO)
        }
        set(value) = prefs.edit { putString(KEY_MEMORY_MODE, value.name) }

    var scratchLimit: ScratchLimit
        get() {
            val bytes = prefs.getLong(KEY_SCRATCH_LIMIT, ScratchLimit.MB512.bytes)
            return ScratchLimit.fromBytes(bytes)
        }
        set(value) = prefs.edit { putLong(KEY_SCRATCH_LIMIT, value.bytes) }

    /** 「每个文件分别存」上次用的输出目录 tree URI（记住后不用每次重选） */
    var lastOutTreeUri: String?
        get() = prefs.getString(KEY_OUT_TREE_URI, null)
        set(value) = prefs.edit {
            if (value == null) remove(KEY_OUT_TREE_URI) else putString(KEY_OUT_TREE_URI, value)
        }
}
