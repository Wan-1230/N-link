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

        // Filter BEFORE RAW+JPEG pairing keeps JPG visible when AlbumFormatScope.JPG is selected
        val pairList = listOf(rawPhoto, jpgPhoto)
        val jpgOnly = pairList.filter { matchesOrthogonalAlbumFilter(it, AlbumMediaScope.ALL, AlbumFormatScope.JPG) }
        val pairedAfterFilter = com.nikonlink.app.camera.gallery.RawJpegPairing.applyMerge(
            jpgOnly,
            com.nikonlink.app.camera.gallery.RawJpegPairing.plan(jpgOnly),
        )
        assertEquals(1, pairedAfterFilter.size)
        assertEquals(jpgPhoto.handle, pairedAfterFilter.first().handle)
    }

    @Test
    fun `batch share summary detects original and GPS across all photos regardless of selection order`() {
        val photoA = ShareDraft.ShareItem(
            fileName = "DSC_2001.JPG",
            size = 4_000_000L,
            format = CameraFileFormat.JPEG,
            localUri = "content://a",
        )
        val photoB = ShareDraft.ShareItem(
            fileName = "DSC_2002.JPG",
            size = 4_500_000L,
            format = CameraFileFormat.JPEG,
            localUri = "content://b",
        )
        val editsByKey = mapOf(
            photoEditKey(photoA) to PublishEdits(quality = PublishQuality.STANDARD, keepGps = false),
            photoEditKey(photoB) to PublishEdits(quality = PublishQuality.STANDARD, keepGps = true),
        )
        val summaryAB = summarizeBatchShare(listOf(photoA, photoB)) { editsByKey.getValue(photoEditKey(it)) }
        val summaryBA = summarizeBatchShare(listOf(photoB, photoA)) { editsByKey.getValue(photoEditKey(it)) }
        assertEquals(0, summaryAB.originalCount)
        assertEquals(1, summaryAB.keepGpsEditedCount)
        assertTrue(summaryAB.keepGpsAny)
        assertEquals(summaryAB, summaryBA)

        val editsWithOriginal = mapOf(
            photoEditKey(photoA) to PublishEdits(quality = PublishQuality.STANDARD, keepGps = false),
            photoEditKey(photoB) to PublishEdits(quality = PublishQuality.ORIGINAL, keepGps = false),
        )
        val origSummary = summarizeBatchShare(listOf(photoA, photoB)) { editsWithOriginal.getValue(photoEditKey(it)) }
        assertEquals(1, origSummary.originalCount)
        assertEquals(0, origSummary.keepGpsEditedCount)
        assertTrue(origSummary.keepGpsAny)
    }

    @Test
    fun `camera history refuses handle-reused different photo and preserves offline local recipe continuity`() {
        val historyFile = tempFolder.newFile("camera_identity.json")
        val lutStore = LutStore(tempFolder.newFolder("luts_cam"))
        val camA = com.nikonlink.app.camera.gallery.CameraFile(
            handle = 42,
            fileName = "DSC_0100.JPG",
            size = 6_000_000L,
            format = CameraFileFormat.JPEG,
            formatCode = 0x3801,
            storageId = 0x00010001,
            captureTimeMillis = 1_700_000_000_000L,
        )
        val swappedCardCamB = com.nikonlink.app.camera.gallery.CameraFile(
            handle = 42, // same handle after card swap
            fileName = "DSC_0999.JPG",
            size = 7_500_000L,
            format = CameraFileFormat.JPEG,
            formatCode = 0x3801,
            storageId = 0x00020001,
            captureTimeMillis = 1_700_000_123_000L,
        )
        val itemA = ShareDraft.ShareItem(
            fileName = camA.fileName,
            size = camA.size,
            format = camA.format,
            cameraFile = camA,
            localUri = "content://downloads/dsc_0100",
        )
        val editsA = PublishEdits(
            options = PublishEdits().options.copy(grain = 45),
            mark = com.nikonlink.app.camera.gallery.export.WatermarkSpec(
                text = "NIKON Z",
                color = 0xFF000000.toInt(),
                shadow = false,
                rotationDeg = -22f,
                sizeRatio = 0.018f,
                opacity = 0.65f,
            ),
        )
        val store = ColorEditHistoryStore(historyFile)
        store.recordEdit(itemA, editsA, editStepCount = 2, nowMs = 5_000L)

        // Swapped card with same handle must NOT bind to camB (falls back to verified localUri, never camB)
        val entry = store.history().single()
        val restoredWithSwappedCard = entry.toShareItem(listOf(swappedCardCamB))
        assertNotNull(restoredWithSwappedCard)
        assertNull(restoredWithSwappedCard!!.cameraFile)
        assertEquals("DSC_0100.JPG", restoredWithSwappedCard.fileName)

        // Offline local item still resolves original camera recipe AND preserves full watermark attributes
        val offlineRecipe = store.recipeFor(restoredWithSwappedCard)?.toPublishEdits(lutStore, emptyList())
        assertNotNull(offlineRecipe)
        assertEquals(45, offlineRecipe!!.options.grain)
        assertEquals(0xFF000000.toInt(), offlineRecipe.mark.color)
        assertFalse(offlineRecipe.mark.shadow)
        assertEquals(-22f, offlineRecipe.mark.rotationDeg, 0.001f)
        assertEquals(0.018f, offlineRecipe.mark.sizeRatio, 0.0005f)
    }

    @Test
    fun `history store tolerates null JSON fields and recovers cleanly`() {
        val file = tempFolder.newFile("null_fields.json")
        file.writeText("""{"schemaVersion":2,"lastActiveKey":null,"recentPhotos":null,"recipes":null}""")
        val store = ColorEditHistoryStore(file)
        assertTrue(store.history().isEmpty())
        assertNull(store.lastActiveKey())
    }
}
