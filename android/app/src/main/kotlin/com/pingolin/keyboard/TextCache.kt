// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

/**
 * The text around the cursor as the keyboard knows it from its own edits.
 * Asking the field means waiting for the app, after every key if it is done
 * for every key, and a slow app makes the keyboard as slow. So the field is
 * read once, and each edit made through here is applied to the copy as well.
 *
 * The copy is only as good as the keyboard's view of the field: [forget] it
 * when the user moved the cursor or the app changed the text. What the
 * keyboard is about to replace or delete is read from the field itself
 * ([fresh]).
 */
class TextCache(private val field: TextField) : TextField {
    /** The last characters before the cursor, the word being typed included; null when not known. */
    private var before: StringBuilder? = null

    /** [before] is all there is before the cursor. */
    private var whole = false

    /** How many of the last characters of [before] are the word being typed. */
    private var word = 0

    /** The first characters after the cursor; null when not known. */
    private var after: String? = null

    /** The copy is dropped: the next question goes to the field. */
    fun forget() {
        before = null
        after = null
        whole = false
    }

    /** A new field: nothing is known, nothing is being typed. */
    fun reset() {
        forget()
        word = 0
    }

    /**
     * What the field gave with its start: up to [KEEP] characters before its
     * cursor and [AFTER] after it, or null for what it did not give.
     */
    fun seed(textBefore: CharSequence?, textAfter: CharSequence?) {
        if (textBefore != null) {
            before = StringBuilder(textBefore)
            whole = textBefore.length < KEEP
        }
        if (textAfter != null) after = textAfter.toString()
    }

    /** Whether the text before the cursor is known without asking the field. */
    val knowsBefore: Boolean get() = before != null

    /** The last [count] characters before the cursor if they are known without asking the field, else null. */
    fun known(count: Int): String? {
        val known = before ?: return null
        return if (whole || known.length >= count) known.takeLast(count).toString() else null
    }

    /** The text before the cursor, read from the field now. */
    fun fresh(count: Int): String? {
        val read = field.textBeforeCursor(maxOf(count, KEEP)) ?: return null
        before = StringBuilder(read)
        whole = read.length < maxOf(count, KEEP)
        return read.takeLast(count)
    }

    override fun textBeforeCursor(count: Int): String? {
        val known = before
        if (known != null && (whole || known.length >= count)) return known.takeLast(count).toString()
        return fresh(count)
    }

    override fun textAfterCursor(count: Int): String? {
        val known = after
        if (known != null && (known.length >= count || known.length < AFTER)) return known.take(count)
        val read = field.textAfterCursor(maxOf(count, AFTER)) ?: return null
        after = read
        return read.take(count)
    }

    override fun cursor(): Int? = field.cursor()

    override fun setComposingText(text: String) {
        field.setComposingText(text)
        replaceWord(text)
        word = text.length
    }

    override fun commitText(text: String) {
        field.commitText(text)
        replaceWord(text)
        word = 0
    }

    override fun finishComposingText() {
        field.finishComposingText()
        word = 0
    }

    /** As fields do it: the characters before the word being typed, if there is one. */
    override fun deleteBeforeCursor(count: Int) {
        field.deleteBeforeCursor(count)
        val known = before ?: return
        val end = known.length - word
        if (end < 0 || (end < count && !whole)) return forget()
        known.delete(maxOf(0, end - count), end)
    }

    override fun deleteCodePointsBeforeCursor(count: Int) {
        field.deleteCodePointsBeforeCursor(count)
        val known = before ?: return
        var end = known.length - word
        if (end < 0) return forget()
        val from = end
        repeat(count) {
            if (end > 0) end = known.offsetByCodePoints(end, -1) else if (!whole) return forget()
        }
        known.delete(end, from)
    }

    /** The keyboard only does this with text that ends at the cursor. */
    override fun setComposingRegion(start: Int, end: Int) {
        field.setComposingRegion(start, end)
        word = end - start
        if (before?.let { it.length < word } == true) forget()
    }

    /** A selection goes, or nothing at the start of the text: the field knows which. */
    override fun sendBackspace() {
        field.sendBackspace()
        forget()
        word = 0
    }

    override fun settle() = field.settle()

    override fun beginBatchEdit() = field.beginBatchEdit()

    override fun endBatchEdit() = field.endBatchEdit()

    private fun replaceWord(text: String) {
        val known = before ?: return
        if (word > known.length) return forget()
        known.setLength(known.length - word)
        known.append(text)
        trim()
    }

    private fun trim() {
        val known = before ?: return
        if (known.length > 2 * KEEP) {
            known.delete(0, known.length - KEEP)
            whole = false
        }
    }

    companion object {
        /** Characters kept before the cursor: more than any question asks for. */
        const val KEEP = 256

        /** Characters kept after the cursor. */
        const val AFTER = 8
    }
}
