// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A text field that behaves like an EditText: composing text, a cursor, and
 * cursor reports that arrive after the edit, as they do on Android.
 */
private class FakeEditor : TextField {
    val text = StringBuilder()
    var cursor = 0
    var composeFrom = -1
    var composeTo = -1
    var logic: InputLogic? = null

    /** Report at once, inside the edit, as an editor in the keyboard's own process does. */
    var immediate = false

    /** Report only the cursor, as fields do that never say where the word being typed is. */
    var cursorOnly = false

    /** The app starts the field anew as soon as text is committed: text being typed after that goes nowhere, until it [opened] again. */
    var closesOnCommit = false
    private var closed = false
    private var batch = 0
    private var changed = false
    private val reports = ArrayDeque<IntArray>()

    /** What the keyboard was last told: at first, where the field's cursor is when it opens. */
    private var last: IntArray? = null

    /**
     * Key presses the field has not acted on yet. A field puts a key press
     * behind the edits it already holds, so an edit sent right after one can
     * come first. Once the field has answered a question, the key presses
     * before it are ahead of whatever is sent next.
     */
    private val keys = ArrayDeque<() -> Unit>()
    private var keysFirst = false

    /** How often the field was asked for its text, where its cursor is, and to settle. */
    var reads = 0
    var asked = 0
    var settled = 0

    /** Some time passes: the field acts on the key presses it holds. */
    fun idle() {
        keysFirst = false
        while (keys.isNotEmpty()) keys.removeFirst()()
    }

    /** An edit or a question arrives. */
    private fun arrives() {
        if (keysFirst) idle()
    }

    /** A question was answered. */
    private fun answered() {
        if (keys.isNotEmpty()) keysFirst = true
    }

    override fun setComposingText(text: String) {
        if (closed) return
        arrives()
        val (from, to) = region()
        this.text.replace(from, to, text)
        if (text.isEmpty()) {
            composeFrom = -1
            composeTo = -1
        } else {
            composeFrom = from
            composeTo = from + text.length
        }
        cursor = from + text.length
        report()
    }

    override fun commitText(text: String) {
        arrives()
        val (from, to) = region()
        this.text.replace(from, to, text)
        composeFrom = -1
        composeTo = -1
        cursor = from + text.length
        report()
        closed = closesOnCommit
    }

    override fun finishComposingText() {
        arrives()
        composeFrom = -1
        composeTo = -1
        report()
    }

    override fun deleteBeforeCursor(count: Int) {
        arrives()
        val from = maxOf(0, cursor - count)
        text.delete(from, cursor)
        cursor = from
        report()
    }

    override fun deleteCodePointsBeforeCursor(count: Int) {
        arrives()
        var from = cursor
        repeat(count) { if (from > 0) from = text.offsetByCodePoints(from, -1) }
        text.delete(from, cursor)
        cursor = from
        report()
    }

    override fun textBeforeCursor(count: Int): String {
        arrives()
        reads++
        return text.substring(maxOf(0, cursor - count), cursor).also { answered() }
    }

    override fun textAfterCursor(count: Int): String {
        arrives()
        reads++
        return text.substring(cursor, minOf(text.length, cursor + count)).also { answered() }
    }

    override fun cursor(): Int {
        arrives()
        asked++
        return cursor.also { answered() }
    }

    override fun settle() {
        arrives()
        settled++
        answered()
    }

    /** The Enter key, as a multi-line field takes it. */
    fun newline() {
        keys.addLast {
            text.insert(cursor, "\n")
            cursor++
            report()
        }
    }

    override fun setComposingRegion(start: Int, end: Int) {
        arrives()
        composeFrom = start
        composeTo = end
        report()
    }

    override fun sendBackspace() {
        keys.addLast {
            if (cursor > 0) {
                text.deleteCharAt(cursor - 1)
                cursor--
            }
            report()
        }
    }

    override fun beginBatchEdit() {
        batch++
    }

    override fun endBatchEdit() {
        batch--
        if (batch == 0 && changed) report()
    }

    private fun region(): Pair<Int, Int> = if (composeFrom >= 0) composeFrom to composeTo else cursor to cursor

    private fun report() {
        if (batch > 0) {
            changed = true
            return
        }
        changed = false
        val state = if (cursorOnly) intArrayOf(cursor, cursor, -1, -1) else intArrayOf(cursor, cursor, composeFrom, composeTo)
        // As Android does, nothing is reported when nothing changed.
        if (state.contentEquals(last)) return
        last = state
        reports.addLast(state)
        if (immediate) deliver()
    }

    /** Hands the queued cursor reports to the logic, as Android does after the edit. */
    fun deliver() {
        idle()
        var left = 100
        while (reports.isNotEmpty()) {
            val r = reports.removeFirst()
            check(left-- > 0) { "the keyboard and the field answer each other without end: ${r.toList()} in '$text'" }
            logic?.onSelectionUpdate(r[0], r[1], r[2], r[3])
        }
    }

    /** Holds the reports back, to deliver them late. A field that is [behind] has not acted on its key presses. */
    fun takeReports(behind: Boolean = false): List<IntArray> {
        if (!behind) idle()
        return reports.toList().also { reports.clear() }
    }

    fun deliver(reports: List<IntArray>) = reports.forEach { logic?.onSelectionUpdate(it[0], it[1], it[2], it[3]) }

    /** The field opens with its text and cursor as they are now. */
    fun opened() {
        closed = false
        last = intArrayOf(cursor, cursor, composeFrom, composeTo)
    }

    /** The user taps somewhere in the text. */
    fun tap(position: Int) {
        idle()
        cursor = position
        last = intArrayOf(position, position, composeFrom, composeTo)
        logic?.onSelectionUpdate(position, position, composeFrom, composeTo)
        deliver()
    }

    override fun toString(): String {
        idle()
        return text.toString()
    }
}

/** The engine's thread, by hand: an answer comes when the test says so. */
private class LateWork : Work {
    private val waiting = ArrayDeque<() -> Unit>()
    val size: Int get() = waiting.size

    override fun <T> run(task: () -> T, done: (T) -> Unit) {
        waiting.addLast { done(task()) }
    }

    override fun finish() {
        while (waiting.isNotEmpty()) waiting.removeFirst()()
    }

    /** The oldest answer arrives. */
    fun answer() {
        if (waiting.isNotEmpty()) waiting.removeFirst()()
    }
}

/** Canned engine answers: a fixed autocorrection per typed word, and pairs. */
private class FakeSuggester : WordSuggester {
    val fixes = mutableMapOf("teh" to "the", "Teh" to "The", "dont" to "don't", "helo" to "hello", "inthe" to "in the")
    val words = setOf("the", "then", "they", "hello", "help", "there", "how", "are", "you")
    val next = mapOf("hello" to listOf("there", "you"), "how" to listOf("are"), "are" to listOf("you"), "call" to listOf("zorblat", "you"))
    val learned = mutableListOf<Pair<String, WordContext>>()
    val kept = mutableListOf<String>()
    val rejected = mutableListOf<String>()
    var lastContext: WordContext? = null
    var lastAutocorrect: Boolean? = null
    val personalAsked = mutableListOf<Boolean>()

    /** The words before, as each kind of question last got them. */
    var lastRecent: List<String>? = null
    var lastPredictRecent: List<String>? = null
    var lastGlideRecent: List<String>? = null

    override fun suggest(
        keys: List<TypedKey>,
        autocorrect: Boolean,
        context: WordContext,
        personal: Boolean,
        recent: List<String>,
    ): WordSuggestions {
        lastContext = context
        lastRecent = recent
        lastAutocorrect = autocorrect
        personalAsked += personal
        val typed = keys.joinToString("") { it.text }
        val fix = fixes[typed]?.takeIf { autocorrect && typed !in rejected && typed !in kept }
        val known = if (personal) words + own else words
        val candidates = listOfNotNull(fixes[typed]) + known.filter { it.startsWith(typed) && it != typed }
        return WordSuggestions(typed, typed in known, fix, candidates)
    }

    /** What a glide gives: set by a test. */
    var glides = listOf("hello", "help", "hell")
    var lastGlideContext: WordContext? = null
    var glidesAsked = 0

    override fun glide(points: List<GlidePoint>, context: WordContext, personal: Boolean, recent: List<String>): List<String> {
        lastGlideContext = context
        lastGlideRecent = recent
        glidesAsked++
        personalAsked += personal
        return glides
    }

    override fun predict(context: WordContext, personal: Boolean, recent: List<String>): List<String> {
        lastPredictRecent = recent
        personalAsked += personal
        return when {
            context.previous != null -> next[context.previous.lowercase()].orEmpty().filter { personal || it !in own }.filter { it in words || it in own }
            context.sentenceStart -> listOf("I", "The", "How")
            else -> emptyList()
        }
    }

    override fun learn(word: String, context: WordContext) {
        learned += word to context
    }

    override fun keep(word: String) {
        kept += word
    }

    override fun reject(word: String) {
        rejected += word
    }

    /** Words known only from the user's typing. */
    val own = mutableSetOf("zorblat")
    val forgotten = mutableListOf<String>()
    var ownAsked = 0

    override fun ownWords(words: List<String>): Set<String> {
        ownAsked++
        return words.filterTo(HashSet()) { it in own }
    }

    override fun forget(word: String) {
        forgotten += word
        own -= word
    }
}

class InputLogicTest {
    private val editor = FakeEditor()
    private val engine = FakeSuggester()
    private var strip = Strip.EMPTY
    /** The emoji words stand for: none unless a test says so. */
    private val emoji = HashMap<String, String>()
    private val logic = InputLogic(editor, engine, { emoji[it] }) { strip = it }.also { editor.logic = it }
    private val prose = InputPolicy(compose = true, autocorrect = true, personal = true, learn = true)

