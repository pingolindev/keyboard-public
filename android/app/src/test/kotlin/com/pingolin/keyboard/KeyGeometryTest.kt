// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyGeometryTest {
    // Four keys on top, two centred below.
    private val keys = KeyGeometry.place(listOf(List(4) { 1f }, List(2) { 1f }), width = 400f, rowHeight = 50f)

    @Test
    fun theWidestRowFillsTheWidthAndShorterRowsAreCentred() {
        assertEquals(KeyRect(0f, 0f, 100f, 50f), keys[0])
        assertEquals(KeyRect(300f, 0f, 400f, 50f), keys[3])
        assertEquals(KeyRect(100f, 50f, 200f, 100f), keys[4])
        assertEquals(KeyRect(200f, 50f, 300f, 100f), keys[5])
    }

    @Test
    fun widerKeysTakeMoreUnits() {
        val row = KeyGeometry.place(listOf(listOf(1.5f, 1f, 1.5f)), width = 400f, rowHeight = 50f)
        assertEquals(listOf(0f, 150f, 250f), row.map { it.left })
        assertEquals(listOf(150f, 250f, 400f), row.map { it.right })
    }

    @Test
    fun aTouchInsideAKeyHitsThatKey() {
        assertEquals(1, KeyGeometry.nearest(keys, 150f, 25f))
        assertEquals(5, KeyGeometry.nearest(keys, 250f, 75f))
    }

    @Test
    fun aTouchInARowMarginHitsThatRowNotTheRowAbove() {
        assertEquals(4, KeyGeometry.nearest(keys, 10f, 75f))
        assertEquals(5, KeyGeometry.nearest(keys, 390f, 60f))
    }

    @Test
    fun nothingToPlaceMeansNoKeys() {
        assertTrue(KeyGeometry.place(emptyList(), 400f, 50f).isEmpty())
        assertTrue(KeyGeometry.place(listOf(listOf(1f)), 0f, 50f).isEmpty())
        assertEquals(-1, KeyGeometry.nearest(emptyList(), 1f, 1f))
    }

    @Test
    fun rowsAreLowerOnlyOnAScreenLowerThanWide() {
        // Upright: as set, however many rows.
        assertEquals(54f, KeyGeometry.rowHeight(54f, 4, screenWidth = 411f, screenHeight = 891f, above = 44f, least = 32f))
        assertEquals(54f, KeyGeometry.rowHeight(54f, 6, screenWidth = 360f, screenHeight = 640f, above = 44f, least = 32f))
        // On its side: rows and strip take half of the screen.
        val low = KeyGeometry.rowHeight(54f, 4, screenWidth = 891f, screenHeight = 411f, above = 44f, least = 32f)
        assertEquals((411f / 2 - 44f) / 4, low, 0.01f)
        // Never under the least, and never higher than usual.
        assertEquals(32f, KeyGeometry.rowHeight(54f, 6, screenWidth = 640f, screenHeight = 360f, above = 44f, least = 32f))
        assertEquals(54f, KeyGeometry.rowHeight(54f, 4, screenWidth = 1280f, screenHeight = 800f, above = 44f, least = 32f))
        assertEquals(20f, KeyGeometry.rowHeight(20f, 4, screenWidth = 640f, screenHeight = 100f, above = 44f, least = 32f))
    }

    @Test
    fun aPressedLettersBoxSitsAboveItsKeyInsideTheKeyboard() {
        val middle = KeyRect(100f, 100f, 140f, 150f)
        assertEquals(KeyRect(98f, 50f, 142f, 100f), KeyGeometry.popup(middle, height = 50f, width = 400f, room = 40f, minWidth = 44f))
        // At the edges it stays inside.
        assertEquals(0f, KeyGeometry.popup(KeyRect(0f, 100f, 30f, 150f), 50f, 400f, 40f, 44f).left)
        assertEquals(400f, KeyGeometry.popup(KeyRect(370f, 100f, 400f, 150f), 50f, 400f, 40f, 44f).right)
        // The top row: up into the room above the keys, and no further.
        val top = KeyGeometry.popup(KeyRect(100f, 0f, 140f, 50f), 50f, 400f, room = 40f, minWidth = 44f)
        assertEquals(-40f, top.top)
        assertEquals(10f, top.bottom)
        assertEquals(0f, KeyGeometry.popup(KeyRect(100f, 0f, 140f, 50f), 50f, 400f, room = 0f, minWidth = 44f).top)
    }

    @Test
    fun offersRunFromTheKeyTowardTheMiddle() {
        // A key on the left: the first offer over it, the others to its right.
        val left = KeyGeometry.offers(KeyRect(40f, 100f, 80f, 150f), count = 3, rowHeight = 50f, width = 400f, room = 44f)
        assertEquals(listOf(40f, 80f, 120f), left.map { it.left })
        assertEquals(listOf(50f, 100f), listOf(left[0].top, left[0].bottom))
        // A key on the right: the others to its left.
        val right = KeyGeometry.offers(KeyRect(320f, 100f, 360f, 150f), 3, 50f, 400f, 44f)
        assertEquals(listOf(320f, 280f, 240f), right.map { it.left })
        // As many as the row has keys: all inside, the first still over the key.
        val many = KeyGeometry.offers(KeyRect(0f, 100f, 40f, 150f), 10, 50f, 400f, 44f)
        assertEquals(0f, many.first().left)
        assertEquals(400f, many.last().right)
        // More than fit between the key and the far edge: the first stays over
        // the key, the last ones go to its other side.
        val third = KeyRect(80f, 100f, 120f, 150f)
        val both = KeyGeometry.offers(third, 9, 50f, 400f, 44f)
        assertEquals(listOf(80f, 120f, 160f, 200f, 240f, 280f, 320f, 360f, 40f), both.map { it.left })
        val mirrored = KeyGeometry.offers(KeyRect(280f, 100f, 320f, 150f), 9, 50f, 400f, 44f)
        assertEquals(listOf(280f, 240f, 200f, 160f, 120f, 80f, 40f, 0f, 320f), mirrored.map { it.left })
        // Wherever the key is and however many there are: over the key, side by side, inside.
        for (column in 0 until 10) {
            val key = KeyRect(column * 40f, 100f, column * 40f + 40f, 150f)
            for (count in 1..10) {
                val cells = KeyGeometry.offers(key, count, 50f, 400f, 44f)
                assertEquals("key $column, $count offers", key.left, cells[0].left, 0.01f)
                assertEquals(count, cells.map { it.left }.distinct().size)
                assertTrue(cells.all { it.left >= -0.01f && it.right <= 400.01f })
                val lefts = cells.map { it.left }.sorted()
                assertTrue(lefts.zipWithNext().all { (a, b) -> kotlin.math.abs(b - a - 40f) < 0.01f })
            }
        }
        // More than fit at a key's width: narrower cells.
        val narrow = KeyGeometry.offers(KeyRect(0f, 100f, 40f, 150f), 20, 50f, 400f, 44f)
        assertEquals(20f, narrow[0].right - narrow[0].left)
        // The top row: above the keys.
        assertEquals(-44f, KeyGeometry.offers(KeyRect(0f, 0f, 40f, 50f), 2, 50f, 400f, 44f)[0].top)
        assertEquals(emptyList<KeyRect>(), KeyGeometry.offers(KeyRect(0f, 0f, 40f, 50f), 0, 50f, 400f, 44f))
    }
}
