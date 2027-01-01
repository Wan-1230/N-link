package com.nikonlink.app.camera.gallery.export

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import com.nikonlink.app.camera.gallery.PreviewShareExporter.ExportOptions
import com.nikonlink.app.camera.gallery.export.ExportFrame.ExifSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BrandLogosTest {
    private val resources get() = RuntimeEnvironment.getApplication().resources
    private val empty = ExifSummary(null, null, null, null, null, null)

    @Test
    fun automaticSelectionUsesEachFileAndRespectsManualOverrides() {
        val nikon = empty.copy(make = "  NIKON CORPORATION ", camera = "Z 8")
        val canon = empty.copy(camera = "Canon EOS R5")
        val sony = empty.copy(camera = "ILCE-7M4")
        val batch = listOf(nikon, canon, sony, empty)
        assertEquals(
            listOf("nikon_yellow", "canon_red", "sony_black", null),
            batch.map { BrandLogos.resolve(BrandLogos.AUTO, it, dark = false)?.id }
        )
        assertEquals("sony_white", BrandLogos.resolve(BrandLogos.AUTO, sony, dark = true)?.id)
        assertEquals("sony_black", BrandLogos.resolve("sony_black", nikon, dark = true)?.id)
        assertNull(BrandLogos.resolve(BrandLogos.AUTO, empty.copy(lens = "Sony 24-70"), dark = true))
        assertNull(BrandLogos.resolve("", nikon, dark = false))
        assertEquals("", BrandLogos.validId("retired-logo"))
        assertFalse(ExportOptions(brandLogoId = BrandLogos.AUTO).isPlain)
    }

    @Test
    fun everySelectableResourceCompositesPixelsAndKeepsTheOriginalIntact() {
        assertEquals(BrandLogos.all.size, BrandLogos.all.distinctBy { it.id }.size)
        assertEquals(BrandLogos.all.size, BrandLogos.all.distinctBy { it.drawable }.size)
        val original = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        original.eraseColor(Color.MAGENTA)
        assertSame(original, TemplateRenderer.compose(original, resources, ExportOptions(brandLogoId = BrandLogos.AUTO), empty))
        for (logo in BrandLogos.all) {
            val result = TemplateRenderer.compose(original, resources, ExportOptions(brandLogoId = logo.id), empty)
            assertNotSame(logo.label, original, result)
            assertEquals(original.width, result.width)
            assertEquals(original.height, result.height)
            assertFalse(logo.label, original.sameAs(result))
            assertEquals(Color.MAGENTA, result.getPixel(0, 0))
            result.recycle()
        }
        assertEquals(Color.MAGENTA, original.getPixel(320, 441))
        original.recycle()
    }

    @Test
    fun brandedFootersReserveTheirOwnSpaceAndDoNotCoverThePhoto() {
        val source = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLUE)
        val exif = empty.copy(make = "Nikon", camera = "NIKON Z 8", lens = "NIKKOR Z 24-70mm f/2.8 S", iso = "400")
        val frames = listOf(
            ExportOptions(style = ExportStyle.WHITE_BORDER), ExportOptions(style = ExportStyle.PARAM_BAR)
        ) + ExportTemplates.ALL.filter {
            it.captionBand > 0f && it.renderMode != FrameTemplate.RenderMode.MOVIE_SUBTITLE
        }.map { ExportOptions(template = it, customLine = "测试署名") }
        for (frame in frames) {
            val plain = TemplateRenderer.compose(source, resources, frame, exif)
            val branded = TemplateRenderer.compose(source, resources, frame.copy(brandLogoId = BrandLogos.AUTO), exif)
            val bandTop = frame.template?.let { TemplateLayoutMath.geometry(it, source.width, source.height).bandTop }
                ?: (source.height + FrameLayoutMath.spec(frame.style, source.width, source.height).top)
            assertEquals(plain.width, branded.width)
            assertEquals(plain.height, branded.height)
            val pixels = IntArray(branded.width * branded.height)
            branded.getPixels(pixels, 0, branded.width, 0, 0, branded.width, branded.height)
            val yellow = pixels.indices.filter { i ->
                Color.red(pixels[i]) > 210 && Color.green(pixels[i]) > 170 && Color.blue(pixels[i]) < 100
            }
            assertTrue(frame.template?.id ?: frame.style.name, yellow.isNotEmpty())
            assertTrue(yellow.all { it / branded.width >= bandTop })
            plain.recycle()
            branded.recycle()
        }
        source.recycle()
    }
}