    private fun start(policy: InputPolicy = prose, existing: String = "", cursor: Int = existing.length) {
        editor.text.append(existing)
        editor.cursor = cursor
        editor.opened()
        logic.start(policy, cursor, cursor)
    }

    /** Types [keys]: letters and punctuation go through onText, ' ' is the space bar. */
    private fun type(keys: String, autoShifted: Boolean = false) {
        for ((i, c) in keys.withIndex()) {
            if (c == ' ') logic.onSpace() else logic.onText(c.toString(), 1f, 2f, autoShifted && i == 0)
            editor.deliver()
        }
    }

    private fun backspace() {
        logic.onBackspace()
        editor.deliver()
    }

    private fun pick(slot: Slot?) {
        logic.onPick(slot!!)
        editor.deliver()
    }

    private fun typeEmoji(text: String) {
        logic.onEmoji(text)
        editor.deliver()
    }

    private fun words() = strip.slots.map { it?.text }

    @Test
    fun aWordIsComposedWithSuggestions() {
        start()
        type("teh")
        assertEquals("teh", editor.toString())
        assertEquals(0 to 3, editor.composeFrom to editor.composeTo)
        assertTrue(logic.isComposing)
        assertEquals(listOf("teh", "the", null), words())
        assertEquals(Slot.Role.AUTOCORRECT, strip.middle?.role)
    }

    @Test
    fun keysOpenedAgainReadTheFieldInsteadOfItsStart() {
        // The field got focus empty; what was typed since is in it.
        start()
        type("how are ")
        logic.finish()
        val asked = editor.asked
        logic.resume(prose)
        assertEquals(asked + 1, editor.asked)
        assertEquals("how are ", logic.textBefore(TextCache.KEEP))
        // The cursor is known: the next word is predicted, and typing goes on there.
        assertEquals(Slot("you", Slot.Role.PREDICTION), strip.middle)
        type("y")
        assertEquals("how are y", editor.toString())
        assertEquals(8 to 9, editor.composeFrom to editor.composeTo)
    }

    @Test
    fun aStartWhoseTextDoesNotReachItsCursorIsNotBelieved() {
        editor.text.append("how are ")
        editor.cursor = 8
        editor.opened()
        logic.start(prose, 8, 8, "", "")
        assertEquals("how are ", logic.textBefore(TextCache.KEEP))
        // Text that does reach the cursor is taken as it is.
        logic.start(prose, 8, 8, "how are ", "")
        val reads = editor.reads
        assertEquals("how are ", logic.textBefore(TextCache.KEEP))
        assertEquals(reads, editor.reads)
    }

    @Test
    fun keysOpenedAgainInTheMiddleOfAWordGoOnWithIt() {
        start()
        type("how ar")
        logic.finish()
        logic.resume(prose)
        assertEquals("how ar", logic.textBefore(TextCache.KEEP))
        type("e ")
        assertEquals("how are ", editor.toString())
    }

    @Test
    fun wordsLearnedFromTheUserAreMarkedAndCanBeForgotten() {
        start()
        type("zorb")
        assertEquals(Slot("zorblat", Slot.Role.SUGGESTION, own = true), strip.left)
        assertEquals(Slot("zorb", Slot.Role.CURRENT), strip.middle)
        logic.onForget("zorblat")
        assertEquals(listOf("zorblat"), engine.forgotten)
        assertEquals(listOf(null, "zorb", null), words())
        // The word being typed stays as it was.
        assertEquals("zorb", editor.toString())
        assertTrue(logic.isComposing)
    }

    @Test
    fun dictionaryWordsCannotBeForgotten() {
        start()
        type("hel")
        assertTrue(strip.slots.filterNotNull().none { it.own })
    }

    @Test
    fun aPredictionLearnedFromTheUserCanBeForgottenToo() {
        start()
        type("call ")
        assertEquals(Slot("zorblat", Slot.Role.PREDICTION, own = true), strip.middle)
        assertEquals(Slot("you", Slot.Role.PREDICTION), strip.left)
        logic.onForget("zorblat")
        assertEquals(listOf(null, "you", null), words())
        assertEquals("call ", editor.toString())
    }

    @Test
    fun whereLearnedWordsAreNotUsedNothingIsOfferedToForget() {
        start(prose.copy(personal = false, learn = false))
        type("zorb")
        type(" call ")
        assertEquals(0, engine.ownAsked)
        assertTrue(strip.slots.filterNotNull().none { it.own })
    }

    @Test
    fun spaceAutocorrects() {
        start()
        type("teh ")
        assertEquals("the ", editor.toString())
        assertFalse(logic.isComposing)
    }

    @Test
    fun punctuationAutocorrectsToo() {
        start()
        type("teh.")
        assertEquals("the.", editor.toString())
    }

    @Test
    fun deleteRightAfterAnAutocorrectionPutsBackWhatWasTyped() {
        start()
        type("teh ")
        backspace()
        assertEquals("teh ", editor.toString())
        assertEquals(listOf("teh"), engine.kept)
        // The next Delete goes back into the word.
        backspace()
        assertEquals("teh", editor.toString())
        assertTrue(logic.isComposing)
    }

    @Test
    fun whereLearningIsOffTheUndoIsOnlyRemembered() {
        start(prose.copy(learn = false))
        type("teh ")
        backspace()
        assertEquals("teh ", editor.toString())
        assertTrue(engine.kept.isEmpty())
        assertEquals(listOf("teh"), engine.rejected)
    }

    @Test
    fun incognitoFieldsNeitherLearnNorRemember() {
        start(prose.copy(learn = false, personal = false))
        type("teh ")
        backspace()
        type("then ")
        assertTrue(engine.kept.isEmpty() && engine.rejected.isEmpty() && engine.learned.isEmpty())
        assertTrue("learned words are not used either", engine.personalAsked.isNotEmpty() && engine.personalAsked.none { it })
    }

    @Test
    fun switchingIncognitoOnRedoesTheStripWithoutLearnedWords() {
        start()
        type("teh")
        assertTrue(engine.personalAsked.last())
        logic.updatePolicy(prose.copy(personal = false, learn = false))
        assertFalse(engine.personalAsked.last())
        assertEquals("the", strip.middle?.text)
        type(" ")
        assertTrue(engine.learned.isEmpty())
    }

    @Test
    fun theUndoEndsWithTheNextKey() {
        start()
        type("teh a")
        backspace()
        backspace()
        assertEquals("the", editor.toString())
    }

    @Test
    fun theUndoChecksTheTextIsStillThere() {
        start()
        type("teh ")
        // The app changed the text behind the keyboard's back.
        editor.text.setLength(0)
        editor.text.append("xyz.")
        backspace()
        assertEquals("xyz", editor.toString())
    }

    @Test
    fun aWordInTheDictionaryIsCommittedAsTyped() {
        start()
        type("then ")
        assertEquals("then ", editor.toString())
    }

    @Test
    fun autocorrectOffKeepsTheTypedWordButStillSuggests() {
        start(prose.copy(autocorrect = false))
        type("teh")
        assertEquals(Slot("teh", Slot.Role.CURRENT), strip.middle)
        assertTrue(words().contains("the"))
        type(" ")
        assertEquals("teh ", editor.toString())
    }

    @Test
    fun wordsTheEngineWouldCorrectAreNotLearned() {
        // Even where autocorrect is off, "teh" is a typo of "the": not learned.
        start(prose.copy(autocorrect = false))
        type("teh then ")
        assertEquals(listOf("then"), engine.learned.map { it.first })
    }

    @Test
    fun committedWordsAreLearnedWithTheWordBefore() {
        start()
        type("Teh hello there ", autoShifted = true)
        assertEquals(
            listOf(
                "The" to WordContext(null, true),
                "hello" to WordContext("The", false),
                "there" to WordContext("hello", false),
            ),
            engine.learned,
        )
    }

    @Test
    fun aPickedWordGetsASpaceAfterIt() {
        start()
        type("hel")
        assertEquals(Slot.Role.CURRENT, strip.middle?.role)
        pick(strip.slots.first { it?.text == "hello" })
        assertEquals("hello ", editor.toString())
        type("a")
        assertEquals("hello a", editor.toString())
    }

    @Test
    fun spaceRightAfterAPickedWordAddsNoSecondSpace() {
        start()
        type("hel")
        pick(strip.slots.first { it?.text == "hello" })
        type(" ")
        assertEquals("hello ", editor.toString())
        type(" ")
        assertEquals("a second tap is a space", "hello  ", editor.toString())
    }

    @Test
    fun punctuationAfterAPickedWordAttaches() {
        start()
        type("hel")
        pick(strip.slots.first { it?.text == "help" })
        type(",")
        assertEquals("help,", editor.toString())
        type(" ")
        assertEquals("help, ", editor.toString())
    }

    @Test
    fun keepingTheTypedWordKeepsIt() {
        start()
        type("teh")
        pick(strip.left)
        assertEquals("teh ", editor.toString())
        assertEquals(listOf("teh"), engine.kept)
    }

    @Test
    fun pickingTheAutocorrectionIsLikeSpace() {
        start()
        type("teh")
        pick(strip.middle)
        type(" ")
        assertEquals("the ", editor.toString())
    }

    @Test
    fun aSpaceAfterAWordShowsWhatComesNext() {
        start()
        type("hello ")
        assertEquals(listOf("you", "there", null), words())
        assertEquals(Slot.Role.PREDICTION, strip.middle?.role)
        pick(strip.middle)
        assertEquals("hello there ", editor.toString())
        assertEquals("there" to WordContext("hello", false), engine.learned.last())
        // A picked prediction gets a space for the next word, and predicts again.
        type("x")
        assertEquals("hello there x", editor.toString())
    }

