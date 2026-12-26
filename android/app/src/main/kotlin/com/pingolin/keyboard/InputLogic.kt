// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import java.util.Locale

/** What a field allows, decided when it gains focus. */
data class InputPolicy(
    /** Type words as composing text, with suggestions and predictions. */
    val compose: Boolean,
    /** A space may replace the typed word with its autocorrection. */
    val autocorrect: Boolean,
    /**
     * Use and add to what the keyboard knows of the user: learned words, next
     * words, undone corrections. Never in incognito (the field's or the
     * user's), in passwords, or before the first unlock.
     */
    val personal: Boolean,
    /** Learn the words typed here, on the phone: [personal], the user's setting and the field allow it. */
    val learn: Boolean,
    /** Punctuation that belongs right after a word: the space before it goes. */
    val attaching: String = ".,!?:;",
    /** A space follows punctuation typed right after a word, and a picked word. */
    val autoSpace: Boolean = false,
    /** Two spaces after a word make a period and a space. */
    val doubleSpace: Boolean = false,
    /** Domain endings that join the word before them across an automatic ". " ([Addresses.endings]). */
    val domainEndings: Set<String> = emptySet(),
) {
    companion object {
        val PLAIN = InputPolicy(compose = false, autocorrect = false, personal = false, learn = false)
    }
}

/**
 * Turns key presses into edits: the word being typed is composing text with
 * suggestions; a space or punctuation commits it, autocorrected if the engine
 * says so; Delete right after an autocorrection puts back what was typed.
 * After a word, the strip shows the words that may come next. Moving the
 * cursor to the end of a word, or deleting the space after one, makes it the
 * word being typed again, so a suggestion can replace it. E-mail and web
 * addresses typed in ordinary text stay whole ([Addresses]).
 *
 * Positions are UTF-16 offsets, as Android reports them. The field reports
 * the cursor some time after each edit, and a slow app much later, when
 * more edits have been made. Each edit's outcome is remembered until the
 * field reports it; a report that is none of them means the user moved the
 * cursor, and the word being typed is left as it is.
 */
