// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.os.Build
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/**
 * What the input logic does to the text field. The app passes the field's
 * InputConnection; tests pass a fake editor.
 */
interface TextField {
    /** Shows [text] as the word being typed, replacing the previous one. */
    fun setComposingText(text: String)

    /** Puts [text] in the field, replacing the word being typed if any. */
    fun commitText(text: String)

    /** Leaves the word being typed in the field as it is. */
    fun finishComposingText()

    fun deleteBeforeCursor(count: Int)

    /** Deletes [count] whole characters before the cursor: an emoji never goes by halves. */
    fun deleteCodePointsBeforeCursor(count: Int)

    fun textBeforeCursor(count: Int): String?

    fun textAfterCursor(count: Int): String?

    /**
     * Where the cursor is, asked of the field: after an edit whose size the
     * keyboard cannot know (Enter, a Delete key press). Null with a selection,
     * or when the field does not say.
     */
    fun cursor(): Int?

    /** Makes the text between [start] and [end] the word being typed. */
    fun setComposingRegion(start: Int, end: Int)

    /** A Delete key press, for what the field handles itself (a selection, the start of the text). */
    fun sendBackspace()

    /**
     * Waits until the field has taken the key presses sent to it. A field
     * acts on a key press later than on an edit: without this, a letter typed
     * right after Enter could come before the new line in a slow app.
     */
    fun settle()

    fun beginBatchEdit()

    fun endBatchEdit()
}

class ConnectionTextField(
    private val connection: () -> InputConnection?,
    private val backspace: () -> Unit,
) : TextField {
    override fun setComposingText(text: String) {
        connection()?.setComposingText(text, 1)
    }

    override fun commitText(text: String) {
        connection()?.commitText(text, 1)
    }

    override fun finishComposingText() {
        connection()?.finishComposingText()
    }

    override fun deleteBeforeCursor(count: Int) {
        connection()?.deleteSurroundingText(count, 0)
    }

    override fun deleteCodePointsBeforeCursor(count: Int) {
        connection()?.deleteSurroundingTextInCodePoints(count, 0)
    }

    override fun textBeforeCursor(count: Int): String? = connection()?.getTextBeforeCursor(count, 0)?.toString()

    override fun textAfterCursor(count: Int): String? = connection()?.getTextAfterCursor(count, 0)?.toString()

    override fun cursor(): Int? {
        val c = connection() ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Nothing but the selection: its place in the whole text comes with it.
            val around = c.getSurroundingText(0, 0, 0)
            if (around != null && around.offset >= 0) {
                return if (around.selectionStart == around.selectionEnd) around.offset + around.selectionStart else null
            }
        }
        val text = c.getExtractedText(ExtractedTextRequest(), 0) ?: return null
        if (text.selectionStart < 0 || text.selectionStart != text.selectionEnd) return null
        return text.startOffset + text.selectionStart
    }

    override fun setComposingRegion(start: Int, end: Int) {
        connection()?.setComposingRegion(start, end)
    }

    override fun sendBackspace() = backspace()

    override fun settle() {
        // Any question does: its answer comes after the key presses before it are on their way.
        connection()?.getTextBeforeCursor(1, 0)
    }

    override fun beginBatchEdit() {
        connection()?.beginBatchEdit()
    }

    override fun endBatchEdit() {
        connection()?.endBatchEdit()
    }
}