    @Test
    fun predictionsFollowAPickedPrediction() {
        start()
        type("how ")
        pick(strip.middle)
        assertEquals("how are ", editor.toString())
        assertEquals("you", strip.middle?.text)
        pick(strip.middle)
        assertEquals("how are you ", editor.toString())
    }

    @Test
    fun anEmptyFieldPredictsASentenceStart() {
        start()
        assertEquals(listOf("The", "I", "How"), words())
        pick(strip.middle)
        assertEquals("I ", editor.toString())
        assertEquals("I" to WordContext(null, true), engine.learned.last())
    }

    @Test
    fun punctuationReplacesTheSpaceAfterAWord() {
        start()
        type("then .")
        assertEquals("then.", editor.toString())
        type(" they ?")
        assertEquals("then. they?", editor.toString())
    }

    @Test
    fun punctuationAfterASpaceTheUserTypedStays() {
        start(existing = "a ")
        type(".")
        assertEquals("a .", editor.toString())
    }

    @Test
    fun deleteEditsTheWordBeingTyped() {
        start()
        type("tehx")
        backspace()
        assertEquals("teh", editor.toString())
        assertEquals("the", strip.middle?.text)
        backspace()
        backspace()
        backspace()
        assertEquals("", editor.toString())
        assertFalse(logic.isComposing)
    }

    @Test
    fun deletingTheSpaceAfterAWordGoesBackIntoIt() {
        start()
        type("helo ")
        assertEquals("hello ", editor.toString())
        backspace() // undoes the autocorrection
        assertEquals("helo ", editor.toString())
        backspace() // deletes the space: "helo" is the word being typed again
        assertEquals("helo", editor.toString())
        assertTrue(logic.isComposing)
        assertEquals(0 to 4, editor.composeFrom to editor.composeTo)
        assertFalse("a word typed again is not autocorrected", engine.lastAutocorrect!!)
        // A suggestion replaces it.
        pick(strip.slots.first { it?.text == "hello" })
        assertEquals("hello ", editor.toString())
    }

    @Test
    fun aWordTypedAgainKeepsItsSpellingOnSpace() {
        start(existing = "teh", cursor = 0)
        editor.tap(3)
        assertTrue(logic.isComposing)
        type(" ")
        assertEquals("teh ", editor.toString())
        assertTrue("not typed now: not learned", engine.learned.isEmpty())
    }

    @Test
    fun editingAWordTypedAgainAutocorrectsAgain() {
        start(existing = "te", cursor = 0)
        editor.tap(2)
        assertTrue(logic.isComposing)
        type("h")
        assertTrue(engine.lastAutocorrect!!)
        type(" ")
        assertEquals("the ", editor.toString())
    }

    @Test
    fun theCursorInsideAWordDoesNotResumeIt() {
        start(existing = "hello world")
        editor.tap(2)
        assertFalse(logic.isComposing)
        editor.tap(5)
        assertTrue(logic.isComposing)
        assertEquals(0 to 5, editor.composeFrom to editor.composeTo)
    }

    @Test
    fun apostrophesContinueAWordAndDigitsEndIt() {
        start()
        type("don't")
        assertTrue(logic.isComposing)
        assertEquals(0 to 5, editor.composeFrom to editor.composeTo)
        type("2")
        assertEquals("don't2", editor.toString())
        assertFalse(logic.isComposing)
        type("'x")
        assertEquals("don't2'x", editor.toString())
        assertEquals(7 to 8, editor.composeFrom to editor.composeTo)
    }

    @Test
    fun passwordsAndAddressesGetPlainTyping() {
        start(InputPolicy.PLAIN)
        type("teh ")
        assertEquals("teh ", editor.toString())
        assertEquals(-1, editor.composeFrom)
        assertEquals(Strip.EMPTY, strip)
        assertTrue(engine.learned.isEmpty())
    }

    @Test
    fun movingTheCursorLeavesTheWordAsItIs() {
        start(existing = "ab ")
        type("teh")
        editor.tap(1)
        assertFalse(logic.isComposing)
        assertEquals("ab teh", editor.toString())
        assertEquals(-1, editor.composeFrom)
        assertEquals(Strip.EMPTY, strip)
    }

    @Test
    fun lateCursorReportsDoNotEndTheWord() {
        start()
        logic.onText("t", null, null, false)
        val late = editor.takeReports()
        logic.onText("e", null, null, false)
        logic.onText("h", null, null, false)
        val current = editor.takeReports()
        editor.deliver(late)
        editor.deliver(current)
        assertTrue(logic.isComposing)
        type(" ")
        assertEquals("the ", editor.toString())
    }

    @Test
    fun lateReportsOfACommitDoNotEndTheNextWord() {
        start()
        type("then")
        logic.onSpace()
        val late = editor.takeReports()
        logic.onText("t", null, null, false)
        editor.deliver(late)
        editor.deliver()
        assertTrue(logic.isComposing)
        type("hey ")
        assertEquals("then they ", editor.toString())
    }

    @Test
    fun reportsInTheMiddleOfAnEditAreHandledAfterIt() {
        // The keyboard's own setup screen reports cursor moves synchronously.
        editor.immediate = true
        start()
        type("how ")
        assertEquals(Slot("are", Slot.Role.PREDICTION), strip.middle)
        pick(strip.middle)
        assertEquals("how are ", editor.toString())
        assertFalse("the picked word stays picked", logic.isComposing)
        type("x")
        assertEquals("how are x", editor.toString())
        type(" teh ")
        assertEquals("how are x the ", editor.toString())
        backspace()
        assertEquals("how are x teh ", editor.toString())
        backspace()
        assertTrue(logic.isComposing)
        assertEquals(10 to 13, editor.composeFrom to editor.composeTo)
    }

    @Test
    fun aNewLineAutocorrectsButAFieldActionSendsAsTyped() {
        start()
        type("teh")
        logic.onEnter(isAction = false)
        editor.deliver()
        assertEquals("the", editor.toString())
        type(" teh")
        logic.onEnter(isAction = true)
        editor.deliver()
        assertEquals("the teh", editor.toString())
    }

    @Test
    fun theEngineHearsTheContextOfTheWord() {
        start()
        type("Teh", autoShifted = true)
        assertEquals(WordContext(null, true), engine.lastContext)
        type(" ")
        assertEquals("The ", editor.toString())
        type("teh")
        assertEquals(WordContext("The", false), engine.lastContext)
    }

    @Test
    fun finishingTheFieldLeavesTheWord() {
        start()
        type("teh")
        logic.finish()
        assertEquals("teh", editor.toString())
        assertEquals(-1, editor.composeFrom)
        assertNull(strip.middle)
    }

    private val path = listOf(GlidePoint(0f, 0f), GlidePoint(5f, 1f), GlidePoint(9f, 0f))

    private fun glide(shift: ShiftState = ShiftState.OFF) {
        logic.onGlide(path, shift)
        editor.deliver()
    }

    @Test
    fun aGlideWritesTheBestWordAndOffersTheOthers() {
        start()
        glide()
        assertEquals("hello", editor.toString())
        assertTrue(logic.isComposing)
        assertEquals(listOf("help", "hello", "hell"), words())
        type(" ")
        assertEquals("hello ", editor.toString())
        assertEquals("hello", engine.learned.last().first)
    }

    @Test
    fun aGlideUnderTheFingerShowsItsWordsAndTypesNothing() {
        start()
        type("how ")
        val before = strip
        logic.onGlideMove(path, ShiftState.OFF)
        assertEquals("how ", editor.toString())
        assertTrue(words().contains("hello"))
        assertEquals("the word follows the one before", WordContext("how", false), engine.lastGlideContext)
        val shown = strip
        // The finger lifts: the same words, and the best is typed.
        glide()
        assertEquals("how hello", editor.toString())
        assertEquals(shown, strip)
        assertTrue(shown != before)
    }

    @Test
    fun aGlideGivenUpLeavesTheStripAsItWas() {
        start()
        type("how ")
        val before = strip
        logic.onGlideMove(path, ShiftState.OFF)
        assertTrue(strip != before)
        logic.onGlideCancel()
        assertEquals(before, strip)
        assertEquals("how ", editor.toString())
        // And what is typed next is as ever.
        type("are ")
        assertEquals("how are ", editor.toString())
    }

    @Test
    fun aGlideRightAfterAWordIsShownAsItWillBeTyped() {
        start()
        type("how")
        logic.onGlideMove(path, ShiftState.ONCE)
        // The glide will put a space after "how": its word follows "how", and shows with the capital Shift gives it.
        assertEquals(WordContext("how", false), engine.lastGlideContext)
        assertTrue(words().contains("Hello"))
        assertEquals("how", editor.toString())
    }

    @Test
    fun aTapOnTheStripDuringAGlideTypesNothing() {
        start()
        type("how ")
        logic.onGlideMove(path, ShiftState.OFF)
        logic.onPick(strip.slots.first { it?.text == "hello" }!!)
        editor.deliver()
        assertEquals("how ", editor.toString())
    }

    @Test
    fun aGlideAsksTheEngineOnlyWhenItHasAnswered() {
        val late = LateWork()
        val logic = InputLogic(editor, engine, { null }, late) { strip = it }.also { editor.logic = it }
        editor.opened()
        logic.start(prose, 0, 0)
        late.finish()
        val before = strip
        repeat(3) { logic.onGlideMove(path, ShiftState.OFF) }
        assertEquals(1, late.size)
        assertEquals(before, strip)
        late.answer()
        assertTrue(strip.slots.any { it?.text == "hello" })
        logic.onGlideMove(path, ShiftState.OFF)
        assertEquals(1, late.size)
        // The finger lifts before that answer: it is not worked out any more, and not shown after the word.
        val asked = engine.glidesAsked
        logic.onGlide(path, ShiftState.OFF)
        assertEquals("only the lifted glide is looked up", asked + 1, engine.glidesAsked)
        assertEquals("hello", editor.toString())
        val after = strip
        late.finish()
        assertEquals(after, strip)
    }

