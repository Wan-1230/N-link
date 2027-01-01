package com.nikonlink.app.shared.data

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import timber.log.Timber

/**
 * 传输记录实体
 * PRD 2.1: 传输历史 - 记录已传输文件，避免重复下载
 *
 * 句柄只在当前会话定位对象。旧记录没有照片指纹，保留历史但不参与自动匹配。
 */
@Entity(
    tableName = "transfer_history",
    indices = [Index(value = ["photo_key"], unique = true)]
)
data class TransferRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "file_handle") val fileHandle: Int,
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "file_size") val fileSize: Long,
    @ColumnInfo(name = "local_path") val localPath: String,
    @ColumnInfo(name = "transfer_time") val transferTime: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "status") val status: String = "completed",
    @ColumnInfo(name = "photo_key") val photoKey: String? = null,
    /** 实际写入手机的字节数，压缩 JPEG 可能小于相机上的 file_size。 */
    @ColumnInfo(name = "local_size") val localSize: Long? = null
)

/**
 * 配对设备实体
 * PRD 1.5: 一次配对，永久连接
 */
@Entity(tableName = "paired_devices")
data class PairedDevice(
    @PrimaryKey val address: String,
    @ColumnInfo(name = "device_name") val deviceName: String,
    @ColumnInfo(name = "camera_model") val cameraModel: String,
    @ColumnInfo(name = "last_connected") val lastConnected: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "auto_connect") val autoConnect: Boolean = true
)

@Dao
interface TransferHistoryDao {
    @Query("SELECT * FROM transfer_history ORDER BY transfer_time DESC")
    fun getAll(): Flow<List<TransferRecord>>

    @Query("SELECT * FROM transfer_history WHERE status = 'completed' AND photo_key IN (:keys)")
    suspend fun findCompleted(keys: List<String>): List<TransferRecord>

    /**
     * 一次性取出全部已完成记录（含 local_path / file_name / file_size）。
     * v1.3.0「本地文件被删除 → 状态自动恢复为未下载」的自愈校验用它：
     * 拿本地路径/文件名去比对 MediaStore，失效的连同记录一起清掉。
     */
    @Query("SELECT * FROM transfer_history WHERE status = 'completed'")
    suspend fun getCompletedRecords(): List<TransferRecord>

    @Query("DELETE FROM transfer_history WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    // 再次下载同一张照片时替换失效路径。新 id 避免旧对账结果误删新的副本。
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: TransferRecord)
}

/**
 * 相册照片标记实体（PRD v0.2.0 主题 F / F1）
 *
 * 「已标记」分区的持久化数据：外拍现场把要收的片子标出来，最后在标记栏一键全选批量下载。
 *
 * 指纹键设计：唯一索引为 (storage_id, object_handle, file_name, file_size, capture_time) 五列。
 * 相机重插卡后 object_handle 会被复用，仅凭 handle 定位会「张冠李戴」——
 * 文件名 + 大小 + 拍摄时间共同构成内容指纹，键不匹配的旧标记在校验时被清理而不是误标到新文件。
 */
@Entity(
    tableName = "photo_marks",
    indices = [Index(
        value = ["storage_id", "object_handle", "file_name", "file_size", "capture_time"],
        unique = true
    )]
)
data class PhotoMarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "storage_id") val storageId: Int,
    @ColumnInfo(name = "object_handle") val objectHandle: Int,
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "file_size") val fileSize: Long,
    /** 拍摄时间（epoch millis，取 ObjectInfo 的 DateCreated，缺失为 0）；参与指纹校验 */
    @ColumnInfo(name = "capture_time") val captureTime: Long = 0,
    @ColumnInfo(name = "marked_at") val markedAt: Long = System.currentTimeMillis()
)

@Dao
interface PhotoMarkDao {
    /** 「已标记」栏数据源：按标记时间倒序，最新标的排最前 */
    @Query("SELECT * FROM photo_marks ORDER BY marked_at DESC")
    fun observeAll(): Flow<List<PhotoMarkEntity>>

