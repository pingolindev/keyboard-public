// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

/** A key's cell in view pixels. Plain data, so the layout maths runs in JVM tests. */
data class KeyRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f
}

object KeyGeometry {
    /**
     * Places rows of keys, given each key's width in letter-key units. One unit
     * has the same size in every row: the widest row fills [width] and shorter
     * rows are centred.
     */
    fun place(rowWidths: List<List<Float>>, width: Float, rowHeight: Float, top: Float = 0f): List<KeyRect> {
        val widest = rowWidths.maxOfOrNull { it.sum() } ?: return emptyList()
        if (widest <= 0f || width <= 0f) return emptyList()
        val unit = width / widest
        val keys = ArrayList<KeyRect>()
        rowWidths.forEachIndexed { row, widths ->
            var x = (width - widths.sum() * unit) / 2f
            val y = top + row * rowHeight
            for (w in widths) {
                keys += KeyRect(x, y, x + w * unit, y + rowHeight)
                x += w * unit
            }
        }
        return keys
    }

    /**
     * A row's height on a screen [screenHeight] high: [normal], or less where
     * [rows] rows and what is shown above them ([above], the strip) would take
     * more than half of a screen that is lower than wide, a phone on its side.
     * Never under [least].
     */
    fun rowHeight(normal: Float, rows: Int, screenWidth: Float, screenHeight: Float, above: Float, least: Float): Float {
        if (rows <= 0 || screenHeight >= screenWidth) return normal
        val room = screenHeight * LOW_SCREEN_SHARE - above
        return if (rows * normal > room) (room / rows).coerceIn(minOf(least, normal), normal) else normal
    }

    /**
     * Where a pressed key's letter shows: a box [height] high right above the
     * key, at least [minWidth] wide, inside the keyboard's [width]. [room] is
     * the space above the keys; a top row's box comes down over its key by
     * what the room lacks.
     */
    fun popup(cell: KeyRect, height: Float, width: Float, room: Float, minWidth: Float): KeyRect {
        val w = maxOf(cell.right - cell.left, minWidth).coerceAtMost(width)
        val left = (cell.centerX - w / 2f).coerceIn(0f, width - w)
        val top = (cell.top - height).coerceAtLeast(0f - room)
        return KeyRect(left, top, left + w, top + height)
    }

    /**
     * One row of [count] cells for a key's long-press offers, above the key
     * and inside the keyboard's [width], listed in the offers' order. The
     * first is right over the key, where the finger is: lifting types it. The
     * others run toward the middle of the keyboard, and those the row has no
     * room for on that side follow on the other side of the key.
     */
    fun offers(cell: KeyRect, count: Int, rowHeight: Float, width: Float, room: Float): List<KeyRect> {
        if (count <= 0) return emptyList()
        val w = minOf(cell.right - cell.left, width / count)
        val span = count * w
        val towardRight = cell.centerX <= width / 2f
        // Cells are numbered from the left. The first offer takes the outermost
        // one, then one further in for each cell the row would stick out by.
        var first = if (towardRight) 0 else count - 1
        var left = cell.centerX - (first + 0.5f) * w
        val slack = w / 100f
        if (towardRight) {
            while (left + span > width + slack && first < count - 1) {
                first++
                left -= w
            }
        } else {
            while (left < -slack && first > 0) {
                first--
                left += w
            }
        }
        left = left.coerceIn(0f, (width - span).coerceAtLeast(0f))
        val top = (cell.top - rowHeight).coerceAtLeast(0f - room)
        val inward = if (towardRight) (first + 1 until count) else (first - 1 downTo 0)
        val outward = if (towardRight) (first - 1 downTo 0) else (first + 1 until count)
        return (listOf(first) + inward + outward).map { place ->
            KeyRect(left + place * w, top, left + (place + 1) * w, top + rowHeight)
        }
    }

    /** How much of a low screen's height the keyboard takes at most. */
    private const val LOW_SCREEN_SHARE = 0.5f

    /**
     * The key a touch at ([x], [y]) belongs to. The row comes first: a touch in
     * the margin of a centred row goes to that row's nearest key, not to a key
     * of the row above. Returns -1 when there are no keys.
     */
    fun nearest(keys: List<KeyRect>, x: Float, y: Float): Int {
        var best = -1
        var bestDy = Float.MAX_VALUE
        var bestDx = Float.MAX_VALUE
        keys.forEachIndexed { index, key ->
            val dx = maxOf(key.left - x, 0f, x - key.right)
            val dy = maxOf(key.top - y, 0f, y - key.bottom)
            if (dy < bestDy || (dy == bestDy && dx < bestDx)) {
                best = index
                bestDy = dy
                bestDx = dx
            }
        }
        return best
    }
}