    @Test
    fun aWordTypedBeforeAGlideIsStillCorrected() {
        val late = LateWork()
        val logic = InputLogic(editor, engine, { null }, late) { strip = it }.also { editor.logic = it }
        editor.opened()
        logic.start(prose, 0, 0)
        late.finish()
        // The engine has not answered for "teh" when the next word is glided.
        for (c in "teh") logic.onText(c.toString(), 1f, 2f, false)
        logic.onGlideMove(path, ShiftState.OFF)
        logic.onGlide(path, ShiftState.OFF)
        assertEquals("the hello", editor.toString())
    }

    @Test
    fun aGlideAfterAWordGetsASpace() {
        start(existing = "hi")
        glide()
        assertEquals("hi hello", editor.toString())
        glide()
        assertEquals("hi hello hello", editor.toString())
        assertEquals(WordContext("hello", false), engine.lastGlideContext)
    }

    @Test
    fun aLetterAfterAGlideStartsANewWord() {
        start()
        glide()
        type("x")
        assertEquals("hello x", editor.toString())
    }

    @Test
    fun punctuationAfterAGlideAttaches() {
        start()
        glide()
        type(",")
        assertEquals("hello,", editor.toString())
    }

    @Test
    fun deleteTakesOneLetterOfAGlidedWord() {
        start(existing = "hi ")
        glide()
        assertEquals("hi hello", editor.toString())
        backspace()
        assertEquals("hi hell", editor.toString())
        assertTrue(logic.isComposing)
        // The word is being corrected now: a letter continues it.
        type("p")
        assertEquals("hi hellp", editor.toString())
    }

    @Test
    fun aGlideFollowsShiftAndPickingSwapsTheWord() {
        start()
        glide(ShiftState.ONCE)
        assertEquals("Hello", editor.toString())
        pick(strip.left)
        assertEquals("Help ", editor.toString().let { if (it.endsWith(" ")) it else "$it " })
    }

    @Test
    fun anEmojiEndsTheWordWhichIsLearned() {
        start()
        type("how hello")
        typeEmoji("😀")
        assertEquals("how hello😀", editor.toString())
        assertFalse(logic.isComposing)
        assertEquals("hello" to WordContext("how", false), engine.learned.last())
        // The next letters are a word of their own.
        type("you")
        assertEquals("how hello😀you", editor.toString())
        assertEquals(11 to 14, editor.composeFrom to editor.composeTo)
    }

    @Test
    fun anEmojiLeavesATypoAsTyped() {
        start()
        type("teh")
        typeEmoji("😀")
        assertEquals("teh😀", editor.toString())
        assertTrue(engine.learned.isEmpty())
    }

    @Test
    fun emojiInARowAfterASpace() {
        start()
        type("teh ")
        typeEmoji("❤️")
        typeEmoji("👍🏽")
        assertEquals("the ❤️👍🏽", editor.toString())
        assertEquals(Strip.EMPTY, strip)
        type(" ")
        assertEquals("the ❤️👍🏽 ", editor.toString())
    }

    @Test
    fun anEmojiAfterAGlidedWordGetsASpace() {
        start()
        glide()
        typeEmoji("😀")
        assertEquals("hello 😀", editor.toString())
    }

    @Test
    fun anEmojiInAPlainField() {
        start(prose.copy(compose = false, autocorrect = false, personal = false, learn = false))
        type("teh")
        typeEmoji("😀")
        assertEquals("teh😀", editor.toString())
        assertTrue(engine.learned.isEmpty())
    }

    @Test
    fun lettersAfterAnEmojiThatEndsInAMarkAreAWord() {
        // ❤️ and 1️⃣ end in marks, which are not part of the word that follows.
        for (text in listOf("❤️", "1️⃣", "👍🏽", "🏳️‍🌈")) {
            editor.text.setLength(0)
            start()
            typeEmoji(text)
            type("hello")
            assertEquals("${text}hello", editor.toString())
            assertEquals(text, text.length to text.length + 5, editor.composeFrom to editor.composeTo)
            type(" ")
            typeEmoji(text)
            type(" how ")
            assertEquals(text, "how" to WordContext.NONE, engine.learned.last())
        }
        assertEquals("", InputLogic.trailingWord("❤️"))
        assertEquals("hi", InputLogic.trailingWord("❤️hi"))
        assertEquals(WordContext.NONE, InputLogic.contextOf("❤️ "))
    }

    @Test
    fun anEmojiInTheStripTakesTheWordsPlace() {
        emoji["hello"] = "👋"
        start()
        type("how hello")
        assertEquals(Slot("👋", Slot.Role.EMOJI), strip.right)
        pick(strip.right)
        assertEquals("how 👋 ", editor.toString())
        assertFalse(logic.isComposing)
        assertEquals(listOf("how"), engine.learned.map { it.first })
        // Punctuation goes right after it.
        type("!")
        assertEquals("how 👋!", editor.toString())
    }

    @Test
    fun theEmojiGoesWithTheAutocorrection() {
        emoji["hello"] = "👋"
        start()
        type("helo")
        assertEquals(listOf("helo", "hello", "👋"), words())
        type(" ")
        assertEquals("hello ", editor.toString())
    }

    @Test
    fun aGlidedWordOffersItsEmoji() {
        emoji["hello"] = "👋"
        start()
        glide()
        assertEquals(listOf("help", "hello", "👋"), words())
    }

    @Test
    fun aFieldThatKeepsNoWordsStillGlides() {
        // An address bar, or a field that asks for no suggestions.
        start(prose.copy(autocorrect = false, learn = false))
        glide()
        assertEquals(listOf("help", "hello", "hell"), words())
        type(" ")
        glide()
        type(" ")
        assertEquals("hello hello ", editor.toString())
        assertTrue(engine.learned.isEmpty())
    }

    /** Types [text] into a field whose cursor reports arrive [lag] edits late. */
    private fun typedWithLag(lag: Int, text: String): String {
        val editor = FakeEditor()
        val logic = InputLogic(editor, FakeSuggester(), { null }) { }.also { editor.logic = it }
        editor.opened()
        logic.start(prose, 0, 0)
        val late = ArrayDeque<IntArray>()
        for (c in text) {
            if (c == ' ') logic.onSpace() else logic.onText(c.toString(), 1f, 2f, false)
            late.addAll(editor.takeReports())
            while (late.size > lag) editor.deliver(listOf(late.removeFirst()))
        }
        editor.deliver(late.toList())
        return editor.toString()
    }

    @Test
    fun aFieldThatReportsLateGetsTheSameText() {
        // A slow app: the report of a word's last letters comes when the next word has begun.
        for (lag in listOf(1, 2, 3, 6, 12)) {
            assertEquals("reports $lag edits late", "how are you there ", typedWithLag(lag, "how are you there "))
        }
    }

    /**
     * Plays [keys] into a new field: '<' is Delete, '/' Enter, '~' a glide, '^' a
     * tap on the strip's first word. [deliver] hands over the reports made so far.
     * With [work], the engine answers when [deliver] lets it.
     */
    private fun played(
        keys: String,
        behind: Boolean = false,
        work: Work = Work.Inline,
        deliver: (FakeEditor, MutableList<IntArray>) -> Unit,
    ): String {
        val editor = FakeEditor()
        var shown = Strip.EMPTY
        val logic = InputLogic(editor, FakeSuggester(), { null }, work) { shown = it }.also { editor.logic = it }
        editor.opened()
        logic.start(prose.copy(autoSpace = true, domainEndings = setOf("to", "we", "a")), 0, 0)
        val waiting = ArrayList<IntArray>()
        for (c in keys) {
            when (c) {
                ' ' -> logic.onSpace()
                '<' -> logic.onBackspace()
                '/' -> {
                    logic.onEnter(isAction = false)
                    editor.newline()
                }
                '~' -> logic.onGlide(path, ShiftState.OFF)
                // A glide that shows its words on the way.
                '≈' -> {
                    logic.onGlideMove(path, ShiftState.OFF)
                    logic.onGlideMove(path, ShiftState.OFF)
                    logic.onGlide(path, ShiftState.OFF)
                }
                // A glide given up.
                '×' -> {
                    logic.onGlideMove(path, ShiftState.OFF)
                    logic.onGlideCancel()
                }
                '^' -> {
                    // A tap is on what the strip shows: the engine's answer is there by then.
                    work.finish()
                    shown.slots.firstOrNull { it != null }?.let(logic::onPick)
                }
                else -> logic.onText(c.toString(), 1f, 2f, false)
            }
            waiting += editor.takeReports(behind)
            deliver(editor, waiting)
        }
        waiting += editor.takeReports()
        editor.deliver(waiting)
        work.finish()
        return editor.toString()
    }

    /** The shortest part of [keys] for which [a] and [b] still differ, with both results. */
    private fun shortest(keys: String, a: (String) -> String, b: (String) -> String): String {
        var best = keys
        var changed = true
        while (changed) {
            changed = false
            for (i in best.indices) {
                val shorter = best.removeRange(i, i + 1)
                if (a(shorter) != b(shorter)) {
                    best = shorter
                    changed = true
                    break
                }
            }
        }
        fun show(text: String) = text.replace("\n", "/")
        return "\"$best\" gives \"${show(a(best))}\" and \"${show(b(best))}\""
    }

