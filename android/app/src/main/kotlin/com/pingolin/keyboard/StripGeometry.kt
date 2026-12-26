// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

/**
 * Where things are on the strip above the keys: the tools button at its start,
 * the microphone at its end if there is one, and [cells] of the same width
 * between them. Both ends are as wide as the strip is high. In a right-to-left
 * layout the start is on the right.
 */
class StripGeometry(
    private val width: Float,
    private val height: Float,
    private val rtl: Boolean,
    private val microphone: Boolean,
    private val cells: Int,
) {
    private val cellWidth = (width - height * (if (microphone) 2 else 1)) / cells

    /** The left edge of the first cell, counted from the left of the screen. */
    private val cellsFrom = if (rtl && !microphone) 0f else height

    /** The left edge of [item]: [BUTTON], [MICROPHONE] or a cell, 1 for the first from the left. */
    fun left(item: Int): Float = when {
        item == BUTTON -> if (rtl) width - height else 0f
        item == MICROPHONE -> if (rtl) 0f else width - height
        else -> cellsFrom + (item - 1) * cellWidth
    }

    fun right(item: Int): Float = left(item) + if (item == BUTTON || item == MICROPHONE) height else cellWidth

    /** The item at [x], which may be off the strip. */
    fun itemAt(x: Float): Int = when {
        if (rtl) x >= width - height else x < height -> BUTTON
        microphone && (if (rtl) x < height else x >= width - height) -> MICROPHONE
        else -> 1 + ((x - cellsFrom) / cellWidth).toInt().coerceIn(0, cells - 1)
    }

    companion object {
        const val BUTTON = 0
        const val MICROPHONE = 102
    }
}