    @Query("SELECT * FROM photo_marks ORDER BY marked_at DESC")
    suspend fun getAll(): List<PhotoMarkEntity>

    // 指纹唯一索引生效后，重复标记同一步文件静默忽略
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(marks: List<PhotoMarkEntity>)

    @Delete
    suspend fun delete(marks: List<PhotoMarkEntity>)

    @Query("DELETE FROM photo_marks")
    suspend fun clearAll()
}

@Dao
interface PairedDeviceDao {
    @Query("SELECT * FROM paired_devices ORDER BY last_connected DESC")
    fun getAll(): Flow<List<PairedDevice>>

    @Query("SELECT * FROM paired_devices WHERE auto_connect = 1 ORDER BY last_connected DESC LIMIT 1")
    suspend fun getLastAutoConnect(): PairedDevice?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(device: PairedDevice)

    @Query("UPDATE paired_devices SET last_connected = :time WHERE address = :address")
    suspend fun updateLastConnected(address: String, time: Long)

    @Delete
    suspend fun delete(device: PairedDevice)
}

/**
 * N-Link 数据库
 * PRD 4.2: Room + MediaStore（传输记录 + 照片归档）
 */
@Database(
    entities = [TransferRecord::class, PairedDevice::class, PhotoMarkEntity::class],
    version = 4,
    exportSchema = false
)
abstract class NLinkDatabase : RoomDatabase() {
    abstract fun transferHistoryDao(): TransferHistoryDao
    abstract fun pairedDeviceDao(): PairedDeviceDao
    abstract fun photoMarkDao(): PhotoMarkDao

    companion object {
        private const val TAG = "NLinkDb"

        /**
         * v1 → v2：保留旧 transfer_history 行。句柄会在换卡后复用，
         * 最终 v4 的 photo_key 索引只用于新格式记录的去重。
         *
         * 集成接线（AppModule.provideDatabase，本分支不修改该文件）：
         *   Room.databaseBuilder(context, NLinkDatabase::class.java, "n-link.db")
         *       .addMigrations(NLinkDatabase.MIGRATION_1_2)      // ← 必须加这一行
         *       .build()
         */
        @JvmField
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                Timber.tag(TAG).i("Migration 1->2 done: legacy transfer rows preserved")
            }
        }
        /**
         * v2 → v3：新增 photo_marks 表（F1 相册标记分区）。
         *
         * 纯新增表，无存量数据迁移；唯一索引名遵循 Room 约定（index_表名_列名，多列下划线连接）。
         * 建表失败即抛异常走 Room 的破坏性兜底路径之外——标记数据可重建，
         * 但 schema 必须与 version 3 一致，因此这里任一步失败都要向上抛，
         * 由调用方（AppModule）决定兜底策略。
         */
        @JvmField
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `photo_marks` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`storage_id` INTEGER NOT NULL, " +
                        "`object_handle` INTEGER NOT NULL, " +
                        "`file_name` TEXT NOT NULL, " +
                        "`file_size` INTEGER NOT NULL, " +
                        "`capture_time` INTEGER NOT NULL, " +
                        "`marked_at` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "`index_photo_marks_storage_id_object_handle_file_name_file_size_capture_time` " +
                        "ON `photo_marks` (" +
                        "`storage_id`, `object_handle`, `file_name`, `file_size`, `capture_time`)"
                )
                Timber.tag(TAG).i("Migration 2->3 done: photo_marks created")
            }
        }

        /** SQLite 唯一索引允许多个 NULL。旧记录无法反推卡槽与拍摄时间，原样保留。 */
        @JvmField
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfer_history ADD COLUMN photo_key TEXT")
                db.execSQL("ALTER TABLE transfer_history ADD COLUMN local_size INTEGER")
                db.execSQL("DROP INDEX IF EXISTS index_transfer_history_file_handle")
                db.execSQL("CREATE UNIQUE INDEX index_transfer_history_photo_key ON transfer_history(photo_key)")
            }
        }
    }
}