    @Test
    fun lateReportsNeverChangeWhatIsTyped() {
        val seed = System.getenv("KEYBOARD_SEED")?.toLong() ?: 7L
        val rounds = System.getenv("KEYBOARD_ROUNDS")?.toInt() ?: 400
        val random = java.util.Random(seed)
        val alphabet = "tehoawyurdn   ,..<</~^≈×@"
        repeat(rounds) { round ->
            val keys = String(CharArray(8 + random.nextInt(40)) { alphabet[random.nextInt(alphabet.length)] })
            val inTime = { k: String ->
                played(k) { editor, waiting ->
                    editor.deliver(waiting)
                    waiting.clear()
                }
            }
            val onTime = inTime(keys)
            // What a glide shows on its way types nothing, and a glide given up is as if it had not been.
            assertEquals("round $round, keys \"$keys\", without what glides show", inTime(keys.replace('≈', '~').replace("×", "")), onTime)
            for (lag in listOf(1, 2, 3, 5, 9, 100)) {
                val behind = { k: String ->
                    played(k) { editor, waiting ->
                        while (waiting.size > lag) editor.deliver(listOf(waiting.removeAt(0)))
                    }
                }
                if (behind(keys) != onTime) {
                    throw AssertionError("round $round, reports $lag edits late: " + shortest(keys, inTime, behind))
                }
            }
            // A slow field: it acts on Enter and Delete key presses late, and reports late.
            for (lag in listOf(0, 2, 7)) {
                val slow = { k: String ->
                    played(k, behind = true) { editor, waiting ->
                        while (waiting.size > lag) editor.deliver(listOf(waiting.removeAt(0)))
                    }
                }
                if (slow(keys) != onTime) {
                    throw AssertionError("round $round, key presses late, reports $lag edits late: " + shortest(keys, inTime, slow))
                }
            }
            // The engine answers late: after the next key or two, or only when a space waits for it.
            for (pace in listOf(1, 2, 1000)) {
                var n = 0
                val late = LateWork()
                val slowEngine = { k: String ->
                    played(k, work = late) { editor, waiting ->
                        editor.deliver(waiting)
                        waiting.clear()
                        if (++n % pace == 0) late.answer()
                    }
                }
                if (slowEngine(keys) != onTime) {
                    throw AssertionError("round $round, the engine answers every $pace keys: " + shortest(keys, inTime, slowEngine))
                }
            }
            // A field that skips reports: only every third one arrives.
            var n = 0
            val skipping = played(keys) { editor, waiting ->
                if (++n % 3 == 0 && waiting.isNotEmpty()) {
                    editor.deliver(listOf(waiting.last()))
                    waiting.clear()
                }
            }
            assertEquals("round $round, keys \"$keys\", two of three reports skipped", onTime, skipping)
            // A field that says everything twice.
            val twice = played(keys) { editor, waiting ->
                editor.deliver(waiting.flatMap { listOf(it, it) })
                waiting.clear()
            }
            assertEquals("round $round, keys \"$keys\", every report twice", onTime, twice)
        }
    }

    @Test
    fun typingRightAfterEnterInASlowAppKeepsTheLineBreak() {
        start()
        type("how")
        logic.onEnter(isAction = false)
        editor.newline()
        val late = editor.takeReports()
        // The next word is under way before the field has reported the new line.
        logic.onText("a", null, null, false)
        logic.onText("r", null, null, false)
        editor.deliver(late + editor.takeReports())
        type("e ")
        assertEquals("how\nare ", editor.toString())
        assertEquals("asked once where the cursor is", 1, editor.asked)
    }

    @Test
    fun aSpaceWaitsForTheEnginesAnswer() {
        val late = LateWork()
        val logic = InputLogic(editor, engine, { null }, late) { strip = it }.also { editor.logic = it }
        editor.opened()
        logic.start(prose, 0, 0)
        late.finish()
        val before = strip
        for (c in "teh") logic.onText(c.toString(), 1f, 2f, false)
        // Nothing has come back from the engine yet: the strip is as it was.
        assertEquals(before, strip)
        assertEquals(3, late.size)
        logic.onSpace()
        assertEquals("the ", editor.toString())
    }

    @Test
    fun anAnswerForFewerLettersIsNotShown() {
        val late = LateWork()
        val logic = InputLogic(editor, engine, { null }, late) { strip = it }.also { editor.logic = it }
        editor.opened()
        logic.start(prose, 0, 0)
        late.finish()
        val before = strip
        logic.onText("t", 1f, 2f, false)
        logic.onText("e", 1f, 2f, false)
        // The answer for "t" comes when "te" is typed: it is not shown.
        late.answer()
        assertEquals(before, strip)
        late.answer()
        assertTrue(strip != before)
        assertTrue(strip.slots.filterNotNull().none { it.role == Slot.Role.PREDICTION })
    }

    @Test
    fun aLateAnswerDoesNotComeBackAfterTheWord() {
        val late = LateWork()
        val logic = InputLogic(editor, engine, { null }, late) { strip = it }.also { editor.logic = it }
        editor.opened()
        logic.start(prose.copy(compose = true), 0, 0)
        late.finish()
        logic.onText("h", 1f, 2f, false)
        logic.onText(".", 1f, 2f, false)
        val after = strip
        late.finish()
        assertEquals("h.", editor.toString())
        assertEquals(after, strip)
    }

    @Test
    fun typingDoesNotWaitForTheField() {
        start()
        type("how are you there. ")
        pick(strip.slots.firstOrNull { it != null })
        type("and then, ")
        // Once before the cursor and once after it, for the whole text.
        assertEquals(2, editor.reads)
        assertEquals(0, editor.asked)
    }

    @Test
    fun aFieldThatGaveItsTextIsNotAskedAtAll() {
        editor.text.append("Hello ")
        editor.cursor = 6
        editor.opened()
        logic.start(prose, 6, 6, "Hello ", "")
        type("how are you ")
        assertEquals("Hello how are you ", editor.toString())
        assertEquals(0, editor.reads)
    }

    @Test
    fun afterATapTheFieldIsReadAgain() {
        start()
        type("hello world ")
        val before = editor.reads
        editor.tap(5)
        type("s")
        assertEquals("hellos world ", editor.toString())
        assertTrue(editor.reads > before)
    }

    @Test
    fun aFieldThatReportsInTimeIsNeverAsked() {
        start()
        type("how are you")
        backspace()
        backspace()
        type("ou")
        logic.onEnter(isAction = false)
        editor.newline()
        editor.deliver()
        type("there ")
        assertEquals("how are you\nthere ", editor.toString())
        assertEquals(0, editor.asked)
    }

    @Test
    fun aFieldThatReportsOnlyItsCursorKeepsTheWord() {
        editor.cursorOnly = true
        start()
        type("how")
        assertTrue(logic.isComposing)
        type(" are")
        assertTrue(logic.isComposing)
        type(" ")
        assertEquals("how are ", editor.toString())
    }

    @Test
    fun aTapWhereTheCursorJustWasIsStillATap() {
        start()
        type("hello world ")
        editor.tap(5)
        type("x")
        assertEquals("hellox world ", editor.toString())
    }

    @Test
    fun aTapDuringLateReportsIsSeen() {
        start()
        type("hello ")
        logic.onText("w", null, null, false)
        logic.onText("o", null, null, false)
        val late = editor.takeReports()
        // The user taps after "hello" before the field has reported "wo".
        editor.deliver(late)
        editor.tap(5)
        type("s")
        assertEquals("hellos wo", editor.toString())
    }

    @Test
    fun aTapRightBehindTheLastWordIsATap() {
        start()
        type("hello world ")
        editor.tap(11)
        type("s")
        assertEquals("hello worlds ", editor.toString())
    }

    @Test
    fun noGlideInPlainFields() {
        start(prose.copy(compose = false, autocorrect = false))
        glide()
        assertEquals("", editor.toString())
    }

    @Test
    fun anEditingKeyLeavesTheWordAsTyped() {
        start()
        type("teh")
        logic.finishWord()
        assertEquals("teh", editor.toString())
        assertFalse(logic.isComposing)
        assertEquals(-1, editor.composeFrom)
        assertTrue(engine.learned.isEmpty())
    }

    @Test
    fun afterAFieldEndsItsRulesEndToo() {
        // A hardware keyboard may type into the next field before the keys
        // show: nothing is composed there, which could be a password.
        start(existing = "hello world")
        logic.finish()
        editor.tap(5)
        assertFalse(logic.isComposing)
        assertEquals(-1, editor.composeFrom)
    }

    @Test
    fun typingRightAfterAWordFinishesThatWord() {
        // "rec" was typed before (in another visit, or before a Delete):
        // the whole word is checked, never its second half alone.
        engine.fixes["eive"] = "I've"
        start(existing = "rec")
        type("eive ")
        assertEquals("receive ", editor.toString())
        assertEquals("receive", engine.learned.last().first)
    }

    @Test
    fun typingRightAfterAWordWhileTheCursorIsUnknown() {
        engine.fixes["eive"] = "I've"
        editor.text.append("rec")
        editor.cursor = 3
        logic.start(prose, -1, -1)
        type("eive ")
        assertEquals("receive ", editor.toString())
    }

    @Test
    fun typingInsideAWordTypesPlainly() {
        start(existing = "helo", cursor = 2)
        type("y")
        assertEquals("heylo", editor.toString())
        assertFalse(logic.isComposing)
    }

