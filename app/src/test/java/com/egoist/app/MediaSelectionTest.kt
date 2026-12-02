package com.egoist.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaSelectionTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun missingAndEmptyFilesLeaveTheBundledSourceSelected() {
        val directory = temp.newFolder()
        val name = "track.media"
        val selection = MediaSelection(name, "Imported soundtrack")
        assertNull(availableMediaFile(directory, null))
        assertNull(availableMediaFile(directory, selection))
        val imported = File(directory, name)
        imported.createNewFile()
        assertNull(availableMediaFile(directory, selection))
        imported.writeText("media data")
        assertEquals(imported, availableMediaFile(directory, selection))
    }

    @Test
    fun selectionCannotEscapePrivateMediaDirectory() {
        val outside = temp.newFile("outside.media").apply { writeText("data") }
        assertNull(availableMediaFile(temp.newFolder(), MediaSelection("../${outside.name}", "Outside")))
    }
}
