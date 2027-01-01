package com.nikonlink.app.studio

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomicArtifactWriterTest {
    @Test
    fun commitReplacesTargetAndRemovesPartial() {
        val dir = Files.createTempDirectory("n-link-atomic").toFile()
        val target = dir.resolve("image.jpg")
        val partial = AtomicArtifactWriter.partialFor(target)
        target.writeText("old")
        partial.writeText("new")

        AtomicArtifactWriter.commit(partial, target)

        assertEquals("new", target.readText())
        assertFalse(partial.exists())
        dir.deleteRecursively()
    }

    @Test
    fun partialPathStaysSeparateFromTarget() {
        val dir = Files.createTempDirectory("n-link-atomic").toFile()
        val target = dir.resolve("image.jpg")
        val partial = AtomicArtifactWriter.partialFor(target)

        assertTrue(partial.name.endsWith(".partial"))
        assertFalse(partial == target)
        dir.deleteRecursively()
    }
}