    @Test
    fun lateReportsDuringAHeldDeleteKeepTheRightLetters() {
        start()
        type("hello ")
        // Delete held down: each report arrives one repeat late.
        logic.onBackspace()
        var late = editor.takeReports()
        repeat(3) {
            logic.onBackspace()
            val now = editor.takeReports()
            editor.deliver(late)
            late = now
        }
        editor.deliver(late)
        assertEquals("he", editor.toString())
        type("y")
        assertEquals("hey", editor.toString())
    }

    private fun deleteWord() {
        logic.onDeleteWord()
        editor.deliver()
    }

    @Test
    fun heldDeleteTakesTheWordBeingTypedThenWholeWords() {
        start(existing = "one two ")
        type("thr")
        backspace()
        assertEquals("one two th", editor.toString())
        deleteWord()
        assertEquals("one two ", editor.toString())
        assertFalse(logic.isComposing)
        deleteWord()
        assertEquals("one ", editor.toString())
        deleteWord()
        assertEquals("", editor.toString())
        deleteWord()
        assertEquals("", editor.toString())
        type("x")
        assertEquals("x", editor.toString())
    }

    @Test
    fun heldDeleteAfterAnAutocorrection() {
        start()
        type("so teh ")
        assertEquals("so the ", editor.toString())
        deleteWord()
        assertEquals("so ", editor.toString())
        type("it")
        assertEquals("so it", editor.toString())
    }

    @Test
    fun wordsHeldDeleteTakes() {
        fun takes(before: String) = before.substring(before.length - InputLogic.lastWordLength(before))
        assertEquals("", takes(""))
        assertEquals("world", takes("hello world"))
        assertEquals("world  ", takes("hello world  "))
        assertEquals("\n", takes("hello\n"))
        assertEquals("  ", takes("hello\n  "))
        assertEquals("don't ", takes("I don't "))
        assertEquals("e-mail", takes("an e-mail"))
        assertEquals("-", takes("an e-"))
        assertEquals("abc123", takes("x abc123"))
        assertEquals("snake_case", takes("a snake_case"))
        assertEquals("!!! ", takes("wow!!! "))
        assertEquals("café", takes("un café"))
        assertEquals("cafe\u0301", takes("un cafe\u0301")) // e with a combining accent
        assertEquals("क्या", takes("यह क्या")) // a virama inside the word
        assertEquals("😀", takes("hi 😀"))
        assertEquals("👍🏽", takes("ok 👍🏽")) // with a skin tone
        assertEquals("❤️", takes("love ❤️")) // with a variation selector
        assertEquals("👨‍👩‍👧", takes("us 👨‍👩‍👧")) // joined
        assertEquals("😀😀", takes("ha😀😀"))
    }

    private val spaced = prose.copy(autoSpace = true)

    @Test
    fun punctuationAfterAWordGetsASpace() {
        start(spaced)
        type("hi,")
        assertEquals("hi, ", editor.toString())
        type("yes.")
        assertEquals("hi, yes. ", editor.toString())
        type(" ")
        assertEquals("a tap on Space adds no second space", "hi, yes. ", editor.toString())
        type("ok")
        assertEquals("hi, yes. ok", editor.toString())
    }

    @Test
    fun punctuationAtTheEndOfALineGetsASpace() {
        // More lines follow: the line break after the cursor is not a space.
        start(spaced, existing = "hi\nnext", cursor = 2)
        type(",")
        assertEquals("hi, \nnext", editor.toString())
        type("ok.")
        assertEquals("hi, ok. \nnext", editor.toString())
        logic.onEnter(isAction = false)
        editor.deliver()
        assertEquals("hi, ok.\nnext", editor.toString())
    }

    @Test
    fun aPickedWordAtTheEndOfALineGetsASpace() {
        start(spaced, existing = "\nnext", cursor = 0)
        type("hel")
        pick(strip.slots.first { it?.text == "hello" })
        assertEquals("hello \nnext", editor.toString())
    }

    @Test
    fun punctuationAfterASpaceAttachesAndGetsTheSpaceBack() {
        start(spaced)
        type("hi ,")
        assertEquals("hi, ", editor.toString())
        type("wait...")
        assertEquals("hi, wait... ", editor.toString())
    }

    private val periods = spaced.copy(doubleSpace = true)

    @Test
    fun twoSpacesAfterAWordMakeAPeriod() {
        start(periods)
        type("hi")
        logic.onSpace(1_000)
        logic.onSpace(1_300)
        editor.deliver()
        assertEquals("hi. ", editor.toString())
        type("ok")
        assertEquals("hi. ok", editor.toString())
    }

    @Test
    fun twoSpacesWithAPauseStayTwoSpaces() {
        start(periods)
        type("hi")
        logic.onSpace(1_000)
        logic.onSpace(3_000)
        editor.deliver()
        assertEquals("hi  ", editor.toString())
    }

    @Test
    fun deleteGivesTheTwoSpacesBack() {
        start(periods)
        type("hi")
        logic.onSpace(1_000)
        logic.onSpace(1_200)
        editor.deliver()
        backspace()
        assertEquals("hi  ", editor.toString())
        backspace()
        assertEquals("hi ", editor.toString())
    }

    @Test
    fun deleteGivesTheSpacesBackOnlyRightAfterThePeriod() {
        start(periods)
        type("hi")
        logic.onSpace(1_000)
        logic.onSpace(1_200)
        // A third space, then Delete twice: the period stays.
        logic.onSpace(1_400)
        editor.deliver()
        assertEquals("hi.  ", editor.toString())
        backspace()
        backspace()
        assertEquals("hi.", editor.toString())
        // A letter typed and deleted again in between: the same.
        editor.text.setLength(0)
        editor.cursor = 0
        start(periods)
        type("hi")
        logic.onSpace(1_000)
        logic.onSpace(1_200)
        type("a")
        backspace()
        backspace()
        assertEquals("hi.", editor.toString())
    }

    @Test
    fun twoWordsRunTogetherGetTheirSpaceAndDeleteTakesItBack() {
        start()
        type("inthe")
        // The strip offers the two words where the correction goes.
        assertTrue("$strip", words().contains("in the"))
        type(" ")
        assertEquals("in the ", editor.toString())
        // Two words are learned as two, the second after the first.
        assertEquals(listOf("in" to WordContext(null, true), "the" to WordContext("in", false)), engine.learned)
        backspace()
        assertEquals("inthe ", editor.toString())
        assertEquals(listOf("inthe"), engine.kept)
    }

    @Test
    fun theWordAfterTwoRunTogetherFollowsTheSecond() {
        start()
        type("inthe how ")
        assertEquals("in the how ", editor.toString())
        assertEquals(WordContext("the", false), engine.learned.last().second)
    }

    private val addresses = spaced.copy(domainEndings = Addresses.endings(listOf("en-US")))

    /** A new, empty field: what was typed, the word being typed included, goes. */
    private fun clearField() {
        logic.finish()
        editor.deliver()
        editor.text.setLength(0)
        editor.cursor = 0
        editor.composeFrom = -1
        editor.composeTo = -1
    }

    @Test
    fun anEmailAddressStaysWhole() {
        start(addresses)
        type("mail bob@gmail.com ")
        assertEquals("mail bob@gmail.com ", editor.toString())
    }

    @Test
    fun nothingInAnAddressIsCorrectedOrLearned() {
        start(addresses)
        type("mail helo@teh.com ")
        assertEquals("mail helo@teh.com ", editor.toString())
        assertEquals(listOf("mail"), engine.learned.map { it.first })
    }

    @Test
    fun theStripOffersNoCorrectionInsideAnAddress() {
        start(addresses)
        type("bob@teh")
        assertTrue(strip.slots.none { it?.role == Slot.Role.AUTOCORRECT })
    }

    @Test
    fun webAddressesStayWhole() {
        start(addresses)
        type("go to www.example.com ")
        assertEquals("go to www.example.com ", editor.toString())
        clearField()
        start(addresses)
        type("open https://example.org/a?b=c ")
        assertEquals("open https://example.org/a?b=c ", editor.toString())
    }

    @Test
    fun aDomainEndingJoinsTheWordBefore() {
        start(addresses)
        type("see example.")
        // The capital came with the automatic space: it goes too.
        logic.onText("C", 1f, 2f, autoShifted = true)
        editor.deliver()
        type("om/a.b ")
        assertEquals("see example.com/a.b ", editor.toString())
        assertTrue(engine.learned.none { it.first.equals("com", ignoreCase = true) })
    }

    @Test
    fun deleteRightAfterTheJoinPutsTheSpaceBack() {
        start(addresses)
        type("see example.")
        logic.onText("C", 1f, 2f, autoShifted = true)
        editor.deliver()
        type("om ")
        assertEquals("see example.com ", editor.toString())
        backspace()
        assertEquals("see example. Com ", editor.toString())
        assertTrue(engine.kept.isEmpty())
    }

    @Test
    fun anAtSignJoinsTheWordBefore() {
        start(addresses)
        type("mail mike.")
        logic.onText("J", 1f, 2f, autoShifted = true)
        editor.deliver()
        type("ones@gmail.com ")
        assertEquals("mail mike.jones@gmail.com ", editor.toString())
    }

    @Test
    fun aCapitalTheUserTypedStays() {
        start(addresses)
        type("see example.")
        logic.onText("C", 1f, 2f, autoShifted = false)
        editor.deliver()
        type("om ")
        assertEquals("see example.Com ", editor.toString())
    }

    @Test
    fun aGlidedEndingJoinsToo() {
        engine.glides = listOf("com")
        start(addresses)
        type("see example.")
        logic.onGlide(path, ShiftState.ONCE, autoShifted = true)
        editor.deliver()
        type(" ")
        assertEquals("see example.com ", editor.toString())
    }

