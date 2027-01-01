package com.nikonlink.app.camera.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.shared.data.TransferHistoryDao
import com.nikonlink.app.shared.data.TransferRecord
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import timber.log.Timber

private const val QUERY_CHUNK = 400

@Singleton
class TransferRepository @Inject constructor(
    private val transferHistoryDao: TransferHistoryDao,
    @ApplicationContext private val context: Context
) {
    /** 含升级前无法确认来源的历史。相册及分享只使用已核验的副本。 */
    fun getHistory(): Flow<List<TransferRecord>> = transferHistoryDao.getAll()

    fun observeLocalCopies(): Flow<Map<String, TransferRecord>> =
        getHistory().map { rows -> verifiedCopies(rows) }.flowOn(Dispatchers.IO)

    suspend fun localCopies(files: List<CameraFile>): Map<String, TransferRecord> {
        val keys = files.mapNotNull { it.historyKey }.distinct()
        val rows = keys.chunked(QUERY_CHUNK).flatMap { transferHistoryDao.findCompleted(it) }
        return withContext(Dispatchers.IO) { verifiedCopies(rows) }
    }

    suspend fun recordTransfer(file: CameraFile, localPath: String, localSize: Long) {
        transferHistoryDao.insert(
            TransferRecord(
                fileHandle = file.handle,
                fileName = file.fileName,
                fileSize = file.size,
                localPath = localPath,
                photoKey = file.historyKey,
                localSize = localSize
            )
        )
    }

    suspend fun getCompletedRecords(): List<TransferRecord> = transferHistoryDao.getCompletedRecords()

    suspend fun removeTransferRecords(recordIds: List<Long>) {
        recordIds.distinct().chunked(QUERY_CHUNK).forEach { transferHistoryDao.deleteByIds(it) }
    }

    /** 按实际 URI 核对文件，兼容重名自动改名、压缩和 Download 目录。权限不足时保留历史。 */
    private fun verifiedCopies(rows: List<TransferRecord>): Map<String, TransferRecord> {
        val valid = mutableMapOf<String, TransferRecord>()
        val media = mutableMapOf<Uri, MutableMap<Long, TransferRecord>>()
        for (row in rows) {
            val key = row.photoKey ?: continue
            if (row.status != "completed" || (row.localSize ?: 0L) <= 0) continue
            val uri = Uri.parse(row.localPath)
            if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
                val id = uri.lastPathSegment?.toLongOrNull() ?: continue
                media.getOrPut(ContentUris.removeId(uri)) { mutableMapOf() }[id] = row
            } else if (uri.scheme == "file" || row.localPath.startsWith("/")) {
                val file = File(uri.path ?: continue)
                if (file.isFile && file.canRead() && file.length() == row.localSize) valid[key] = row
            }
        }
        for ((collection, records) in media) {
            for (chunk in records.keys.chunked(QUERY_CHUNK)) {
                val ids = chunk.map { it.toString() }.toTypedArray()
                val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE)
                val selection = "_id IN (${ids.joinToString { "?" }}) AND is_pending = 0"
                try {
                    val cursor = context.contentResolver.query(collection, columns, selection, ids, null)
                    if (cursor != null) {
                        cursor.use {
                            while (it.moveToNext()) {
                                val record = records[it.getLong(0)] ?: continue
                                if (it.getLong(1) == record.localSize) {
                                    valid[checkNotNull(record.photoKey)] = record
                                }
                            }
                        }
                    }
                } catch (e: RuntimeException) {
                    Timber.tag("TransferRepo").w(e, "Cannot verify local copies")
                }
            }
        }
        return valid
    }
}
