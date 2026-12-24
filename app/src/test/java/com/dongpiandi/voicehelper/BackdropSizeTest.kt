package com.dongpiandi.voicehelper

import org.junit.Assert.assertEquals
import org.junit.Test

class BackdropSizeTest {
    @Test
    fun fullHdUsesQuarterOfThePixels() {
        assertEquals(BackdropSize(960, 540, 2f, 2f), BackdropSize.forScreen(1920, 1080))
    }

    @Test
    fun smallScreensAndMissingMetricsKeepValidBounds() {
        assertEquals(BackdropSize(640, 360, 1f, 1f), BackdropSize.forScreen(640, 360))
        assertEquals(BackdropSize(1, 1, 1f, 1f), BackdropSize.forScreen(0, -1))
    }

    @Test
    fun roundedPortraitDimensionsStillFillScreen() {
        val size = BackdropSize.forScreen(1081, 2341)
        assertEquals(960, size.height)
        assertEquals(1081f, size.width * size.scaleX, 0.001f)
        assertEquals(2341f, size.height * size.scaleY, 0.001f)
    }
}