    @Test
    fun otherWordsAfterAPeriodAreNotJoined() {
        start(addresses)
        type("it is fine.then ")
        assertEquals("it is fine. then ", editor.toString())
        // An ending the language uses as a word: Portuguese "com".
        clearField()
        start(spaced.copy(domainEndings = Addresses.endings(listOf("pt-BR"))))
        type("vou.com ele ")
        assertEquals("vou. com ele ", editor.toString())
        // A space the user typed: the next word is not part of the word before.
        clearField()
        start(addresses)
        type("example. com ")
        assertEquals("example. com ", editor.toString())
    }

    @Test
    fun punctuationThatEndsAnAddressGetsItsSpace() {
        start(addresses)
        type("bob@gmail.com,ok")
        assertEquals("bob@gmail.com, ok", editor.toString())
        clearField()
        start(addresses)
        type("bob@gmail.com?ok")
        assertEquals("bob@gmail.com? ok", editor.toString())
        // A period may go on with the address ("example.com.au"): it gets none.
        clearField()
        start(addresses)
        type("bob@gmail.com.au ")
        assertEquals("bob@gmail.com.au ", editor.toString())
    }

    @Test
    fun aMentionIsNoAddress() {
        start(addresses)
        type("thanks @john.ok")
        assertEquals("thanks @john. ok", editor.toString())
    }

    @Test
    fun theWordsBeforeGoToTheEngineForTheLanguage() {
        start()
        type("ich bin ")
        assertEquals(listOf("ich", "bin"), engine.lastPredictRecent)
        type("im")
        assertEquals(listOf("ich", "bin"), engine.lastRecent)
        // A glide gets them too.
        type(" ")
        logic.onGlide(path, ShiftState.OFF)
        assertEquals(listOf("ich", "bin", "im"), engine.lastGlideRecent)
    }

    @Test
    fun theWordsBeforeAreWordsOnly() {
        assertEquals(listOf("Hello", "my", "friend"), InputLogic.recentOf("Hello, my friend. "))
        assertEquals(listOf("see", "or", "it", "don't"), InputLogic.recentOf("see bob@example.com or 42 it (don't) "))
        assertEquals(emptyList<String>(), InputLogic.recentOf(""))
        // Eight at most, the last ones.
        assertEquals(listOf("c", "d", "e", "f", "g", "h", "i", "j"), InputLogic.recentOf("a b c d e f g h i j "))
        // A word the text before may have cut off at its start is left out.
        val long = "Abcdefgh " + "word ".repeat(11)
        assertEquals(64, long.length)
        assertTrue("Abcdefgh" !in InputLogic.recentOf(long))
        // The lines before count too: a greeting line and the text after it are one message.
        assertEquals(listOf("Hallo", "Anna", "wie", "geht's"), InputLogic.recentOf("Hallo Anna,\nwie geht's "))
    }

    @Test
    fun aDigitBehindLettersKeepsThemAsTyped() {
        start(prose)
        type("teh")
        logic.onText("3", null, null, autoShifted = false)
        editor.deliver()
        assertEquals("teh3", editor.toString())
        // A space still corrects.
        editor.text.setLength(0)
        editor.cursor = 0
        start(prose)
        type("teh")
        logic.onSpace()
        editor.deliver()
        assertEquals("the ", editor.toString())
    }

    @Test
    fun aPickedWordThenTwoSpacesMakeAPeriod() {
        start(periods)
        type("hel")
        pick(strip.slots.first { it?.text == "hello" })
        assertEquals("hello ", editor.toString())
        // The first tap adds no second space, the next one makes the period.
        logic.onSpace(1_000)
        logic.onSpace(1_250)
        editor.deliver()
        assertEquals("hello. ", editor.toString())
    }

    @Test
    fun noSecondPeriodAndNoneWithoutTheSetting() {
        start(periods)
        type("hi.")
        logic.onSpace(1_000)
        logic.onSpace(1_200)
        editor.deliver()
        assertEquals("hi.  ", editor.toString())
        editor.text.setLength(0)
        editor.cursor = 0
        start(spaced)
        type("hi")
        logic.onSpace(1_000)
        logic.onSpace(1_200)
        editor.deliver()
        assertEquals("hi  ", editor.toString())
    }

    @Test
    fun numbersAndSymbolsGetNoSpace() {
        start(spaced)
        type(":3.14 -")
        assertEquals(":3.14 -", editor.toString())
    }

    @Test
    fun withoutTheSettingPunctuationGetsNoSpace() {
        start()
        type("hi,")
        assertEquals("hi,", editor.toString())
    }

    @Test
    fun enterDropsASpaceThatCameByItself() {
        start(spaced)
        type("hi.")
        logic.onEnter(isAction = false)
        editor.deliver()
        assertEquals("hi.", editor.toString())
    }

    @Test
    fun undoingAnAutocorrectionKeepsTheSpace() {
        start(spaced)
        type("teh,")
        assertEquals("the, ", editor.toString())
        backspace()
        assertEquals("teh, ", editor.toString())
    }

    /** Voice typing hears [settled] and [open], and the field reports. */
    private fun hear(settled: String, open: String = ""): Boolean = logic.onVoice(settled, open).also { editor.deliver() }

    private fun speak() {
        logic.onVoiceStart()
        editor.deliver()
    }

    private fun stopSpeaking() {
        logic.onVoiceEnd()
        editor.deliver()
    }

    @Test
    fun spokenWordsShowAndChangeUntilTheyAreSettled() {
        start()
        speak()
        assertTrue(hear("", "I will"))
        assertEquals(0 to 6, editor.composeFrom to editor.composeTo)
        assertTrue(hear("", "I will scare"))
        assertTrue(hear("", "I will scarcely see"))
        assertTrue(hear("I will scarcely see", "much of"))
        assertEquals("I will scarcely see much of", editor.toString())
        // Only what may still change is marked as being typed.
        assertEquals(19 to 27, editor.composeFrom to editor.composeTo)
        assertTrue(hear("much of people."))
        assertEquals("I will scarcely see much of people.", editor.toString())
        assertEquals(-1, editor.composeFrom)
        stopSpeaking()
        assertFalse(logic.isSpeaking)
        // Typing goes on as after any text.
        type(" teh ")
        assertEquals("I will scarcely see much of people. the ", editor.toString())
    }

    @Test
    fun spokenTextGetsASpaceAfterAWord() {
        start()
        type("hello")
        speak()
        hear("", "there")
        assertEquals("hello there", editor.toString())
        hear("there, you.")
        stopSpeaking()
        speak()
        hear("How are you?")
        assertEquals("hello there, you. How are you?", editor.toString())
        stopSpeaking()
        type(" ")
        speak()
        hear("Fine.")
        assertEquals("hello there, you. How are you? Fine.", editor.toString())
    }

    @Test
    fun voiceTypingClosedMidwayLeavesWhatItWrote() {
        start(existing = "Say: ")
        speak()
        hear("One two", "three")
        stopSpeaking()
        assertEquals("Say: One two three", editor.toString())
        assertEquals(-1, editor.composeFrom)
        // A part that was on its way comes too late.
        assertFalse(hear("", "three four"))
        assertEquals("Say: One two three", editor.toString())
        assertFalse(logic.isComposing)
    }

    @Test
    fun nothingHeardWritesNothing() {
        start(existing = "Hi")
        speak()
        assertTrue(hear(""))
        stopSpeaking()
        assertEquals("Hi", editor.toString())
        type("!")
        assertEquals("Hi!", editor.toString())
    }

    @Test
    fun tappingElsewhereEndsVoiceTyping() {
        start(existing = "hello there")
        speak()
        hear("", "how are")
        editor.tap(5)
        assertFalse(logic.isSpeaking)
        assertFalse(hear("", "how are you"))
        assertEquals("hello there how are", editor.toString())
        assertEquals(-1, editor.composeFrom)
    }

    @Test
    fun tappingElsewhereBeforeTheFirstWordEndsItToo() {
        start(existing = "hello there")
        speak()
        editor.tap(5)
        assertFalse(logic.isSpeaking)
        assertFalse(hear("", "how"))
        assertEquals("hello there", editor.toString())
    }

    @Test
    fun aMessageSentWhileSpeakingIsNotWrittenAgain() {
        start()
        speak()
        hear("On my way.", "See")
        // The app sends the text and empties the field.
        editor.text.setLength(0)
        editor.composeFrom = -1
        editor.composeTo = -1
        editor.tap(0)
        assertFalse(hear("", "See you"))
        assertEquals("", editor.toString())
    }

    /** The app starts the field anew, as some do after every change: the word being typed is let go first. */
    private fun restart(policy: InputPolicy = prose) {
        editor.finishComposingText()
        editor.deliver()
        editor.opened()
        logic.start(InputPolicy.PLAIN, editor.cursor, editor.cursor)
        logic.start(policy, editor.cursor, editor.cursor)
    }

    @Test
    fun aFieldThatStartsAnewAfterEveryChangeHasTheTextOnce() {
        for (policy in listOf(prose, InputPolicy.PLAIN)) {
            editor.text.setLength(0)
            start(policy, existing = "Well")
            speak()
            for ((settled, open) in listOf("" to "I", "" to "I will", "I will" to "scarcely", "" to "scarcely see", "scarcely see." to "")) {
                assertTrue(logic.isSpeaking)
                assertTrue(hear(settled, open))
                restart(policy)
            }
            assertEquals("Well I will scarcely see.", editor.toString())
            stopSpeaking()
        }
    }

    @Test
    fun aFieldThatLetsGoOfTheTextKeepsGettingIt() {
        start(existing = "Well")
        speak()
        hear("", "I will")
        editor.finishComposingText()
        editor.deliver()
        assertTrue(logic.isSpeaking)
        assertTrue(hear("", "I will scarcely"))
        assertTrue(hear("I will scarcely", "see"))
        assertEquals("Well I will scarcely see", editor.toString())
    }

