package com.nikonlink.app.studio

import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter.ExportOptions
import com.nikonlink.app.camera.gallery.export.BrandLogos
import com.nikonlink.app.camera.gallery.export.ExportQueue
import com.nikonlink.app.camera.share.ShareDraft
import io.mockk.every
import io.mockk.mockk
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ExportJobStoreTest {
    @Test
    fun taskUpdatesKeepOtherTasksAndSurviveReload() {
        val context = mockk<android.content.Context>()
        val root = java.nio.file.Files.createTempDirectory("n-link-export-store").toFile()
        every { context.filesDir } returns root
        val store = ExportJobStore(context)
        val id = "test-export-job"
        store.remove(id)
        val items = listOf(
            ShareDraft.ShareItem("a.JPG", 10, CameraFileFormat.JPEG),
            ShareDraft.ShareItem("b.JPG", 20, CameraFileFormat.JPEG)
        )
        store.create(id, true, "DCIM", items, PublishEdits(options = ExportOptions(brandLogoId = BrandLogos.AUTO)))
        store.updateTask(id, 0, ExportQueue.State.DONE)
        store.updateTask(id, 1, ExportQueue.State.FAILED, "写入失败")

        val restored = store.read(id)
        assertNotNull(restored)
        assertEquals(ExportQueue.State.DONE, restored!!.tasks[0].state)
        assertEquals(ExportQueue.State.FAILED, restored.tasks[1].state)
        assertEquals("写入失败", restored.tasks[1].error)
        assertEquals(2, restored.items.size)
        assertEquals(BrandLogos.AUTO, restored.edits.options.brandLogoId)
        store.create(id, true, "DCIM", items, PublishEdits(options = ExportOptions(brandLogoId = "nikon_yellow")))
        assertEquals("nikon_yellow", ExportJobStore(context).read(id)?.edits?.options?.brandLogoId)
        val file = File(root, "export_jobs.json")
        val oldJobs = org.json.JSONArray(file.readText())
        oldJobs.getJSONObject(0).getJSONObject("edits").getJSONObject("options").remove("brandLogoId")
        file.writeText(oldJobs.toString())
        assertEquals("", ExportJobStore(context).read(id)?.edits?.options?.brandLogoId)
        store.remove(id)
        assertNull(store.read(id))
        root.deleteRecursively()
    }
}