class InputLogic(
    textField: TextField,
    private val suggester: WordSuggester,
    /** The emoji a word stands for, if any. */
    private val emojiFor: (String) -> String? = { null },
    /** Where suggestions are looked up: off the main thread in the app. */
    private val work: Work = Work.Inline,
    private val onStrip: (Strip) -> Unit,
) {
    /** The field, with the keyboard's own copy of the text around the cursor. */
    private val field = TextCache(textField)
    private var policy = InputPolicy.PLAIN
    private val composing = StringBuilder()
    private val keys = ArrayList<TypedKey>()
    private var sentenceStart = false
    private var context = WordContext.NONE

    /** The words before the one being typed ([recentOf]): the engine reads the language being typed from them. */
    private var recent: List<String> = emptyList()
    /** The engine's answer for the word being typed; null until it has come. */
    private var suggestions: WordSuggestions? = null

    /** The last question put to the engine for the strip: an answer to an earlier one is dropped. */
    @Volatile
    private var asked: Any? = null

    /** What the strip shows. */
    private var shown = Strip.EMPTY

    /** The word being typed was already in the field: a space keeps it as it is. */
    private var resumed = false

    /** The word being typed came from a glide: the next glide or letter starts a new word. */
    private var glided = false

    /** What the predictions on the strip follow. */
    private var predictionContext = WordContext.NONE

    /** The last autocorrection, until the next key. */
    private var undo: Undo? = null

    /** The space just typed after a word: attaching punctuation replaces it. */
    private var weakSpace = false

    /** That space came by itself (after punctuation or a picked word): a tap on Space adds no second one. */
    private var autoSpaced = false

    /** When Space was last tapped after a word, for the period two taps make. */
    private var spaceAt = NEVER

    /** The period that two spaces just made: Delete gives the spaces back. */
    private var periodFromSpaces = false

    /** Where the automatic space after a word and its period is, or [UNKNOWN]. */
    private var periodSpace = UNKNOWN

    /**
     * The word being typed starts right after that space, and [autoCapital]:
     * its first letter is a capital because of it. An "@" or a domain ending
     * after it shows that the two words are one address.
     */
    private var afterPeriod = false
    private var autoCapital = false

    private var cursor = UNKNOWN
    private var composeStart = UNKNOWN

    /** The text being typed is [voiceSpace] and what voice typing hears. */
    private var speaking = false
    private var voiceSpace = ""

    /** The text just before the words that may still change: what was there already, then what voice typing settled. */
    private var voiceBefore = ""

    /** The field started anew while the user spoke: the words that could still change, to be taken up again. */
    private var voiceLeft: String? = null

    /**
     * What the field will report for the edits it has not reported yet, oldest
     * first: the cursor, then where the word being typed starts and ends (-1
     * without one).
     */
    private val expected = ArrayDeque<IntArray>()

    /** The state the field last reported. */
    private var reported: IntArray? = null

    /** The field did not say where its cursor is: it is not asked again until it reports. */
    private var unlocatable = false

    /** The field has reported where the word being typed is: a report without one means there is none. */
    private var reportsWord = false

    /** A key press went to the field and it has not reported what came of it. */
    private var settling = false

    /** A report was not of the keyboard's own edits: the cursor moved, or the text changed. */
    private var moved = false

    /**
     * A glide still under the finger: the question its last part asked the
     * engine, null when there is none. Its words show in the strip in place
     * of [shown]; nothing is typed before the finger lifts.
     */
    @Volatile
    private var glideAsked: Any? = null

    /** An answer about the glide under the finger is on its way: its next part waits for it. */
    private var glideBusy = false

    /**
     * Cursor reports that arrived during an edit. An editor in the keyboard's
     * own process (its setup screen) reports synchronously, in the middle of
     * the edit; they are handled once the edit is done, like any late report.
     */
    private var depth = 0
    private val pending = ArrayDeque<IntArray>()

    /**
     * What Delete right after an edit puts back. [kept]: the typed word is
     * remembered as wanted (an autocorrection was undone), not for an address
     * that was joined up.
     */
    private data class Undo(val typed: String, val committed: String, val separator: String, val kept: Boolean = true)

    val isComposing: Boolean get() = composing.isNotEmpty()

    /** Voice typing has its place in the field, or can find it again. */
    val isSpeaking: Boolean get() = speaking || voiceLeft != null

    /**
     * A field opens. [before] and [after] are the text around its cursor, if
     * the field gave it with its start (it then is not asked). Text before
     * that is shorter than the cursor's place, and short of what was asked
     * for, is not all there is: the field is asked instead.
     */
    fun start(policy: InputPolicy, selStart: Int, selEnd: Int, before: CharSequence? = null, after: CharSequence? = null) = edit {
        pending.clear()
        if (speaking) voiceLeft = composing.toString()
        speaking = false
        // The same field can start anew with the word still marked as being
        // typed, as when the phone is turned: the next edit would replace it.
        if (composing.isNotEmpty()) field.finishComposingText()
        clearWord()
        resetSpaces()
        field.reset()
        if (selStart >= 0 && selStart == selEnd) {
            field.seed(before?.takeIf { it.length >= minOf(selStart, TextCache.KEEP) }, after)
        }
        this.policy = policy
        glideAsked = null
        expected.clear()
        reported = null
        unlocatable = false
        reportsWord = false
        settling = false
        moved = false
        cursor = UNKNOWN
        if (selStart >= 0 && selStart == selEnd) sync(selStart)
        if (policy.compose && cursor != UNKNOWN && field.textAfterCursor(1).isNullOrEmpty()) {
            showPredictions()
        } else {
            show(Strip.EMPTY)
        }
    }

    /**
     * The keys open again in the field they were closed in. Android hands over
     * the field's start values from when it got focus, and what was typed
     * since made them old (an email body that was empty then): the cursor is
     * asked of the field, and the text before it is read from the field.
     */
    fun resume(policy: InputPolicy) = edit {
        start(policy, UNKNOWN, UNKNOWN)
        if (!policy.compose) return@edit
        val position = field.cursor()
        if (position == null) {
            unlocatable = true
            return@edit
        }
        sync(position)
        if (field.textAfterCursor(1).isNullOrEmpty()) showPredictions()
    }

    fun finish() = edit {
        speaking = false
        voiceLeft = null
        if (composing.isNotEmpty()) field.finishComposingText()
        clearWord()
        expect()
        resetSpaces()
        // A hardware keyboard may type on: the copy of the text is no longer kept.
        field.forget()
        policy = InputPolicy.PLAIN
        show(Strip.EMPTY)
    }

    /**
     * A glide over the keys: the best word becomes the word being typed, the
     * others go to the strip. What was being typed is committed first, and a
     * space goes before the new word after another word. [shift]: the case.
     */
    fun onGlide(points: List<GlidePoint>, shift: ShiftState, autoShifted: Boolean = false) = type {
        if (!policy.compose || points.size < 2) return@type
        // The glide is looked up here and now, after what the engine still has to answer.
        work.finish()
        if (composing.isNotEmpty()) commitWord(" ", autocorrect = true)
        val before = field.textBeforeCursor(1)
        if (before?.lastOrNull()?.let(::isWordChar) == true) {
            field.commitText(" ")
            advance(1)
        }
        val follows = followsPeriod()
        resetSpaces()
        // What may follow the word before is not shown: the glide's words are.
        asked = null
        val text = field.textBeforeCursor(CONTEXT) ?: ""
        val wordContext = contextOf(text)
        val words = suggester.glide(points, wordContext, policy.personal, recentOf(text)).map { cased(it, shift) }.distinct()
        val word = words.firstOrNull() ?: return@type
        composeStart = cursor
        context = wordContext
        recent = recentOf(text)
        sentenceStart = wordContext.sentenceStart
        composing.append(word)
        var i = 0
        while (i < word.length) {
            val n = Character.charCount(word.codePointAt(i))
            keys += TypedKey(word.substring(i, i + n), null, null)
            i += n
        }
        glided = true
        afterPeriod = follows
        autoCapital = autoShifted && shift == ShiftState.ONCE
        field.setComposingText(word)
        afterCompose()
        val result = WordSuggestions(word, typedIsWord = true, autocorrect = null, candidates = words.drop(1))
        suggestions = result
        show(Strip.arrange(word, result, applyAutocorrect = false, emojiFor = emojiFor, own = ownOf(words, policy.personal)))
    }

    /**
     * The finger is still gliding: the words its path gives so far show in the
     * strip. The engine is asked on its own thread, and not again before it
     * has answered; the field is not asked anything.
     */
    fun onGlideMove(points: List<GlidePoint>, shift: ShiftState) {
        if (!policy.compose || points.size < 2 || glideBusy) return
        val text = glideText()
        val wordContext = text?.let(::contextOf) ?: WordContext.NONE
        val words = text?.let(::recentOf).orEmpty()
        val personal = policy.personal
        val question = Any()
        glideAsked = question
        glideBusy = true
        work.run({ if (glideAsked === question) suggester.glide(points, wordContext, personal, words) else emptyList() }) { found ->
            glideBusy = false
            val words = found.map { cased(it, shift) }.distinct()
            val word = words.firstOrNull()
            if (glideAsked === question && word != null) {
                val result = WordSuggestions(word, typedIsWord = true, autocorrect = null, candidates = words.drop(1))
                onStrip(Strip.arrange(word, result, applyAutocorrect = false, emojiFor = emojiFor))
            }
        }
    }

    /** The glide under the finger ended, with or without a word: the strip shows its own again. */
    fun onGlideCancel() {
        if (glideAsked == null) return
        glideAsked = null
        onStrip(shown)
    }

    /**
     * What the word of a glide follows, as far as the keyboard knows the text
     * without asking: after a word the glide puts a space first.
     */
    private fun glideText(): String? {
        val before = field.known(CONTEXT) ?: return null
        return if (before.lastOrNull()?.let(::isWordChar) == true) "$before " else before
    }

    private fun cased(word: String, shift: ShiftState): String = when (shift) {
        ShiftState.OFF -> word
        ShiftState.LOCKED -> word.uppercase()
        else -> word.replaceFirstChar { it.uppercase() }
    }

    /** Pastes [text] from the clipboard history; the word being typed stays as typed. */
    fun onPaste(text: String) = type {
        if (composing.isNotEmpty()) {
            field.finishComposingText()
            clearWord()
            expect()
        }
        resetSpaces()
        field.commitText(text)
        advance(text.length)
        show(Strip.EMPTY)
    }

    /** Voice typing begins: what was being typed stays, and the spoken text goes after it. */
    fun onVoiceStart() = type {
        finishText()
        resetSpaces()
        voiceBefore = field.textBeforeCursor(VOICE_CONTEXT) ?: ""
        voiceSpace = if (voiceBefore.isEmpty() || voiceBefore.last().isWhitespace()) "" else " "
        composeStart = cursor
        speaking = true
        voiceLeft = null
        show(Strip.EMPTY)
    }

    /**
     * Writes what voice typing heard. [settled] stays. [open] is shown as the
     * text being typed; the next call replaces it. False when the user or the
     * app went on elsewhere: then nothing more is to be written.
     */
    fun onVoice(settled: String, open: String): Boolean {
        type {
            if (voiceLeft != null) takeUp()
            if (!speaking) return@type
            if (composing.isEmpty()) composeStart = cursor
            field.beginBatchEdit()
            if (settled.isNotEmpty()) {
                val text = voiceSpace + settled
                field.commitText(text)
                composing.setLength(0)
                voiceBefore = (voiceBefore + text).takeLast(VOICE_CONTEXT)
                voiceSpace = " "
                if (composeStart != UNKNOWN) composeStart += text.length
                afterCompose()
            }
            if (open.isNotEmpty() || composing.isNotEmpty()) {
                composing.setLength(0)
                if (open.isNotEmpty()) composing.append(voiceSpace).append(open)
                field.setComposingText(composing.toString())
            }
            field.endBatchEdit()
            afterCompose()
        }
        return speaking
    }

    /** Voice typing is over: what it wrote stays. */
    fun onVoiceEnd() = edit {
        voiceLeft = null
        if (!speaking) return@edit
        speaking = false
        finishText()
        clearWord()
    }

    /** What is being typed stays as it is. */
    private fun finishText() {
        if (composing.isEmpty()) return
        field.finishComposingText()
        clearWord()
        expect()
    }

    /**
     * After the start of a field: whether voice typing goes on in it. Some
     * apps start the field anew after every change of its text, and a web page
     * moves between its fields in the same way.
     */
    fun keepsVoice(): Boolean {
        type { if (!isVoiceField()) voiceLeft = null }
        return isSpeaking
    }

    /**
     * Whether the user speaks into this field, which started anew: the text
     * before its cursor is what voice typing left there. Without any text,
     * nothing tells two fields apart.
     */
    private fun isVoiceField(): Boolean {
        val left = voiceLeft ?: return false
        if (cursor == UNKNOWN) return false
        val known = voiceBefore + left
        val before = field.fresh(known.length) ?: return false
        if (before == known) return known.isNotEmpty()
        // An app that starts its field anew in the middle of an edit loses the
        // rest: the words that could still change, which come again.
        if (voiceBefore.isEmpty() || !before.endsWith(voiceBefore) || field.textAfterCursor(left.length) == left) return false
        voiceLeft = ""
        return true
    }

    /** The field started anew: the words left in it that could still change become the text being typed. */
    private fun takeUp() {
        val left = if (isVoiceField()) voiceLeft else null
        voiceLeft = null
        if (left == null) return
        composeStart = cursor - left.length
        if (left.isNotEmpty()) field.setComposingRegion(composeStart, cursor)
        composing.append(left)
        speaking = true
        expect()
    }

    /** An emoji from the panel or its search: it ends the word being typed, as typed. */
    fun onEmoji(text: String) = type {
        if (composing.isNotEmpty()) commitWord(if (glided) " " else "", autocorrect = false)
        resetSpaces()
        field.commitText(text)
        advance(text.length)
        show(Strip.EMPTY)
    }

    /** Before an editing key: the word being typed stays as typed. */
    fun finishWord() = edit {
        if (composing.isNotEmpty()) {
            field.finishComposingText()
            clearWord()
            expect()
        }
        resetSpaces()
        show(Strip.EMPTY)
    }

    /** The user chose to forget a word learned from their typing: the strip asks the engine again. */
    fun onForget(word: String) = edit {
        suggester.forget(word)
        if (composing.isNotEmpty()) refresh() else showPredictions()
    }

    /** The same field with other rules (the language or incognito changed). */
    fun updatePolicy(policy: InputPolicy) = edit {
        this.policy = policy
        // The strip has no words while the user speaks.
        if (speaking) return@edit
        if (composing.isNotEmpty()) refresh() else showPredictions()
    }

    /** A key typed [text]. [x] and [y] are where it was touched, if known. */
    fun onText(text: String, x: Float?, y: Float?, autoShifted: Boolean) = type {
        // A letter after a glided word starts the next word.
        if (glided && isWordText(text)) commitWord(" ", autocorrect = false)
        val continues = composing.isNotEmpty() && isConnector(text)
        if (!policy.compose || !(isWordText(text) || continues)) {
            separator(text)
            return@type
        }
        if (composing.isEmpty()) {
            if (field.textBeforeCursor(1)?.lastOrNull()?.let(::isWordChar) == true) {
                // Right after a word, the word grows, so it is checked whole.
                // Inside a word, or before the cursor is known, typed as it is.
                resume()
                if (composing.isEmpty()) {
                    field.commitText(text)
                    advance(text.length)
                    resetSpaces()
                    show(Strip.EMPTY)
                    return@type
                }
            } else {
                startWord(autoShifted)
            }
        }
        composing.append(text)
        keys += TypedKey(text, x, y)
        resumed = false
        field.setComposingText(composing.toString())
        afterCompose()
        refresh()
    }

    /** Space was tapped at [now] (milliseconds on any clock). */
    fun onSpace(now: Long = NEVER) = type {
        if (composing.isNotEmpty()) {
            commitWord(" ", autocorrect = true)
            spaceAt = now
            return@type
        }
        if (autoSpaced && field.textBeforeCursor(1) == " ") {
            // The space is there already. The user meant it: what follows is no part of an address before it.
            autoSpaced = false
            spaceAt = now
            periodSpace = UNKNOWN
            showPredictions()
            return@type
        }
        if (endsSentence(now)) {
            field.beginBatchEdit()
            field.deleteBeforeCursor(1)
            field.commitText(". ")
            field.endBatchEdit()
            advance(1)
            resetSpaces()
            periodFromSpaces = true
            showPredictions()
            return@type
        }
        field.commitText(" ")
        advance(1)
        resetSpaces()
        showPredictions()
    }

    /**
     * Whether this tap on Space is the second in a row after a word: the two
     * make a period. Not after a pause, which is two spaces meant as such.
     */
    private fun endsSentence(now: Long): Boolean {
        if (!policy.doubleSpace || !weakSpace || spaceAt == NEVER || now == NEVER || now - spaceAt > DOUBLE_SPACE_MS) return false
        val tail = field.textBeforeCursor(2) ?: return false
        return tail.length == 2 && tail[1] == ' ' && (isWordChar(tail[0]) || tail[0] in CLOSING)
    }

    fun onBackspace() = type { backspace() }

    private fun backspace() {
        if (periodFromSpaces && composing.isEmpty() && field.textBeforeCursor(2) == ". ") {
            // The period was two spaces: they come back.
            field.beginBatchEdit()
            field.deleteBeforeCursor(2)
            field.commitText("  ")
            field.endBatchEdit()
            expect()
            resetSpaces()
            show(Strip.EMPTY)
            return
        }
        if (composing.isNotEmpty()) {
            val last = keys.removeAt(keys.lastIndex)
            composing.setLength(composing.length - last.text.length)
            resumed = false
            // A glided word being corrected: the next letter continues it.
            glided = false
            if (composing.isEmpty()) {
                val start = composeStart
                field.setComposingText("")
                field.finishComposingText()
                clearWord()
                if (start != UNKNOWN) moveTo(start) else cursor = UNKNOWN
                show(Strip.EMPTY)
            } else {
                field.setComposingText(composing.toString())
                afterCompose()
                refresh()
            }
            return
        }
        val lastCorrection = undo
        resetSpaces()
        show(Strip.EMPTY)
        if (lastCorrection != null) {
            val committed = lastCorrection.committed + lastCorrection.separator
            if (field.fresh(committed.length) == committed) {
                val restored = lastCorrection.typed + lastCorrection.separator
                field.beginBatchEdit()
                field.deleteBeforeCursor(committed.length)
                field.commitText(restored)
                field.endBatchEdit()
                advance(restored.length - committed.length)
                if (lastCorrection.kept) keep(lastCorrection.typed)
                return
            }
        }
        // Deleting the space after a word goes back into the word.
        val tail = if (policy.compose && cursor != UNKNOWN) field.textBeforeCursor(2) else null
        if (tail != null && tail.length == 2 && tail[1] == ' ' && isWordChar(tail[0])) {
            field.deleteBeforeCursor(1)
            advance(-1)
            resume()
            return
        }
        // The character before the cursor, an emoji as a whole. As an edit,
        // not a key press: a slow app acts on a key press after the edits
        // that follow it.
        val last = if (policy.compose && cursor != UNKNOWN) field.textBeforeCursor(CLUSTER) else null
        if (!last.isNullOrEmpty()) {
            val start = clusterStart(last, last.length)
            field.deleteCodePointsBeforeCursor(last.codePointCount(start, last.length))
            advance(start - last.length)
            return
        }
        // A selection, the start of the text, a field that is not typed in with words: the field's business.
        field.sendBackspace()
        keyWasSent()
    }

    /** Delete held down: the word before the cursor goes as a whole, then the one before it. */
    fun onDeleteWord() = type { deleteWord() }

    private fun deleteWord() {
        undo = null
        resetSpaces()
        show(Strip.EMPTY)
        if (composing.isNotEmpty()) {
            val start = composeStart
            field.setComposingText("")
            field.finishComposingText()
            clearWord()
            if (start != UNKNOWN) moveTo(start) else cursor = UNKNOWN
            return
        }
        val count = field.fresh(DELETE_LOOKBACK)?.let(::lastWordLength) ?: 0
        if (count == 0) {
            // Nothing to read (an empty field, or one that hides its text): one Delete.
            field.sendBackspace()
            keyWasSent()
            return
        }
        field.deleteBeforeCursor(count)
        if (cursor != UNKNOWN && cursor >= count) moveTo(cursor - count) else cursor = UNKNOWN
    }

    /** A word or an emoji from the strip was tapped. Not one of a glide under another finger: that word is not typed yet. */
    fun onPick(slot: Slot) {
        if (glideAsked == null) pick(slot)
    }

    private fun pick(slot: Slot) = type {
        // The tap was on the strip as it shows: an answer still on its way does not change it now.
        asked = null
        if (composing.isEmpty()) {
            if (slot.role == Slot.Role.PREDICTION) pickPrediction(slot.text)
            return@type
        }
        val typed = composing.toString()
        val start = composeStart
        val wordContext = context
        val space = spaceAfterPick()
        field.commitText(slot.text + space)
        clearWord()
        if (start != UNKNOWN) moveTo(start + slot.text.length + space.length) else cursor = UNKNOWN
        when (slot.role) {
            Slot.Role.TYPED -> keep(typed)
            Slot.Role.EMOJI -> Unit
            else -> learn(slot.text, wordContext)
        }
        undo = null
        weakSpace = space.isNotEmpty()
        autoSpaced = space.isNotEmpty()
        showPredictions()
    }

    /** A picked word gets a space after it, unless one follows already. */
    private fun spaceAfterPick(): String = if (needsSpaceAfter()) " " else ""

    /**
     * Before Enter acts. A new line autocorrects like a space; a field action
     * (Send, Go) sends the word as typed.
     */
    fun onEnter(isAction: Boolean) = type {
        if (composing.isNotEmpty()) commitWord("", autocorrect = !isAction)
        // A line or a message does not end with a space that came by itself.
        if (autoSpaced && field.textBeforeCursor(1) == " ") {
            field.deleteBeforeCursor(1)
            advance(-1)
        }
        resetSpaces()
        // What Enter does is the field's business: a new line, a sent message, the next field.
        keyWasSent()
        show(Strip.EMPTY)
    }

    /**
     * A key press went to the field, or is about to (Enter, an arrow, a
     * shortcut). What it does is the field's business: its next report says
     * where the cursor is.
     */
    fun keySent() = edit { keyWasSent() }

    private fun keyWasSent() {
        cursor = UNKNOWN
        field.forget()
        settling = true
    }

    /** Whether the field has reported something other than the keyboard's own edits since this was last asked. */
    fun takeMoved(): Boolean = moved.also { moved = false }

    /**
     * The last [count] characters before the cursor, from the keyboard's copy
     * when it has one. Null when the field does not say.
     */
    fun textBefore(count: Int): String? {
        settle()
        return field.textBeforeCursor(count)
    }

    /** Whether the text before the cursor is known without asking the field. */
    fun knowsTextBefore(): Boolean = field.knowsBefore

    /** The field reports where its cursor and composing text are. */
    fun onSelectionUpdate(newStart: Int, newEnd: Int, composeFrom: Int, composeTo: Int) {
        pending.addLast(intArrayOf(newStart, newEnd, composeFrom, composeTo))
        if (depth == 0) edit { }
    }

    /** An edit that types or deletes: it starts from where the cursor is. */
    private inline fun type(block: () -> Unit) = edit {
        onGlideCancel()
        settle()
        locate()
        block()
    }

    /**
     * Before anything else goes to the field or is asked of it: the key
     * presses sent to it are on their way, so that it takes them first.
     */
    private fun settle() {
        if (!settling) return
        settling = false
        field.settle()
    }

    /**
     * After an edit of unknown size the field's next report says where the
     * cursor is. A slow app reports late: before the next edit, the field is
     * asked once, and its answer is what that report will say.
     */
    private fun locate() {
        if (cursor != UNKNOWN || unlocatable || !policy.compose) return
        val position = field.cursor()
        if (position == null) {
            unlocatable = true
            return
        }
        moveTo(position)
    }

    /** Runs an edit, then the cursor reports that arrived meanwhile, in order. */
    private inline fun edit(block: () -> Unit) {
        depth++
        try {
            block()
        } finally {
            depth--
        }
        if (depth == 0) {
            depth++
            try {
                while (pending.isNotEmpty()) {
                    val r = pending.removeFirst()
                    selection(r[0], r[1], r[2], r[3])
                }
            } finally {
                depth--
            }
        }
    }

    private fun selection(newStart: Int, newEnd: Int, composeFrom: Int, composeTo: Int) {
        val collapsed = newStart == newEnd
        if (composeFrom >= 0) reportsWord = true
        // An edit of the keyboard's own, on time or late.
        if (collapsed && isOurs(newStart, composeFrom, composeTo)) return
        if (composing.isNotEmpty()) {
            // The word being typed, as it is or as it was, with the cursor at its end.
            val ours = collapsed && composeFrom >= 0 && composeTo == newEnd &&
                composeTo - composeFrom <= composing.length &&
                (composeStart == UNKNOWN || composeFrom == composeStart)
            if (ours) {
                if (composeStart == UNKNOWN) composeStart = composeFrom
                if (composeTo - composeFrom == composing.length) sync(newEnd)
                return
            }
            if (speaking && collapsed && composeFrom < 0 && newStart == cursor) {
                // The field no longer marks the spoken text, which is still there. Some do so before they start anew.
                voiceLeft = composing.toString()
                speaking = false
                clearWord()
                sync(newStart)
                return
            }
            moved = true
            field.finishComposingText()
            clearWord()
            resetSpaces()
            show(Strip.EMPTY)
            adopt(newStart, newEnd)
            // What was said stays. The words after it belong elsewhere now.
            if (speaking) speaking = false else resume()
            return
        }
        if (collapsed && cursor == UNKNOWN) {
            // Where an edit of unknown size left the cursor: what a key press did.
            moved = true
            sync(newStart)
            return
        }
        if (collapsed && newStart == cursor) return
        moved = true
        speaking = false
        resetSpaces()
        show(Strip.EMPTY)
        adopt(newStart, newEnd)
        // A field that started anew says late where its cursor is: the words before it tell whether the user moved it.
        if (isVoiceField()) return
        voiceLeft = null
        resume()
    }

    private fun startWord(autoShifted: Boolean) {
        val follows = followsPeriod()
        resetSpaces()
        composeStart = cursor
        val text = field.textBeforeCursor(CONTEXT) ?: ""
        context = contextOf(text)
        recent = recentOf(text)
        sentenceStart = autoShifted || context.sentenceStart
        afterPeriod = follows
        autoCapital = autoShifted
    }

    /** Makes the word just before the cursor the word being typed again. */
    private fun resume() {
        if (!policy.compose || cursor == UNKNOWN) return
        val after = field.textAfterCursor(1) ?: return
        if (after.isNotEmpty() && isWordChar(after[0])) return
        // What becomes the word being typed is replaced by the next letter: read from the field.
        val before = field.fresh(MAX_WORD + CONTEXT) ?: return
        val word = trailingWord(before)
        if (word.isEmpty() || word.length > MAX_WORD) return
        val start = cursor - word.length
        field.setComposingRegion(start, cursor)
        composeStart = start
        composing.append(word)
        var i = 0
        while (i < word.length) {
            val n = Character.charCount(word.codePointAt(i))
            keys += TypedKey(word.substring(i, i + n), null, null)
            i += n
        }
        context = contextOf(before.substring(0, before.length - word.length))
        recent = recentOf(before.substring(0, before.length - word.length).takeLast(CONTEXT))
        sentenceStart = context.sentenceStart
        resumed = true
        expect()
        refresh()
    }

    private fun separator(text: String) {
        if (composing.isNotEmpty()) {
            // A digit right behind letters makes a name of its own ("mp3", "b2b"): kept as typed.
            commitWord(text, autocorrect = !isNumber(text))
            return
        }
        val attaches = text.length == 1 && policy.attaching.contains(text)
        // Punctuation that ends a word or follows punctuation that did gets a space after it.
        val endsWord = attaches && weakSpace && field.textBeforeCursor(1) == " "
        val last = field.textBeforeCursor(if (endsWord) 2 else 1)?.firstOrNull()
        val spaced = text.length == 1 && text in AUTO_SPACE_AFTER && policy.autoSpace && (
            endsWord || last?.let { isWordChar(it) || it in AUTO_SPACE_AFTER } == true
            ) && !Addresses.continues(token() + text, text)
        val space = if (spaced && needsSpaceAfter()) " " else ""
        if (endsWord) {
            field.beginBatchEdit()
            field.deleteBeforeCursor(1)
            field.commitText(text + space)
            field.endBatchEdit()
            advance(text.length + space.length - 1)
        } else {
            field.commitText(text + space)
            advance(text.length + space.length)
        }
        resetSpaces()
        if (space.isNotEmpty()) {
            weakSpace = true
            autoSpaced = true
            if (text == "." && last?.let(::isWordChar) == true && cursor != UNKNOWN) periodSpace = cursor - 1
            showPredictions()
        } else {
            show(Strip.EMPTY)
        }
    }

    private fun commitWord(separator: String, autocorrect: Boolean) {
        // What a space does to the word is the engine's answer: it is waited for.
        work.finish()
        val typed = composing.toString()
        val result = suggestions
        val start = composeStart
        val wordContext = context
        val mark = separator.filterNot(Char::isWhitespace)
        // The word after an automatic ". " can show that the two are one
        // address: an "@" right after it ("mike. jones@"), or a domain ending
        // ("example. com"). The space goes, and the capital it brought.
        val joins = afterPeriod && start != UNKNOWN && cursor != UNKNOWN &&
            (mark == "@" || typed.lowercase(Locale.ROOT) in policy.domainEndings) &&
            field.textBeforeCursor(typed.length + 1) == " $typed"
        val token = token(joined = joins) + mark
        // Inside an address nothing is corrected or learned.
        val address = joins || Addresses.isAddress(token)
        val corrected = result?.autocorrect
            ?.takeIf { autocorrect && policy.autocorrect && !resumed && !glided && !address && it != typed }
        val word = if (joins && autoCapital) lowerFirst(typed) else corrected ?: typed
        // A word the engine would correct is a typo, even where autocorrect
        // is off: only words, and words it has no correction for, are learned.
        // A word picked up again from the field was not typed now: not learned.
        val learnable = !resumed && !address &&
            (corrected != null || result == null || result.typedIsWord || result.autocorrect == null)
        // Punctuation right after a word gets a space after it, unless it is part of an address.
        val space = if (
            policy.autoSpace && separator.length == 1 && separator in AUTO_SPACE_AFTER &&
            !Addresses.continues(token, separator) && needsSpaceAfter()
        ) {
            " "
        } else {
            ""
        }
        if (joins) {
            field.beginBatchEdit()
            field.finishComposingText()
            field.deleteBeforeCursor(typed.length + 1)
            field.commitText(word + separator + space)
            field.endBatchEdit()
        } else {
            field.commitText(word + separator + space)
        }
        clearWord()
        val from = if (joins) start - 1 else start
        if (start != UNKNOWN) moveTo(from + word.length + separator.length + space.length) else cursor = UNKNOWN
        undo = when {
            // Delete puts the space back, and the capital.
            joins && mark != "@" -> Undo(" $typed", word, separator + space, kept = false)
            else -> corrected?.let { Undo(typed, it, separator + space) }
        }
        if (learnable) learn(word, wordContext)
        weakSpace = separator == " " || space.isNotEmpty()
        autoSpaced = space.isNotEmpty()
        periodSpace = if (separator == "." && space.isNotEmpty() && cursor != UNKNOWN) cursor - 1 else UNKNOWN
        if (separator == " " || space.isNotEmpty()) showPredictions() else show(Strip.EMPTY)
    }

    /**
     * The characters since the last space or line break before the cursor,
     * the word being typed included: an address is one such run. With
     * [joined], as if the automatic space right before the word were gone.
     */
    private fun token(joined: Boolean = false): String {
        val before = field.textBeforeCursor(TOKEN) ?: return ""
        val end = before.length - composing.length
        val text = if (joined && end >= 1) before.removeRange(end - 1, end) else before
        return text.takeLastWhile { !it.isWhitespace() }
    }

    /** Whether the word being typed starts right after an automatic ". ". */
    private fun followsPeriod(): Boolean = periodSpace != UNKNOWN && cursor == periodSpace + 1

    /**
     * Whether the word being typed is part of an address, as far as the copy
     * of the text tells without asking the field: the strip then offers no
     * correction for a space to make.
     */
    private fun inAddress(word: String): Boolean =
        (afterPeriod && word.lowercase(Locale.ROOT) in policy.domainEndings) ||
            Addresses.isAddress(field.known(TOKEN)?.takeLastWhile { !it.isWhitespace() } ?: "")

    private fun pickPrediction(word: String) {
        val wordContext = predictionContext
        val text = word + spaceAfterPick()
        field.commitText(text)
        advance(text.length)
        learn(word, wordContext)
        resetSpaces()
        weakSpace = text.length > word.length
        autoSpaced = weakSpace
        showPredictions()
    }

    private fun showPredictions() {
        if (!policy.compose || cursor == UNKNOWN) {
            show(Strip.EMPTY)
            return
        }
        val before = field.textBeforeCursor(CONTEXT) ?: ""
        val wordContext = contextOf(before)
        // Only where a new word starts: after a space, or at a sentence start.
        if (!wordContext.sentenceStart && wordContext.previous == null) {
            show(Strip.EMPTY)
            return
        }
        predictionContext = wordContext
        val personal = policy.personal
        val words = recentOf(before)
        val question = Any()
        asked = question
        work.run({
            if (asked === question) suggester.predict(wordContext, personal, words).let { it to ownOf(it, personal) } else null
        }) { answer ->
            if (asked === question && answer != null) show(Strip.predictions(answer.first, answer.second))
        }
    }

    /** The words shown that the user can forget: none where learned words are not used. */
    private fun ownOf(words: List<String>, personal: Boolean): Set<String> =
        if (personal && words.isNotEmpty()) suggester.ownWords(words) else emptySet()

    /**
     * Asks the engine about the word being typed. The answer comes when the
     * engine has it: the strip shows it then, unless more was typed meanwhile.
     */
    private fun refresh() {
        // Corrections are always asked for: the policy decides whether a space
        // applies them, and a word the engine would correct is not learned.
        val word = composing.toString()
        val taps = keys.toList()
        val first = !resumed
        val wordContext = WordContext(context.previous, sentenceStart)
        val personal = policy.personal
        val words = recent
        val corrects = policy.autocorrect && !resumed && !inAddress(word)
        val question = Any()
        asked = question
        suggestions = null
        work.run({
            if (asked === question) {
                suggester.suggest(taps, first, wordContext, personal, words)?.let { result ->
                    result to ownOf(listOf(word) + listOfNotNull(result.autocorrect) + result.candidates, personal)
                }
            } else {
                null
            }
        }) { answer ->
            if (asked === question) {
                suggestions = answer?.first
                show(Strip.arrange(word, answer?.first, corrects, emojiFor, answer?.second.orEmpty()))
            }
        }
    }

    /** Shows [strip] now: an answer still on its way from the engine is for something older. */
    private fun show(strip: Strip) {
        asked = null
        shown = strip
        // A glide under the finger shows its words until it ends.
        if (glideAsked == null) onStrip(strip)
    }

    /**
     * What was committed is learned. A correction of two words ("in the" for
     * "inthe") is learned word by word, each after the one before it.
     */
    private fun learn(text: String, wordContext: WordContext) {
        if (!policy.learn) return
        var context = wordContext
        for (word in text.split(' ')) {
            if (word.isEmpty()) continue
            suggester.learn(word, context)
            context = WordContext(word, false)
        }
    }

    /** The user kept a word against an autocorrection. */
    private fun keep(typed: String) {
        when {
            policy.learn -> suggester.keep(typed)
            policy.personal -> suggester.reject(typed)
        }
    }

    /**
     * A picked word, or punctuation after a word, gets a space before the next
     * word, unless one follows already. A line break that follows is not one:
     * the next word still goes on this line.
     */
    private fun needsSpaceAfter(): Boolean = field.textAfterCursor(1)?.firstOrNull().let { it != ' ' && it != '\u00A0' }

    private fun clearWord() {
        composing.setLength(0)
        keys.clear()
        suggestions = null
        composeStart = UNKNOWN
        sentenceStart = false
        context = WordContext.NONE
        recent = emptyList()
        resumed = false
        glided = false
        afterPeriod = false
        autoCapital = false
    }

    private fun resetSpaces() {
        undo = null
        weakSpace = false
        autoSpaced = false
        spaceAt = NEVER
        periodFromSpaces = false
        periodSpace = UNKNOWN
    }

    private fun afterCompose() {
        if (composeStart != UNKNOWN) moveTo(composeStart + composing.length) else cursor = UNKNOWN
    }

    private fun advance(delta: Int) {
        if (cursor != UNKNOWN) moveTo(cursor + delta)
    }

    /** An edit of the keyboard's own left the cursor at [position]. */
    private fun moveTo(position: Int) {
        cursor = position
        expect()
    }

    /** Remembers the state the last edit leaves the field in, which the field will report. */
    private fun expect() {
        if (cursor == UNKNOWN) return
        val state = state()
        val last = expected.lastOrNull() ?: reported
        if (last != null && last.contentEquals(state)) return
        expected.addLast(state)
        if (expected.size > EXPECTED) expected.removeFirst()
    }

    private fun state(): IntArray {
        val word = composing.isNotEmpty() && composeStart != UNKNOWN
        return intArrayOf(cursor, if (word) composeStart else -1, if (word) composeStart + composing.length else -1)
    }

    /**
     * Whether the field reports the outcome of one of the keyboard's edits:
     * the next one, a later one (it skipped some), or the last one once more.
     * A field that has never said where the word being typed is goes by its
     * cursor alone.
     */
    private fun isOurs(position: Int, composeFrom: Int, composeTo: Int): Boolean {
        val index = expected.indexOfFirst { same(it, position, composeFrom, composeTo) }
        if (index >= 0) {
            repeat(index + 1) { reported = expected.removeFirst() }
            return true
        }
        return reported?.let { same(it, position, composeFrom, composeTo) } == true
    }

    private fun same(state: IntArray, position: Int, composeFrom: Int, composeTo: Int): Boolean =
        state[0] == position &&
            ((state[1] == composeFrom && state[2] == composeTo) || (composeFrom < 0 && !reportsWord))

    /** The field says its cursor is at [position]: nothing from before that is still to come. */
    private fun sync(position: Int) {
        cursor = position
        unlocatable = false
        settling = false
        expected.clear()
        reported = state()
    }

    /** The user moved the cursor, or the app changed the text: what was known of it is not. */
    private fun adopt(start: Int, end: Int) {
        field.forget()
        if (start == end && start >= 0) {
            sync(start)
        } else {
            cursor = UNKNOWN
            unlocatable = false
            settling = false
            expected.clear()
            reported = null
        }
    }

    companion object {
        private const val UNKNOWN = -1
        /** Edits a slow app can be behind by and still be recognized. */
        private const val EXPECTED = 64

        /** Characters read back to find where the last one starts: more than any emoji has. */
        private const val CLUSTER = 32

        private const val NEVER = Long.MIN_VALUE

        /** Two taps on Space this close make a period. */
        private const val DOUBLE_SPACE_MS = 1000L

        /** What a sentence can end with before its period: a quote, a bracket. */
        private const val CLOSING = ")]}\"'”’»"
        /** Characters read before the cursor to find the previous word. */
        private const val CONTEXT = 64
        /** The longest word that can be typed again. */
        private const val MAX_WORD = 32

        /** Characters by which voice typing knows its field again. */
        private const val VOICE_CONTEXT = 100

        /** Characters read back for the address being typed. */
        private const val TOKEN = 100

        /** Punctuation that gets a space after it, typed right after a word. */
        const val AUTO_SPACE_AFTER = ".,!?:;"

        /** Characters read before the cursor for Delete held down; a longer word goes in parts. */
        private const val DELETE_LOOKBACK = 128

        /** The marks that make an emoji of the character before: VS16 and the keycap. */
        private const val EMOJI_STYLE = '\uFE0F'
        private const val KEYCAP = '\u20E3'

        /** A letter or a mark on one. The marks emoji end in (❤️, 1️⃣) are on no letter. */
        fun isWordChar(c: Char): Boolean = Character.isLetter(c) || when (Character.getType(c).toByte()) {
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK ->
                c != EMOJI_STYLE && c != KEYCAP
            else -> false
        }

        /** Letters and the marks that belong to them, in any script. */
        fun isWordText(text: String): Boolean = text.isNotEmpty() && text.codePoints().allMatch { cp ->
            Character.isLetter(cp) || when (Character.getType(cp).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
                else -> false
            }
        }

        private fun isNumber(text: String): Boolean = text.isNotEmpty() && text.all(Character::isDigit)

        /** [word] with its first letter in lower case. */
        private fun lowerFirst(word: String): String {
            if (word.isEmpty()) return word
            val first = word.codePointAt(0)
            return String(Character.toChars(Character.toLowerCase(first))) + word.substring(Character.charCount(first))
        }

        /** Apostrophes and hyphens continue a word ("don't", "e-mail"). */
        fun isConnector(text: String): Boolean = text == "'" || text == "’" || text == "-" || text == "‐"

        private fun isConnector(c: Char): Boolean = c == '\'' || c == '’' || c == '-' || c == '‐'

        /** The word ending [text]: letters, with apostrophes and hyphens inside it. */
        fun trailingWord(text: String): String {
            var i = text.length
            while (i > 0) {
                val c = text[i - 1]
                if (isWordChar(c) || (isConnector(c) && i >= 2 && isWordChar(text[i - 2]) && i < text.length)) {
                    i--
                } else {
                    break
                }
            }
            return text.substring(i)
        }

        /**
         * How many characters (UTF-16 units) Delete held down takes from the end
         * of [before]: a line break alone; else the spaces there, then the word
         * before them (letters and digits with their marks, apostrophes and
         * hyphens inside it) or a run of other symbols, an emoji whole.
         */
        fun lastWordLength(before: String): Int {
            val end = before.length
            if (end == 0) return 0
            if (before[end - 1] == '\n') return 1
            var i = end
            while (i > 0 && (before[i - 1] == ' ' || before[i - 1] == '\t')) i--
            if (i == 0 || before[i - 1] == '\n') return end - i
            val inWord = isWordBase(before.codePointAt(clusterStart(before, i)))
            var taken = false
            while (i > 0) {
                val start = clusterStart(before, i)
                val base = before.codePointAt(start)
                val keep = if (inWord) {
                    isWordBase(base) || (
                        taken && isConnector(base) && start > 0 &&
                            isWordBase(before.codePointAt(clusterStart(before, start)))
                        )
                } else {
                    base != ' '.code && base != '\t'.code && base != '\n'.code && !isWordBase(base)
                }
                if (!keep) break
                i = start
                taken = true
            }
            return end - i
        }

        private fun isWordBase(cp: Int): Boolean = Character.isLetterOrDigit(cp) || cp == '_'.code

        private fun isConnector(cp: Int): Boolean = cp == '\''.code || cp == 0x2019 || cp == '-'.code || cp == 0x2010

        /** Code points that belong to the character before them: marks, joiners, variation selectors, skin tones. */
        private fun isExtender(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
            else -> cp == 0x200D || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F
        }

        /** Where the character ending at [end] starts, with its marks; joined emoji count as one. */
        private fun clusterStart(text: String, end: Int): Int {
            var j = end
            while (j > 0) {
                val cp = text.codePointBefore(j)
                j -= Character.charCount(cp)
                if (isExtender(cp)) continue
                if (j > 0 && text.codePointBefore(j) == 0x200D) continue
                break
            }
            return j
        }

        /** How many words before the one being typed go to the engine for the language. */
        private const val RECENT = 8

        /**
         * The words of [before], the last one last, at most [RECENT]: the
         * engine reads the language being typed from them. A word [before]
         * may have cut off at its start is left out, and so is what is no
         * word (a number, an address).
         */
        fun recentOf(before: String): List<String> {
            val tokens = before.split(' ', '\n', '\t', '\u00A0').toMutableList()
            if (before.length >= CONTEXT && tokens.isNotEmpty()) tokens.removeAt(0)
            return tokens
                .filterNot { Addresses.isAddress(it) }
                .map { token -> token.trim { !isWordChar(it) } }
                .filter { word -> word.isNotEmpty() && word.all { isWordChar(it) || isConnector(it) } }
                .takeLast(RECENT)
        }

        /**
         * What a word typed after [before] follows: the previous word when
         * spaces separate them, or a sentence start (empty text, a new line,
         * or . ! ? before the spaces).
         */
        fun contextOf(before: String): WordContext {
            var i = before.length
            while (i > 0 && before[i - 1] == ' ') i--
            if (i == 0) return WordContext(null, true)
            val c = before[i - 1]
            if (c == '\n' || c == '.' || c == '!' || c == '?') return WordContext(null, true)
            if (i == before.length) return WordContext.NONE // no space: nothing to follow
            val word = trailingWord(before.substring(0, i))
            return if (word.isEmpty()) WordContext.NONE else WordContext(word, false)
        }
    }
}