    /** The user goes from one field of a web page to another with [text] in it: the keyboard is told that its field starts anew. */
    private fun otherField(text: String) {
        editor.text.setLength(0)
        editor.text.append(text)
        editor.cursor = text.length
        editor.composeFrom = -1
        editor.composeTo = -1
        restart()
    }

    @Test
    fun anotherFieldGetsNoneOfIt() {
        val soFar = listOf(emptyList(), listOf("" to "one two"), listOf("One two." to ""), listOf("One two." to "three", "" to "three four"))
        for (first in listOf("", "Hi. ")) for (other in listOf("", "subject", "Hi Ann. ")) for (parts in soFar) {
            val case = "from '$first' to '$other' after $parts"
            editor.text.setLength(0)
            start(existing = first)
            speak()
            for ((settled, open) in parts) assertTrue(case, hear(settled, open))
            otherField(other)
            assertFalse(case, logic.keepsVoice())
            assertFalse(case, hear("", "one two three"))
            assertEquals(case, other, editor.toString())
            // Nor if more words come before the keyboard has checked the field.
            otherField(first)
            speak()
            for ((settled, open) in parts) assertTrue(case, hear(settled, open))
            otherField(other)
            assertFalse(case, hear("One two three."))
            assertEquals(case, other, editor.toString())
            assertFalse(case, logic.isSpeaking)
            logic.finish()
        }
    }

    @Test
    fun wordsLostWhenTheFieldStartsAnewComeAgain() {
        editor.closesOnCommit = true
        start(existing = "Well")
        speak()
        hear("", "I will")
        // The settled words arrive, the others do not.
        hear("I will scarcely", "see much")
        assertEquals("Well I will scarcely", editor.toString())
        restart()
        assertTrue(logic.keepsVoice())
        assertTrue(hear("", "see much of"))
        assertEquals("Well I will scarcely see much of", editor.toString())
        hear("see much of people.")
        assertEquals("Well I will scarcely see much of people.", editor.toString())
    }

    @Test
    fun wordsAfterTheCursorAreNotWrittenTwice() {
        start(existing = "Well")
        speak()
        hear("I will", "see much")
        // The field starts anew with its cursor before the words that could still change.
        editor.cursor = 11
        restart()
        assertFalse(logic.keepsVoice())
        assertFalse(hear("", "see much of"))
        assertEquals("Well I will see much", editor.toString())
    }

    @Test
    fun aFieldIsKnownAgainByItsText() {
        for (first in listOf("", "Hi. ", "Well")) {
            editor.text.setLength(0)
            start(existing = first)
            speak()
            if (first.isNotEmpty()) {
                restart()
                assertTrue(first, logic.keepsVoice())
            }
            hear("One two.", "three")
            restart()
            assertTrue(first, logic.keepsVoice())
            hear("three four.")
            restart()
            assertTrue(first, logic.keepsVoice())
            assertEquals("$first One two. three four.".replace("  ", " ").trim(), editor.toString())
            stopSpeaking()
        }
    }

    @Test
    fun tappingElsewhereAfterTheFieldStartedAnewEndsIt() {
        start(existing = "hello there")
        speak()
        restart()
        assertTrue(logic.isSpeaking)
        editor.tap(5)
        assertFalse(logic.isSpeaking)
        assertFalse(hear("", "how are"))
        assertEquals("hello there", editor.toString())
    }

    @Test
    fun aFieldThatSaysLateWhereItsCursorIsKeepsTheVoice() {
        start(existing = "Well")
        speak()
        hear("", "I will")
        editor.finishComposingText()
        editor.deliver()
        editor.opened()
        // The values it starts with are from before the last change.
        logic.start(InputPolicy.PLAIN, 6, 6)
        logic.start(prose, 6, 6)
        logic.onSelectionUpdate(editor.cursor, editor.cursor, -1, -1)
        assertTrue(logic.keepsVoice())
        assertTrue(hear("", "I will scarcely"))
        assertEquals("Well I will scarcely", editor.toString())
    }

    /** The phone is turned: the same field starts anew, with the word in it still marked as being typed. */
    private fun turn(policy: InputPolicy = prose) {
        editor.opened()
        logic.start(InputPolicy.PLAIN, editor.cursor, editor.cursor)
        logic.start(policy, editor.cursor, editor.cursor)
        editor.deliver()
    }

    @Test
    fun turningThePhoneLeavesTheTextAsItIs() {
        for (policy in listOf(prose, InputPolicy.PLAIN)) for (next in listOf(" ", "x", "!")) {
            editor.text.setLength(0)
            start()
            type("hello")
            turn(policy)
            type(next)
            assertTrue(editor.toString(), editor.toString().startsWith("hello$next"))
            logic.finish()
            editor.deliver()
        }
        editor.text.setLength(0)
        editor.cursor = 0
        start()
        speak()
        hear("", "one two")
        turn()
        assertTrue(logic.keepsVoice())
        assertTrue(hear("", "one two three"))
        assertEquals("one two three", editor.toString())
        turn()
        stopSpeaking()
        assertEquals(-1, editor.composeFrom)
        type("s")
        assertEquals("one two threes", editor.toString())
    }

    @Test
    fun incognitoSwitchedWhileSpeakingChangesNothing() {
        start()
        speak()
        hear("", "one two")
        logic.updatePolicy(prose.copy(personal = false, learn = false))
        assertEquals(Strip.EMPTY, strip)
        assertTrue(hear("one two", "three"))
        assertEquals("one two three", editor.toString())
    }

    @Test
    fun spokenTextInFieldsThatSayLittle() {
        // Only the cursor is reported.
        editor.cursorOnly = true
        start()
        speak()
        for (open in listOf("one", "one two", "one two three")) assertTrue(hear("", open))
        assertTrue(hear("one two three."))
        assertEquals("one two three.", editor.toString())
        stopSpeaking()

        // Nothing is known of the cursor at the start, and the field is not asked.
        editor.text.setLength(0)
        editor.cursor = 0
        editor.cursorOnly = false
        logic.start(InputPolicy.PLAIN, -1, -1)
        speak()
        for (open in listOf("one", "one two")) assertTrue(hear("", open))
        assertTrue(hear("one two", "three"))
        assertTrue(hear("three."))
        assertEquals("one two three.", editor.toString())
    }

    @Test
    fun spokenTextInTheKeyboardsOwnSetupScreen() {
        editor.immediate = true
        start()
        speak()
        assertTrue(hear("", "one"))
        assertTrue(hear("one two", "three"))
        assertTrue(hear("three four."))
        assertEquals("one two three four.", editor.toString())
    }

    @Test
    fun lateReportsNeverChangeWhatIsSpoken() {
        val random = java.util.Random(System.getenv("KEYBOARD_SEED")?.toLong() ?: 7L)
        repeat(System.getenv("KEYBOARD_ROUNDS")?.toInt() ?: 300) { round ->
            val editor = FakeEditor().apply { cursorOnly = round % 5 == 0 }
            val logic = InputLogic(editor, FakeSuggester(), { null }) { }.also { editor.logic = it }
            val before = if (random.nextBoolean()) "Hi. " else ""
            editor.text.append(before)
            editor.cursor = before.length
            editor.opened()
            logic.start(prose, before.length, before.length)
            logic.onVoiceStart()
            val waiting = ArrayList<IntArray>()
            val said = StringBuilder()
            var open = ""
            for (i in 0 until 4 + random.nextInt(25)) {
                // One more word, and now and then all of them settled.
                open = "$open w$i".trim()
                val settled = if (random.nextInt(4) == 0) open.also { open = "" } else ""
                if (settled.isNotEmpty()) said.append(if (said.isEmpty()) "" else " ").append(settled)
                assertTrue("round $round", logic.onVoice(settled, open))
                waiting += editor.takeReports()
                while (waiting.isNotEmpty() && random.nextInt(3) > 0) editor.deliver(listOf(waiting.removeAt(0)))
            }
            editor.deliver(waiting)
            logic.onVoiceEnd()
            assertEquals("round $round", before + "$said $open".trim(), editor.toString())
        }
    }

    @Test
    fun contextOfText() {
        assertEquals(WordContext(null, true), InputLogic.contextOf(""))
        assertEquals(WordContext(null, true), InputLogic.contextOf("Hi. "))
        assertEquals(WordContext(null, true), InputLogic.contextOf("Hi\n"))
        assertEquals(WordContext("there", false), InputLogic.contextOf("hello there "))
        assertEquals(WordContext("don't", false), InputLogic.contextOf("I don't "))
        assertEquals(WordContext.NONE, InputLogic.contextOf("hello"))
        assertEquals(WordContext.NONE, InputLogic.contextOf("(3) "))
        assertEquals("hello", InputLogic.trailingWord("say hello"))
        assertEquals("e-mail", InputLogic.trailingWord("an e-mail"))
        assertEquals("", InputLogic.trailingWord("an e-"))
    }

    @Test
    fun wordTextInAnyScript() {
        assertTrue(InputLogic.isWordText("a"))
        assertTrue(InputLogic.isWordText("é"))
        assertTrue(InputLogic.isWordText("क"))
        assertTrue(InputLogic.isWordText("ि")) // a Devanagari vowel sign
        assertTrue(InputLogic.isWordText("ש"))
        assertFalse(InputLogic.isWordText("1"))
        assertFalse(InputLogic.isWordText("."))
        assertFalse(InputLogic.isWordText(""))
        assertFalse(InputLogic.isWordText("😀")) // an emoji
    }
}
