package com.nikonlink.app.studio

import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.share.ShareDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ColorEditHistoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `layer 1 undo timeline tracks per-photo edits and clears redo branch on new edit`() {
        val base = PublishEdits()
        val timeline = PhotoUndoTimeline(base)
        assertFalse(timeline.canUndo)
        assertFalse(timeline.canRedo)
        assertEquals(1, timeline.stepIndex)

        val step1 = base.copy(options = base.options.copy(grain = 25))
        assertTrue(timeline.push(step1))
        assertFalse(timeline.push(step1)) // identical state is deduplicated
        val step2 = step1.copy(options = step1.options.copy(style = ExportStyle.WHITE_BORDER))
        assertTrue(timeline.push(step2))
        assertEquals(3, timeline.stepIndex)
        assertEquals(3, timeline.stepCount)

        assertEquals(step1, timeline.undo())
        assertTrue(timeline.canUndo)
        assertTrue(timeline.canRedo)
        assertEquals(step2, timeline.redo())
        assertFalse(timeline.canRedo)

        assertEquals(step1, timeline.undo())
        val branched = step1.copy(crop = PublishCrop(aspect = CropMath.Aspect.R16_9, angle = 3))
        assertTrue(timeline.push(branched))
        assertFalse(timeline.canRedo)
        assertEquals(branched, timeline.current)
    }

    @Test
    fun `layer 2 history persists edited photos separately and resumes last active photo across reloads`() {
        val historyFile = tempFolder.newFile("color_edit_history.json")
        val lutStore = LutStore(tempFolder.newFolder("luts"))

        val photoA = ShareDraft.ShareItem(
            fileName = "DSC_1001.JPG",
            size = 4_200_000L,
            format = CameraFileFormat.JPEG,
            localUri = "content://media/external/images/media/1001",
        )
        val photoB = ShareDraft.ShareItem(
            fileName = "DSC_1002.JPG",
            size = 5_100_000L,
            format = CameraFileFormat.JPEG,
            localUri = "content://media/external/images/media/1002",
        )

        val editsA = PublishEdits(
            crop = PublishCrop(aspect = CropMath.Aspect.R3_2, turns = 1, angle = -2),
            options = PublishEdits().options.copy(
                filter = CuratedFilters.ALL.first(),
                filterStrength = 80,
                grain = 30,
            ),
        )
        val editsB = PublishEdits(
            options = PublishEdits().options.copy(
                style = ExportStyle.PARAM_BAR,
                grain = 12,
            ),
        )

        val store1 = ColorEditHistoryStore(historyFile)
        store1.recordEdit(photoA, editsA, editStepCount = 3, nowMs = 1_000L)
        store1.recordEdit(photoB, editsB, editStepCount = 2, nowMs = 2_000L)

        // Simulate app restart / tab reload from disk
        val store2 = ColorEditHistoryStore(historyFile)
        assertEquals(2, store2.history().size)
        assertEquals(photoEditKey(photoB), store2.lastActiveKey())
        assertEquals("DSC_1002.JPG", store2.lastActiveEntry()?.fileName)

        // Layer 1 recipes remain distinct per photo
        val restoredA = store2.recipeFor(photoEditKey(photoA))?.toPublishEdits(lutStore, emptyList())
        val restoredB = store2.recipeFor(photoEditKey(photoB))?.toPublishEdits(lutStore, emptyList())
        assertNotNull(restoredA)
        assertNotNull(restoredB)
        assertEquals(CropMath.Aspect.R3_2, restoredA!!.crop.aspect)
        assertEquals(-2, restoredA.crop.angle)
        assertEquals(30, restoredA.options.grain)
        assertEquals(ExportStyle.PARAM_BAR, restoredB!!.options.style)
        assertEquals(12, restoredB.options.grain)

        // Removing active photo promotes the previous edited photo
        store2.remove(photoEditKey(photoB))
        assertEquals(1, store2.history().size)
        assertEquals(photoEditKey(photoA), store2.lastActiveKey())
        assertNull(store2.recipeFor(photoEditKey(photoB)))
    }

    @Test
    fun `orthogonal album filter supports all media plus RAW-only photos without hiding videos`() {
        val rawPhoto = com.nikonlink.app.camera.gallery.CameraFile(
            handle = 1, fileName = "DSC_0001.NEF", size = 30_000_000L,
            format = CameraFileFormat.RAW, formatCode = 0x3000, storageId = 0x00010001,
        )
        val jpgPhoto = com.nikonlink.app.camera.gallery.CameraFile(
            handle = 2, fileName = "DSC_0001.JPG", size = 8_000_000L,
            format = CameraFileFormat.JPEG, formatCode = 0x3801, storageId = 0x00010001,
        )
        val video = com.nikonlink.app.camera.gallery.CameraFile(
            handle = 3, fileName = "DSC_0002.MOV", size = 120_000_000L,
            format = CameraFileFormat.VIDEO, formatCode = 0x300D, storageId = 0x00010001,
        )

        // ALL + RAW => keeps RAW photo AND video, filters out JPG
        assertTrue(matchesOrthogonalAlbumFilter(rawPhoto, AlbumMediaScope.ALL, AlbumFormatScope.RAW))
        assertFalse(matchesOrthogonalAlbumFilter(jpgPhoto, AlbumMediaScope.ALL, AlbumFormatScope.RAW))
        assertTrue(matchesOrthogonalAlbumFilter(video, AlbumMediaScope.ALL, AlbumFormatScope.RAW))

        // PHOTOS + JPG => keeps only JPG
        assertFalse(matchesOrthogonalAlbumFilter(rawPhoto, AlbumMediaScope.PHOTOS, AlbumFormatScope.JPG))
        assertTrue(matchesOrthogonalAlbumFilter(jpgPhoto, AlbumMediaScope.PHOTOS, AlbumFormatScope.JPG))
        assertFalse(matchesOrthogonalAlbumFilter(video, AlbumMediaScope.PHOTOS, AlbumFormatScope.JPG))

        // VIDEOS => keeps only video regardless of formatScope
        assertFalse(matchesOrthogonalAlbumFilter(rawPhoto, AlbumMediaScope.VIDEOS, AlbumFormatScope.RAW))
        assertTrue(matchesOrthogonalAlbumFilter(video, AlbumMediaScope.VIDEOS, AlbumFormatScope.RAW))
    }
}
