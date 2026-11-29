// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A field as Android's text fields behave, counting how often it is asked for its text. */
private class ModelField(text: String = "", var cursor: Int = text.length) : TextField {
    val text = StringBuilder(text)
    var wordFrom = -1
    var wordTo = -1
    var reads = 0
    var answers = true

    private fun region() = if (wordFrom >= 0) wordFrom to wordTo else cursor to cursor

    override fun setComposingText(text: String) {
        val (from, to) = region()
        this.text.replace(from, to, text)
        wordFrom = if (text.isEmpty()) -1 else from
        wordTo = if (text.isEmpty()) -1 else from + text.length
        cursor = from + text.length
    }

    override fun commitText(text: String) {
        val (from, to) = region()
        this.text.replace(from, to, text)
        wordFrom = -1
        wordTo = -1
        cursor = from + text.length
    }

    override fun finishComposingText() {
        wordFrom = -1
        wordTo = -1
    }

    override fun deleteBeforeCursor(count: Int) {
        // Before the word being typed, as BaseInputConnection does.
        val end = if (wordFrom >= 0) wordFrom else cursor
        val start = maxOf(0, end - count)
        text.delete(start, end)
        val gone = end - start
        cursor -= gone
        if (wordFrom >= 0) {
            wordFrom -= gone
            wordTo -= gone
        }
    }

    override fun deleteCodePointsBeforeCursor(count: Int) {
        val end = if (wordFrom >= 0) wordFrom else cursor
        var start = end
        repeat(count) { if (start > 0) start = text.offsetByCodePoints(start, -1) }
        text.delete(start, end)
        val gone = end - start
        cursor -= gone
        if (wordFrom >= 0) {
            wordFrom -= gone
            wordTo -= gone
        }
    }

    override fun settle() = Unit

    override fun textBeforeCursor(count: Int): String? {
        reads++
        return if (answers) text.substring(maxOf(0, cursor - count), cursor) else null
    }

    override fun textAfterCursor(count: Int): String? {
        reads++
        return if (answers) text.substring(cursor, minOf(text.length, cursor + count)) else null
    }

    override fun cursor(): Int = cursor

    override fun setComposingRegion(start: Int, end: Int) {
        wordFrom = start
        wordTo = end
    }

    override fun sendBackspace() {
        if (cursor > 0) {
            text.deleteCharAt(cursor - 1)
            cursor--
        }
    }

    override fun beginBatchEdit() = Unit

    override fun endBatchEdit() = Unit
}

class TextCacheTest {
    @Test
    fun aSentenceIsTypedWithOneQuestion() {
        val field = ModelField("Dear all. ")
        val cache = TextCache(field)
        assertEquals(". ", cache.textBeforeCursor(2))
        for (word in listOf("how", "are", "you")) {
            for (i in 1..word.length) cache.setComposingText(word.take(i))
            cache.commitText("$word ")
            assertEquals("$word ", cache.textBeforeCursor(word.length + 1))
        }
        assertEquals("Dear all. how are you ", cache.textBeforeCursor(64))
        assertEquals("Dear all. how are you ", field.text.toString())
        assertEquals(1, field.reads)
    }

    @Test
    fun whatTheFieldGaveAtItsStartIsNotAskedFor() {
        val field = ModelField("Hello ")
        val cache = TextCache(field)
        cache.seed("Hello ", "")
        assertEquals("Hello ", cache.textBeforeCursor(64))
        assertEquals("", cache.textAfterCursor(1))
        assertTrue(cache.knowsBefore)
        assertEquals(0, field.reads)
    }

    @Test
    fun aShortAnswerIsAllThereIs() {
        val field = ModelField("Hi")
        val cache = TextCache(field)
        assertEquals("i", cache.textBeforeCursor(1))
        assertEquals("Hi", cache.textBeforeCursor(200))
        assertEquals(1, field.reads)
    }

    @Test
    fun aLongTextIsKnownByItsEnd() {
        val long = "x".repeat(1000) + " end"
        val field = ModelField(long)
        val cache = TextCache(field)
        assertEquals(" end", cache.textBeforeCursor(4))
        assertEquals(long.takeLast(TextCache.KEEP), cache.textBeforeCursor(TextCache.KEEP))
        assertEquals(1, field.reads)
        // More than is kept: the field is asked.
        assertEquals(long.takeLast(400), cache.textBeforeCursor(400))
        assertEquals(2, field.reads)
    }

