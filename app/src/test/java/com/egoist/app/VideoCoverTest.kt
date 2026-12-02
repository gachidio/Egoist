package com.egoist.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCoverTest {
    @Test
    fun squareEditFillsPortraitAndLandscape() {
        assertCover(1080, 2400, 1080, 1080, 1f, 2400f / 1080, 1f)
        assertCover(2400, 1080, 1080, 1080, 1f, 1f, 2400f / 1080)
    }

    @Test
    fun wideAndVerticalVideosCropTheCorrectAxis() {
        assertCover(1080, 2400, 1920, 1080, 1f, 2400f * 1920 / (1080 * 1080), 1f)
        assertCover(2400, 1080, 1080, 1920, 1f, 1f, 2400f * 1920 / (1080 * 1080))
    }

    @Test
    fun respectsNonSquarePixelsAndMedia3OrientedDimensions() {
        assertCover(1920, 1080, 720, 576, 64f / 45, 1f, 1f)
        assertCover(1080, 1920, 576, 720, 45f / 64, 1f, 1f)
    }

    @Test
    fun waitsUntilLayoutAndVideoSizeAreKnown() {
        assertNull(videoCover(0, 2400, 1080, 1080, 1f))
        assertNull(videoCover(1080, 2400, 0, 0, 1f))
        assertNull(videoCover(1080, 2400, 1080, 1080, Float.NaN))
    }

    private fun assertCover(
        width: Int, height: Int, videoWidth: Int, videoHeight: Int, pixelRatio: Float,
        expectedX: Float, expectedY: Float,
    ) {
        val cover = requireNotNull(videoCover(width, height, videoWidth, videoHeight, pixelRatio))
        assertEquals(expectedX, cover.x, 0.0001f)
        assertEquals(expectedY, cover.y, 0.0001f)
        assertTrue(cover.x >= 1f && cover.y >= 1f)
        assertEquals(videoWidth * pixelRatio / videoHeight, width * cover.x / (height * cover.y), 0.0001f)
    }
}
