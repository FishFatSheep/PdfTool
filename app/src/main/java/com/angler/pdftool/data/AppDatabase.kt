package com.angler.pdftool.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/** 导出记录（用于最近导出、统计） */
@Entity(tableName = "export_record")
data class ExportRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val feature: String,
    val outputUri: String,
    val outputName: String,
    val pageCount: Int,
    val fileSize: Long,
    val exportedAt: Long,
)

/** 批量作业记录 */
@Entity(tableName = "batch_record")
data class BatchRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val operation: String,
    val total: Int,
    val success: Int,
    val failed: Int,
    val skipped: Int,
    val startedAt: Long,
    val finishedAt: Long,
)

@Dao
interface ExportDao {
    @Insert
    suspend fun insert(record: ExportRecord): Long

    @Query("SELECT * FROM export_record ORDER BY exportedAt DESC LIMIT :limit")
    suspend fun recent(limit: Int = 20): List<ExportRecord>

    @Query("DELETE FROM export_record")
    suspend fun clearAll()
}

@Dao
interface BatchDao {
    @Insert
    suspend fun insert(record: BatchRecord): Long

    @Query("SELECT * FROM batch_record ORDER BY finishedAt DESC LIMIT :limit")
    suspend fun recent(limit: Int = 20): List<BatchRecord>
}

@Database(
    entities = [ExportRecord::class, BatchRecord::class],
    version = 1,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun exportDao(): ExportDao
    abstract fun batchDao(): BatchDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "pdftool.db",
                ).build().also { INSTANCE = it }
            }
    }
}