// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StripGeometryTest {
    private val button = StripGeometry.BUTTON
    private val microphone = StripGeometry.MICROPHONE

    @Test
    fun theMicrophoneIsAtTheEndOfTheStrip() {
        val strip = StripGeometry(1080f, 120f, rtl = false, microphone = true, cells = 3)
        assertEquals(0f, strip.left(button))
        assertEquals(960f, strip.left(microphone))
        assertEquals(1080f, strip.right(microphone))
        assertEquals(120f, strip.left(1))
        assertEquals(960f, strip.right(3))
        assertEquals(listOf(button, 1, 2, 3, microphone), listOf(5f, 130f, 540f, 950f, 1000f).map(strip::itemAt))
    }

    @Test
    fun aRightToLeftStripIsTheOtherWayRound() {
        val strip = StripGeometry(1080f, 120f, rtl = true, microphone = true, cells = 3)
        assertEquals(960f, strip.left(button))
        assertEquals(0f, strip.left(microphone))
        assertEquals(listOf(microphone, 1, 2, 3, button), listOf(5f, 130f, 540f, 950f, 1000f).map(strip::itemAt))
    }

    @Test
    fun withoutAMicrophoneTheWordsHaveItsPlace() {
        val left = StripGeometry(1080f, 120f, rtl = false, microphone = false, cells = 3)
        assertEquals(1080f, left.right(3))
        assertEquals(3, left.itemAt(1079f))
        val right = StripGeometry(1080f, 120f, rtl = true, microphone = false, cells = 3)
        assertEquals(0f, right.left(1))
        assertEquals(1, right.itemAt(0f))
        assertEquals(button, right.itemAt(1000f))
    }

    @Test
    fun everyPlaceBelongsToTheItemDrawnThere() {
        for (rtl in listOf(false, true)) for (mic in listOf(false, true)) for (cells in listOf(3, 5)) {
            val strip = StripGeometry(1079f, 121f, rtl, mic, cells)
            for (x in 0 until 1079) {
                val item = strip.itemAt(x + 0.5f)
                assertTrue("$x rtl=$rtl mic=$mic", x + 0.5f >= strip.left(item) - 0.01f && x + 0.5f <= strip.right(item) + 0.01f)
            }
            // A finger that slid off the strip is still on its first or last item.
            assertTrue(strip.itemAt(-20f) in listOf(button, microphone, 1))
            assertTrue(strip.itemAt(1200f) in listOf(button, microphone, cells))
        }
    }
}
