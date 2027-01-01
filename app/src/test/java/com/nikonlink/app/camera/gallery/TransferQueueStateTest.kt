package com.nikonlink.app.camera.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TransferQueueStateTest {
    private val state = TransferQueueState()
    private val tempDir = File("n-link_transfer")
    private val success = TransferResult.Success("saved")

    private fun photo(handle: Int) = CameraFile(handle, "$handle.JPG", 100L, 0x3801, 1)

    private fun enqueue(vararg handles: Int) =
        state.enqueue(state.beginEnqueue(), handles.map(::photo), emptySet())

    private fun start(handle: Int): TransferTask {
        val task = checkNotNull(state.startNext(tempDir))
        assertEquals(handle, task.file.handle)
        return task
    }

    @Test
    fun defaultsRunSeriallyAndSnapshotsKeepPreviousStatuses() {
        assertFalse(state.deferTransferStart.value)
        assertFalse(state.pauseAfterCurrent.value)
        state.setPauseAfterCurrent(true)
        assertFalse(state.pauseAfterCurrent.value)
        assertEquals(2, enqueue(1, 1, 2))
        val queued = state.queue.value
        val first = start(1)
        val downloading = state.queue.value
        assertNull(state.startNext(tempDir))
        assertEquals(0, enqueue(1, 2))
        state.finish(first, success)
        assertEquals(TransferTaskStatus.PENDING, queued.first().status)
        assertEquals(TransferTaskStatus.DOWNLOADING, downloading.first().status)
        assertEquals(TransferTaskStatus.COMPLETED, state.queue.value.first().status)
        state.finish(start(2), success)
        assertEquals(TransferState.Idle, state.transferState.value)
    }

    @Test
    fun deferredBatchIncludesAdditionsUntilDrained() {
        state.setDeferTransferStart(true)
        enqueue(1, 2)
        assertEquals(TransferState.Paused, state.transferState.value)
        assertNull(state.startNext(tempDir))
        state.resume()
        val first = start(1)
        enqueue(3)
        state.finish(first, success)
        state.finish(start(2), success)
        state.finish(start(3), success)
        assertTrue(state.deferTransferStart.value)
        enqueue(4)
        assertNull(state.startNext(tempDir))
        state.setDeferTransferStart(false)
        assertNull(state.startNext(tempDir))
        state.resume()
        state.finish(start(4), success)
        enqueue(5)
        start(5)
    }

    @Test
    fun startAndAppendSurvivePendingHistoryChecks() {
        state.setDeferTransferStart(true)
        val initial = state.beginEnqueue()
        state.resume()
        state.enqueue(initial, listOf(photo(1)), emptySet())
        val current = start(1)
        val addition = state.beginEnqueue()
        state.finish(current, success)
        state.enqueue(addition, listOf(photo(2)), emptySet())
        state.finish(start(2), success)
        enqueue(3)
        assertNull(state.startNext(tempDir))
    }

    @Test
    fun pauseAfterCurrentWaitsForTerminalResultAndResetsOnce() {
        for (result in listOf(success, TransferResult.Failed("断链"), null)) {
            state.cancelAll()
            enqueue(1, 2)
            val first = start(1)
            state.setPauseAfterCurrent(true)
            enqueue(3)
            assertTrue(state.pauseAfterCurrent.value)
            assertFalse(state.isPaused)
            assertEquals(TransferTaskStatus.DOWNLOADING, state.queue.value.first().status)
            state.finish(first, result)
            assertFalse(state.pauseAfterCurrent.value)
            assertEquals(TransferState.Paused, state.transferState.value)
            assertNull(state.startNext(tempDir))
            state.resume()
            state.finish(start(2), success)
            start(3)
        }
    }

    @Test
    fun lastItemAndRevokedRequestsDoNotPauseFutureWork() {
        enqueue(1, 2, 3)
        val first = start(1)
        state.setPauseAfterCurrent(true)
        state.setPauseAfterCurrent(false)
        state.finish(first, success)
        val second = start(2)
        state.setPauseAfterCurrent(true)
        state.resume()
        assertFalse(state.pauseAfterCurrent.value)
        state.finish(second, success)
        val last = start(3)
        state.setPauseAfterCurrent(true)
        state.finish(last, success)
        assertFalse(state.pauseAfterCurrent.value)
        assertEquals(TransferState.Idle, state.transferState.value)
        enqueue(4)
        start(4)
    }

    @Test
    fun immediatePauseKeepsCheckpointEvenWhenResumeRacesCancellation() {
        enqueue(1, 2)
        val first = start(1)
        val checkpoint = checkNotNull(first.tempFile)
        state.setPauseAfterCurrent(true)
        state.pause()
        assertFalse(state.pauseAfterCurrent.value)
        assertEquals(TransferState.Paused, state.transferState.value)
        state.resume()
        assertNull(state.startNext(tempDir))
        state.finish(first, TransferResult.Cancelled)
        assertEquals(TransferTaskStatus.PENDING, state.queue.value.first().status)
        assertSame(first, start(1))
        assertEquals(checkpoint, first.tempFile)
        state.pause()
        state.finish(first, TransferResult.Cancelled)
        assertNull(state.startNext(tempDir))
        state.resume()
        state.finish(start(1), success)
        start(2)
    }

    @Test
    fun cancelAllRejectsLateHistoryAndStaleCompletionEvenForSameHandle() {
        enqueue(1, 2)
        val old = start(1)
        val stale = state.beginEnqueue()
        state.setPauseAfterCurrent(true)
        state.cancelAll()
        assertFalse(state.pauseAfterCurrent.value)
        assertTrue(state.queue.value.isEmpty())
        assertEquals(TransferState.Idle, state.transferState.value)
        enqueue(1)
        val active = start(1)
        state.setPauseAfterCurrent(true)
        assertNull(state.enqueue(stale, listOf(photo(3)), emptySet()))
        state.finish(old, TransferResult.Cancelled)
        assertSame(active, state.current)
        assertTrue(state.pauseAfterCurrent.value)
        assertEquals(1, state.queue.value.size)
    }

    @Test
    fun retryRespectsPauseAndRestoresOnlyFailedItems() {
        enqueue(1, 2)
        val first = start(1)
        state.setPauseAfterCurrent(true)
        state.finish(first, TransferResult.Failed("中断"))
        val failed = state.queue.value.first()
        assertEquals(1, state.retryFailed())
        assertEquals(0, state.retryFailed())
        assertEquals("中断", failed.failReason)
        assertNull(state.queue.value.first().failReason)
        assertNull(state.startNext(tempDir))
        state.resume()
        state.finish(start(1), TransferResult.Failed("中断"))
        assertEquals(1, enqueue(1, 1, 2))
        state.finish(start(2), success)
        assertNull(start(1).failReason)
    }

    @Test
    fun pauseAfterCurrentCoversAdditionsStillCheckingHistory() {
        enqueue(1)
        val first = start(1)
        val request = state.beginEnqueue()
        state.setPauseAfterCurrent(true)
        state.finish(first, success)
        assertFalse(state.pauseAfterCurrent.value)
        state.enqueue(request, listOf(photo(2)), emptySet())
        assertEquals(TransferState.Paused, state.transferState.value)
        assertNull(state.startNext(tempDir))
        state.resume()
        start(2)
    }

    @Test
    fun deferredModeDoesNotInterruptRunningBatchOrExplicitRetry() {
        enqueue(1)
        val first = start(1)
        state.setDeferTransferStart(true)
        enqueue(2)
        state.finish(first, success)
        state.finish(start(2), TransferResult.Failed("断链"))
        assertEquals(1, state.retryFailed())
        state.finish(start(2), success)
        enqueue(3)
        assertNull(state.startNext(tempDir))
    }

    @Test
    fun filteredBatchPublishesRemovalOfPreviousCompletions() {
        enqueue(1)
        state.finish(start(1), success)
        assertEquals(0, state.enqueue(state.beginEnqueue(), listOf(photo(1)), setOf(photo(1).transferKey)))
        assertTrue(state.queue.value.isEmpty())
    }

    @Test
    fun removingLastWaitingItemClearsPauseAndKeepsDeferredMode() {
        state.setDeferTransferStart(true)
        enqueue(1, 2)
        state.resume()
        val first = start(1)
        assertNull(state.remove(1))
        state.setPauseAfterCurrent(true)
        state.finish(first, success)
        assertEquals(1, state.clearFinished().size)
        assertEquals(2, state.remove(2)?.file?.handle)
        assertEquals(TransferState.Idle, state.transferState.value)
        assertFalse(state.isPaused)
        enqueue(3)
        assertNull(state.startNext(tempDir))
    }

    @Test
    fun sameHandleDifferentPhotoIsNeverSkippedOrReusesCheckpoint() {
        val old = CameraFile(7, "OLD.JPG", 100L, 0x3801, 1, captureTimeMillis = 1_000L)
        val fresh = CameraFile(7, "NEW.JPG", 200L, 0x3801, 1, captureTimeMillis = 2_000L)
        assertEquals(2, state.enqueue(state.beginEnqueue(), listOf(old, fresh), emptySet()))
        val first = checkNotNull(state.startNext(tempDir))
        assertEquals(old.transferKey, first.file.transferKey)
        state.finish(first, success)
        val second = checkNotNull(state.startNext(tempDir))
        assertEquals(fresh.transferKey, second.file.transferKey)
        assertTrue(first.tempFile != second.tempFile)
    }

    @Test
    fun samePhotoWithNewHandleUpdatesPendingTaskIdentity() {
        val first = CameraFile(7, "A.JPG", 100L, 0x3801, 1, captureTimeMillis = 1_000L)
        val relisted = first.copy(handle = 9)
        state.enqueue(state.beginEnqueue(), listOf(first), emptySet())
        assertEquals(0, state.enqueue(state.beginEnqueue(), listOf(relisted), emptySet()))
        assertEquals(relisted.transferKey, state.queue.value.single().file.transferKey)
        assertEquals(9, state.queue.value.single().file.handle)
    }

    @Test
    fun downloadedHandleProjectionIsConservativeForSameHandleCollisions() {
        val saved = CameraFile(7, "A.JPG", 100L, 0x3801, 1, captureTimeMillis = 1_000L)
        val current = CameraFile(7, "B.JPG", 200L, 0x3801, 1, captureTimeMillis = 2_000L)
        assertTrue(listOf(saved).downloadedHandlesFor(setOf(saved.transferKey)).contains(7))
        assertFalse(listOf(saved, current).downloadedHandlesFor(setOf(saved.transferKey)).contains(7))
    }

    @Test
    fun restoredTasksKeepIdentityAndCheckpoint() {
        val restoredFile = photo(8).copy(fileName = "restored.NEF", size = 4096L, format = CameraFileFormat.RAW)
        tempDir.mkdirs()
        val checkpoint = File(tempDir, "restored-checkpoint.bin")
        checkpoint.writeBytes(ByteArray(128))
        val entry = TransferQueueStore.Entry(
            fileName = restoredFile.fileName,
            size = restoredFile.size,
            formatCode = restoredFile.formatCode,
            storageId = restoredFile.storageId,
            format = restoredFile.format,
            captureTimeMillis = restoredFile.captureTimeMillis,
            handle = restoredFile.handle,
            tempPath = checkpoint.absolutePath
        )

        state.restore(listOf(entry))

        val restored = state.queue.value.single()
        assertEquals(restoredFile.transferKey, restored.file.transferKey)
        assertEquals(TransferTaskStatus.PENDING, restored.status)
        assertEquals(checkpoint.absoluteFile, restored.tempFile?.absoluteFile)
        assertEquals(restored.file.transferKey, state.startNext(tempDir)?.file?.transferKey)
        checkpoint.delete()
    }
}
