package io.github.submark.feature.integrations.share

import org.junit.Test
import org.junit.Assert.*
import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SharedImagesTest {
    @get:Rule val folder = TemporaryFolder(File("build"))

    @Test fun refusesPathsAndConsumesOnlyRegisteredTokenOnce() {
        val root = folder.root
        val outside = folder.newFile("outside.jpg")
        val dir = SharedImages.directory(root)
        assertFalse(SharedImages.allowed(root, outside))
        assertFalse(SharedImages.allowed(root, File(dir, "../outside.jpg")))
        assertNull(SharedImages.consume(root, outside.absolutePath))
        val image = File(dir, "test.jpg").apply { writeText("local image") }
        val token = SharedImages.register(root, image)
        assertFalse(image.exists())
        assertEquals("local image", SharedImages.consume(root, token)?.readText())
        assertNull(SharedImages.consume(root, token))
    }
}