    @Test
    fun theWordBeingTypedIsReplacedAndDeletedBefore() {
        val field = ModelField("one two")
        val cache = TextCache(field)
        cache.textBeforeCursor(8)
        cache.setComposingRegion(4, 7)
        cache.setComposingText("twos")
        assertEquals("one twos", cache.textBeforeCursor(64))
        cache.finishComposingText()
        cache.deleteBeforeCursor(5)
        assertEquals("one", cache.textBeforeCursor(64))
        assertEquals("one", field.text.toString())
        cache.setComposingText("s")
        // What is deleted lies before the word being typed.
        cache.deleteBeforeCursor(2)
        assertEquals(field.text.toString(), cache.textBeforeCursor(64))
        assertEquals("os", field.text.toString())
        assertEquals(1, field.reads)
    }

    @Test
    fun anEmojiIsDeletedWhole() {
        val field = ModelField("ok 😀")
        val cache = TextCache(field)
        cache.textBeforeCursor(8)
        cache.deleteCodePointsBeforeCursor(1)
        assertEquals("ok ", cache.textBeforeCursor(8))
        assertEquals("ok ", field.text.toString())
        assertEquals(1, field.reads)
    }

    @Test
    fun aDeleteKeyPressIsTheFieldsBusiness() {
        val field = ModelField("emoji 😀")
        val cache = TextCache(field)
        cache.textBeforeCursor(8)
        cache.sendBackspace()
        assertFalse(cache.knowsBefore)
        assertEquals(field.text.toString(), cache.textBeforeCursor(64))
        assertEquals(2, field.reads)
    }

    @Test
    fun forgettingAsksAgain() {
        val field = ModelField("abc def")
        val cache = TextCache(field)
        cache.textBeforeCursor(3)
        cache.textAfterCursor(1)
        // The user taps in the middle.
        field.cursor = 3
        cache.forget()
        assertEquals("abc", cache.textBeforeCursor(3))
        assertEquals(" ", cache.textAfterCursor(1))
        assertEquals(4, field.reads)
    }

    @Test
    fun whatFollowsTheCursorStaysWhileTyping() {
        val field = ModelField("ab cd", cursor = 2)
        val cache = TextCache(field)
        assertEquals(" ", cache.textAfterCursor(1))
        cache.commitText("x")
        cache.commitText("y")
        assertEquals(" ", cache.textAfterCursor(1))
        assertEquals("abxy cd", field.text.toString())
        assertEquals(1, field.reads)
    }

    @Test
    fun freshAsksTheField() {
        val field = ModelField("teh ")
        val cache = TextCache(field)
        cache.textBeforeCursor(4)
        // The app changes the text behind the keyboard's back.
        field.text.setLength(0)
        field.text.append("xyz.")
        assertEquals("teh ", cache.textBeforeCursor(4))
        assertEquals("xyz.", cache.fresh(4))
        assertEquals("xyz.", cache.textBeforeCursor(4))
    }

    @Test
    fun aFieldThatDoesNotAnswerIsAskedEachTime() {
        val field = ModelField("secret")
        field.answers = false
        val cache = TextCache(field)
        assertNull(cache.textBeforeCursor(4))
        cache.commitText("x")
        assertNull(cache.textBeforeCursor(4))
        assertFalse(cache.knowsBefore)
    }

    @Test
    fun theCopyFollowsEveryEdit() {
        val random = java.util.Random(11)
        repeat(300) { round ->
            val field = ModelField("Some text, to begin. ")
            val cache = TextCache(field)
            var word = ""
            repeat(60) { step ->
                when (random.nextInt(7)) {
                    0, 1, 2 -> {
                        word += "abcdefg"[random.nextInt(7)]
                        cache.setComposingText(word)
                    }
                    3 -> {
                        cache.commitText(word + listOf(" ", ". ", ", ", "")[random.nextInt(4)])
                        word = ""
                    }
                    4 -> {
                        cache.finishComposingText()
                        word = ""
                    }
                    5 -> if (word.isEmpty()) {
                        if (random.nextBoolean()) cache.deleteBeforeCursor(1 + random.nextInt(3)) else cache.deleteCodePointsBeforeCursor(1 + random.nextInt(2))
                    }
                    else -> if (word.isEmpty() && random.nextInt(4) == 0) cache.sendBackspace()
                }
                val count = 1 + random.nextInt(80)
                assertEquals("round $round, step $step", field.text.substring(maxOf(0, field.cursor - count), field.cursor), cache.textBeforeCursor(count))
            }
        }
    }
}
