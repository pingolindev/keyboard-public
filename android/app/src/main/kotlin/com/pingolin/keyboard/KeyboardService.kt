// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.Manifest
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PointF
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.text.InputType
import android.text.TextUtils
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import com.pingolin.keyboard.engine.EditCommand
import com.pingolin.keyboard.engine.FieldKind
import com.pingolin.keyboard.engine.KeyAction
import com.pingolin.keyboard.engine.ModifierKey
import com.pingolin.keyboard.engine.builtinLayoutFor
import com.pingolin.keyboard.engine.hasLatinLetters
import com.pingolin.keyboard.engine.withNumberRow
import com.pingolin.keyboard.engine.initialLayoutId
import com.pingolin.keyboard.engine.terminalRows
import java.util.Locale

/**
 * The input method. Suggestions, autocorrect and predictions come from the
 * Rust engine. The text editing panel and the terminal rows send the keys a
 * hardware keyboard would.
 */
class KeyboardService : InputMethodService() {
    private var keyboard: KeyboardView? = null
    private var strip: SuggestionStripView? = null
    private var autofill: AutofillBar? = null
    private var inputArea: View? = null
    private var stripArea: View? = null
    private var emojiPanel: EmojiPanel? = null
    private var emojiSearch: EmojiSearchBar? = null
    private val emojiQuery = EmojiQuery()
    private lateinit var emoji: EmojiData
    private lateinit var emojiStore: EmojiStore
    private var clipPanel: ClipboardPanel? = null
    private var voicePanel: VoicePanel? = null
    private val voice = VoiceInput(object : VoiceInput.Listener {
        override fun onLevel(level: Float) {
            voicePanel?.setLevel(level)
        }

        override fun onText(settled: String, open: String) {
            if (settled.isNotEmpty() || open.isNotEmpty()) heard = true
            if (!logic.onVoice(settled, open)) hideVoice()
        }

        override fun onWriting() {
            voicePanel?.setState(VoicePanel.State.WRITING)
        }

        override fun onDone() {
            if (heard) hideVoice() else voicePanel?.setState(VoicePanel.State.NOTHING)
        }

        override fun onFailed() {
            voicePanel?.setState(VoicePanel.State.FAILED)
        }
    })

    /** Voice typing has written something since it started. */
    private var heard = false
    private lateinit var clipboard: ClipboardStore
    private val clipChanged = ClipboardManager.OnPrimaryClipChangedListener { recordClip() }
    private val shift = ShiftController()
    private val ctrl = Latch()
    private val alt = Latch()

    /** Select is on in the editing panel: moving keys extend the selection. */
    private var selecting = false

    /** The capitals after the last edit are not worked out yet: the field has to say what it did. */
    private var capsPending = false
    private var layoutId = LETTERS

    /** What the field the keys last started on takes. */
    private var fieldKind = FieldKind.TEXT
    private lateinit var settings: KeyboardSettings
    private lateinit var languages: Languages
    private lateinit var engine: Engine

    /**
     * Whether the field's start values (its cursor, the text around it) are
     * new: from onStartInput to the keys showing. Android shows the keys
     * again in the same field, after they were closed, with the EditorInfo
     * from when the field got focus, so its values are old by then.
     */
    private var startValuesNew = false
    private lateinit var logic: InputLogic

    /** The languages usable in this field, the current one first. */
    private var active: List<Language> = emptyList()

    /** Colors, height and automatic incognito follow the setup screen at once (it runs in this process). */
    private val styleChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KeyboardSettings.THEME || key == KeyboardSettings.HEIGHT) applyStyle()
        if (key == KeyboardSettings.VIBRATE || key == KeyboardSettings.SOUND || key == KeyboardSettings.KEY_POPUP) applyFeedback()
        if (key == KeyboardSettings.NUMBER_ROW) showLayout(layoutId)
        if (key == KeyboardSettings.AUTO_INCOGNITO || key == KeyboardSettings.AUTO_SPACE || key == KeyboardSettings.DOUBLE_SPACE) {
            currentInputEditorInfo?.let { logic.updatePolicy(policyFor(it, isUnlocked())) }
            updateStrip()
        }
    }

    override fun onCreate() {
        super.onCreate()
        settings = KeyboardSettings(this)
        settings.listen(styleChanged)
        applyFeedback()
        clipboard = ClipboardStore.get(this)
        getSystemService(ClipboardManager::class.java)?.addPrimaryClipChangedListener(clipChanged)
        languages = Languages.get(this)
        emoji = EmojiData.get(this)
        emojiStore = EmojiStore.get(this)
        engine = Engine(this)
        val field = ConnectionTextField({ currentInputConnection }) { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) }
        logic = InputLogic(field, engine, ::emojiFor, engine.work) { strip?.show(it) }
    }

    override fun onDestroy() {
        getSystemService(ClipboardManager::class.java)?.removePrimaryClipChangedListener(clipChanged)
        clipboard.save()
        emojiStore.save()
        engine.save()
        voice.close()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        // The voice panel goes away with the old view, so voice typing ends.
        hideVoice()
        val keys = KeyboardView(this, ::onKey, engine::setKeys, ::nextLanguage, ::onGlide, ::onGlideMove, logic::onGlideCancel, ::deleteWord)
        val suggestions = SuggestionStripView(this, ::onPick, ::onTool, ::onMicrophone) { logic.onForget(it) }
        val passwords = AutofillBar(this, chipHeight())
        // A password manager's chips cover the words, not the tools button.
        val words = FrameLayout(this).apply {
            addView(suggestions)
            addView(
                passwords,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    marginStart = stripHeight()
                },
            )
        }
        val clips = ClipboardPanel(this, ::paste, ::hideClipboard) { clipboard.save() }
        val speech = VoicePanel(this, ::hideVoice, ::onVoiceAction)
        val allEmoji = EmojiPanel(this, emojiStore.recents, emojiActions)
        val search = EmojiSearchBar(this, emojiStore.recents, emojiSearchActions)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(search)
            // Exactly the strip's height, whatever a password manager's chips ask for.
            addView(words, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, stripHeight()))
            addView(keys)
            addView(clips)
            addView(speech)
            addView(allEmoji)
        }
        // Android sizes the window from the first measure and, after a
        // rotation or a theme change, may not let it grow later: pad before
        // that measure, or the bottom row ends up under the navigation bar.
        // Up to Android 14 the window already ends above the bar, and these
        // insets still count it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.rootWindowInsets?.let { padForBars(v, it) }
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
        container.setOnApplyWindowInsetsListener { v, insets ->
            padForBars(v, insets)
            insets
        }
        keys.above = stripHeight()
        keyboard = keys
        strip = suggestions
        autofill = passwords
        stripArea = words
        emojiPanel = allEmoji
        emojiSearch = search
        clipPanel = clips
        voicePanel = speech
        inputArea = container
        applyStyle()
        showLayout(layoutId)
        return container
    }

    /** What a key press feels and sounds like, and whether its letter shows above it. */
    private fun applyFeedback() {
        KeyFeedback.vibrate = settings.vibrate
        KeyFeedback.sound = settings.sound
        // A password's letters are not shown larger than the keys.
        val password = currentInputEditorInfo?.let { FieldPolicy.isPassword(it.inputType) } ?: false
        keyboard?.popupEnabled = settings.keyPopup && !password
    }

    /** The user's colors and keyboard height. */
    private fun applyStyle() {
        val theme = theme()
        keyboard?.setStyle(theme, settings.heightPercent)
        strip?.setTheme(theme)
        autofill?.setBackgroundColor(theme.background)
        inputArea?.setBackgroundColor(theme.background)
        colorNavigationBar(theme.background)
    }

    /**
     * Up to Android 14 the system draws the navigation bar under the
     * keyboard in the window's color. Later the keyboard draws behind it, so
     * the bar gets no gray layer of its own. Either way its buttons contrast
     * with [color].
     */
    private fun colorNavigationBar(color: Int) {
        val w = window?.window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            w.isNavigationBarContrastEnforced = false
        } else {
            @Suppress("DEPRECATION") // only used before Android 15
            w.navigationBarColor = color
        }
        val light = ColorUtils.calculateLuminance(color) > 0.5
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val flag = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            w.insetsController?.setSystemBarsAppearance(if (light) flag else 0, flag)
        } else {
            @Suppress("DEPRECATION")
            val flags = w.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = if (light) {
                flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
        }
    }

    private fun theme(): KeyboardTheme = KeyboardTheme.of(this, settings.theme)

    private fun stripHeight(): Int = (STRIP_DP * resources.displayMetrics.density).toInt()

    private fun chipHeight(): Int = (CHIP_DP * resources.displayMetrics.density).toInt()

    /** Asks the password manager for suggestions shown in the strip (Android 11+). */
    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest =
        AutofillBar.request(this, chipHeight(), resources.displayMetrics.widthPixels, theme())

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        val bar = autofill ?: return false
        bar.show(response.inlineSuggestions)
        return true
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // Until the keys show, typing comes from a hardware keyboard: no
        // composing, suggestions or learning (onStartInputView sets them).
        logic.start(InputPolicy.PLAIN, attribute.initialSelStart, attribute.initialSelEnd)
        startValuesNew = true
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        applyStyle()
        hideClipboard()
        // Some apps start the field anew after every change of its text: voice typing goes on, if it is the same field (below).
        if (!voice.isRunning || !restarting || FieldPolicy.fieldKind(info.inputType) != fieldKind || !FieldPolicy.maySpeak(info.inputType)) hideVoice()
        val unlocked = isUnlocked()
        if (unlocked) {
            clipboard.load(settings.keepClipboard)
            emojiStore.load()
        }
        val before = active.firstOrNull()
        chooseLanguages(unlocked, FieldPolicy.takesOnlyAscii(info.imeOptions))
        if (settings.suggestions && settings.suggestEmoji) loadEmoji()
        // A browser moves between the fields of a page as a restart of one
        // field: a field of another kind (a number after a name) still gets
        // its own layout. The same kind keeps the layout the user is on, and
        // the emoji panel: some apps restart the field after every emoji.
        val kind = FieldPolicy.fieldKind(info.inputType)
        if (!restarting || kind != fieldKind) {
            hideEmoji()
            shift.reset()
            ctrl.reset()
            alt.reset()
            showLayout(initialLayoutId(kind))
        } else if (active.firstOrNull() != before) {
            showLayout(layoutId)
        }
        fieldKind = kind
        val policy = policyFor(info, unlocked)
        if (startValuesNew) {
            // Android 11 and later: the text around the cursor comes with the field, so it is not asked for.
            val around = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            logic.start(
                policy,
                info.initialSelStart,
                info.initialSelEnd,
                if (around) info.getInitialTextBeforeCursor(TextCache.KEEP, 0) else null,
                if (around) info.getInitialTextAfterCursor(TextCache.AFTER, 0) else null,
            )
        } else {
            logic.resume(policy)
        }
        startValuesNew = false
        if (voice.isRunning && !logic.keepsVoice()) hideVoice()
        keyboard?.setGlideEnabled(settings.glideTyping && policy.compose)
        applyFeedback()
        strip?.closeTools()
        updateStrip()
        updateAutoCaps()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        autofill?.hide()
        hideVoice()
        hideEmoji()
        logic.finish()
        engine.save()
        emojiStore.save()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        logic.finish()
        super.onFinishInput()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        logic.onSelectionUpdate(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        // The user tapped elsewhere in the text, or sent it: what is said no longer belongs there.
        if (voice.isRunning && !logic.isSpeaking) hideVoice()
        // The keyboard's own edits had their capitals when they were made.
        if (logic.takeMoved()) updateAutoCaps()
    }

    private fun isUnlocked(): Boolean = getSystemService(UserManager::class.java)?.isUserUnlocked ?: false

    /**
     * Whether the phone is locked with a PIN, pattern or password. The keyboard
     * also opens to type that in, and must not show copied text or learned words then.
     */
    private fun isLocked(): Boolean = getSystemService(KeyguardManager::class.java)?.isDeviceLocked ?: true

    /** The languages a field gets (opened files need the phone unlocked). */
    private fun chooseLanguages(unlocked: Boolean, asciiOnly: Boolean) {
        val available = languages.available(unlocked).associateBy { it.tag }
        val enabled = settings.languages.mapNotNull { available[it] }
            .ifEmpty { listOfNotNull(available[Languages.FALLBACK] ?: available.values.firstOrNull()) }
        active = LanguageChoice.order(enabled, available[Languages.FALLBACK], settings.language, asciiOnly) {
            hasLatinLetters(it.layout)
        }
        engine.configure(active.map { it.tag }, unlocked)
    }

    /** A long press on Space: the next enabled language, round the list. */
    private fun nextLanguage() {
        if (active.size < 2) return
        logic.finish() // the word so far stays as typed
        val unlocked = isUnlocked()
        active = active.drop(1) + active.first()
        settings.language = active.first().tag
        engine.configure(active.map { it.tag }, unlocked)
        currentInputEditorInfo?.let { logic.updatePolicy(policyFor(it, unlocked)) }
        // The same layout again: letters change with the language, the others keep.
        showLayout(layoutId)
        if (searching || (settings.suggestions && settings.suggestEmoji)) loadEmoji { if (searching) updateSearch() }
    }

    /**
     * No suggestions in passwords. In incognito (the field's or the user's),
     * before the first unlock and while the phone is locked, nothing is learned
     * or used. In web addresses and where the app asks for no suggestions,
     * nothing is learned.
     */
    private fun policyFor(info: EditorInfo, unlocked: Boolean): InputPolicy {
        val compose = settings.suggestions && FieldPolicy.mayCompose(info.inputType)
        val personal = unlocked && !isLocked() && !settings.incognito &&
            FieldPolicy.mayLearn(info.inputType, info.imeOptions, settings.autoIncognito)
        return InputPolicy(
            compose = compose,
            autocorrect = compose && settings.autocorrect && FieldPolicy.mayAutocorrect(info.inputType),
            autoSpace = compose && settings.autoSpace && FieldPolicy.mayAutoSpace(info.inputType),
            doubleSpace = compose && settings.doubleSpace && FieldPolicy.mayAutoSpace(info.inputType),
            domainEndings = Addresses.endings(active.map { it.tag }),
            personal = personal,
            learn = personal && settings.learnWords && FieldPolicy.mayLearnWords(info.inputType),
            attaching = if (locale().language == "fr") ".," else ".,!?:;",
        )
    }

    private fun locale(): Locale = Locale.forLanguageTag(active.firstOrNull()?.tag ?: Languages.FALLBACK)

    private fun onTool(tool: Tool) {
        when (tool) {
            Tool.INCOGNITO -> {
                settings.incognito = !settings.incognito
                currentInputEditorInfo?.let { logic.updatePolicy(policyFor(it, isUnlocked())) }
            }
            Tool.TEXT_EDITING -> {
                hideVoice()
                hideClipboard()
                showLayout(EDITING)
            }
            Tool.TERMINAL -> {
                currentInputEditorInfo?.packageName?.let { app ->
                    settings.setTerminalKeys(app, !settings.terminalKeys(app))
                }
                hideVoice()
                hideClipboard()
                showLayout(layoutId)
            }
            Tool.CLIPBOARD -> {
                hideVoice()
                showClipboard()
            }
            Tool.SETTINGS -> {
                hideVoice()
                requestHideSelf(0)
                startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        updateStrip()
    }

    /**
     * Copied text goes into the history, except clips the app marks
     * sensitive (password managers do), and nothing in incognito.
     */
    private fun recordClip() {
        if (settings.incognito) return
        val info = currentInputEditorInfo
        if (info != null && (appIncognito(info) || FieldPolicy.isPassword(info.inputType))) return
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip ?: return
        if (clip.description?.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true) return
        val text = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: return
        if (clipboard.history.add(text)) clipboard.save()
    }

    private fun showClipboard() {
        val keys = keyboard ?: return
        val panel = clipPanel ?: return
        logic.finishWord()
        if (isUnlocked()) clipboard.load(settings.keepClipboard)
        panel.show(clipboard.history.takeUnless { isLocked() }, theme(), keys.height)
        keys.visibility = View.GONE
    }

    private fun hideClipboard() {
        val panel = clipPanel ?: return
        if (panel.visibility == View.GONE) return
        panel.visibility = View.GONE
        keyboard?.visibility = View.VISIBLE
    }

    /**
     * The microphone on the strip: voice typing starts, or stops while it
     * listens. Before its first use the user chooses a voice model and allows
     * the microphone.
     */
    private fun onMicrophone() {
        if (voice.isRunning) return voice.stop()
        val model = if (isUnlocked()) VoiceModels.get(this).installed()?.first else null
        val allowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        when {
            (model == null || !allowed) && isLocked() -> showVoice(VoicePanel.State.LOCKED)
            model == null || (!isLocked() && VoiceSetupActivity.arrived(this) != null) -> chooseVoiceModel()
            !allowed -> startActivity(VoiceSetupActivity.askMicrophone(this))
            else -> listen()
        }
    }

    private fun chooseVoiceModel() =
        startActivity(VoiceSetupActivity.chooseModel(this, currentInputEditorInfo?.packageName, language()))

    /** The keyboard's language now. */
    private fun language(): String = active.firstOrNull()?.tag ?: Languages.FALLBACK

    /** Listens at once, with the panel in place of the keys. */
    private fun listen() {
        val (model, file) = VoiceModels.get(this).installed() ?: return hideVoice()
        val tag = language()
        if (!model.knows(tag)) return showVoice(VoicePanel.State.NO_LANGUAGE)
        logic.onVoiceEnd()
        logic.finishWord()
        logic.onVoiceStart()
        heard = false
        showVoice(VoicePanel.State.LISTENING)
        voice.start(file, model.live, VoiceModels.languageCode(tag))
    }

    private fun showVoice(state: VoicePanel.State) {
        val keys = keyboard ?: return
        val panel = voicePanel ?: return
        hideClipboard()
        hideEmoji()
        if (panel.visibility != View.VISIBLE) panel.show(theme(), keys.height)
        keys.visibility = View.GONE
        panel.setState(state)
    }

    private fun onVoiceAction(state: VoicePanel.State) {
        when (state) {
            VoicePanel.State.LISTENING -> voice.stop()
            VoicePanel.State.NOTHING, VoicePanel.State.FAILED -> listen()
            VoicePanel.State.NO_LANGUAGE -> {
                hideVoice()
                chooseVoiceModel()
            }
            VoicePanel.State.WRITING, VoicePanel.State.LOCKED -> Unit
        }
    }

    /** Back to the keys. What was written stays. */
    private fun hideVoice() {
        voice.cancel()
        logic.onVoiceEnd()
        val panel = voicePanel ?: return
        if (panel.visibility == View.GONE) return
        panel.visibility = View.GONE
        keyboard?.visibility = View.VISIBLE
        updateAutoCaps()
    }

    private fun paste(text: String) {
        logic.onPaste(text)
        hideClipboard()
    }

    /** The app asks for incognito here, and the user lets it. */
    private fun appIncognito(info: EditorInfo?): Boolean =
        info != null && settings.autoIncognito && FieldPolicy.asksIncognito(info.imeOptions)

    /** The strip's incognito mark, microphone and switched-on tools. */
    private fun updateStrip() {
        strip?.setMicrophone(currentInputEditorInfo?.let { FieldPolicy.maySpeak(it.inputType) } ?: false)
        strip?.setIncognito(settings.incognito || appIncognito(currentInputEditorInfo))
        strip?.setChecked(
            buildSet {
                if (settings.incognito) add(Tool.INCOGNITO)
                if (settings.terminalKeys(currentInputEditorInfo?.packageName)) add(Tool.TERMINAL)
            },
        )
    }

    private fun onKey(action: KeyAction, touch: PointF?) {
        if (searching) return onSearchKey(action)
        strip?.closeTools()
        // Typing a letter means the password manager's chips are not wanted.
        if (action is KeyAction.Text) autofill?.hide()
        val modifiers = (if (ctrl.isOn) KeyCodes.CTRL else 0) or (if (alt.isOn) KeyCodes.ALT else 0)
        when (action) {
            is KeyAction.Text -> {
                // A slow app has not reported Enter yet: its capital is worked out now.
                if (capsPending) updateAutoCaps()
                val text = if (shift.state == ShiftState.OFF) action.text else upperCase(action.text, locale())
                val key = if (modifiers != 0) KeyCodes.of(text) else null
                // The single shift ends before the edit: a field in this process
                // reports its cursor during it, and after ". " that shifts again.
                val autoShifted = shift.isAutomatic
                shift.onTyped()
                if (key != null) {
                    sendKey(key.first, modifiers or (if (key.second) KeyCodes.SHIFT else 0))
                } else {
                    logic.onText(text, touch?.x, touch?.y, autoShifted = autoShifted)
                    capsAfterEdit()
                }
            }
            KeyAction.Shift -> shift.onShiftTap(SystemClock.uptimeMillis())
            KeyAction.Backspace -> if (modifiers != 0) {
                sendKey(KeyEvent.KEYCODE_DEL, modifiers)
            } else {
                logic.onBackspace()
                capsAfterEdit()
            }
            KeyAction.Space -> if (modifiers != 0) {
                sendKey(KeyEvent.KEYCODE_SPACE, modifiers)
            } else {
                logic.onSpace(SystemClock.uptimeMillis())
                capsAfterEdit()
            }
            KeyAction.Enter -> if (modifiers != 0) {
                sendKey(KeyEvent.KEYCODE_ENTER, modifiers)
            } else {
                enter()
                capsPending = true
            }
            is KeyAction.SwitchLayout -> showLayout(action.layoutId)
            is KeyAction.Edit -> edit(action.command, modifiers)
            is KeyAction.Modifier -> {
                (if (action.key == ModifierKey.CTRL) ctrl else alt).tap(SystemClock.uptimeMillis())
                showKeyStates()
            }
            KeyAction.Emoji -> showEmoji()
        }
        // Automatic capitals follow each edit above, and the field's reports
        // in onUpdateSelection. Not every key: that would undo a Shift tap
        // that cancels them.
        showShift()
    }

    private fun onGlide(points: List<GlidePoint>) {
        if (searching) return onSearchGlide(points)
        strip?.closeTools()
        autofill?.hide()
        if (capsPending) updateAutoCaps()
        val state = shift.state
        val automatic = shift.isAutomatic
        shift.onTyped()
        logic.onGlide(points, state, automatic)
        capsAfterEdit()
    }

    /** The strip shows what a glide gives so far. The emoji search shows its own results. */
    private fun onGlideMove(points: List<GlidePoint>) {
        if (!searching) logic.onGlideMove(points, shift.state)
    }

    private fun enter() {
        val editorAction = currentInputEditorInfo?.let { FieldPolicy.enterAction(it.imeOptions) }
        logic.onEnter(isAction = editorAction != null)
        val connection = currentInputConnection
        if (editorAction != null && connection != null) {
            connection.performEditorAction(editorAction)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    /**
     * Delete held down, a word at a time. With Ctrl or Alt on, the field gets
     * the key instead. In the emoji search, all of it goes.
     */
    private fun deleteWord() {
        if (searching) {
            emojiQuery.clear()
            updateSearch()
        } else if (ctrl.isOn || alt.isOn) {
            onKey(KeyAction.Backspace, null)
        } else {
            strip?.closeTools()
            logic.onDeleteWord()
        }
    }

    private fun onPick(slot: Slot) {
        logic.onPick(slot)
        if (slot.role == Slot.Role.EMOJI) emojiUsed(slot.text)
        capsAfterEdit()
    }

    /** The emoji the strip offers for a typed word, in the skin tone last picked for it. */
    private fun emojiFor(word: String): String? {
        if (!settings.suggestEmoji) return null
        return emoji.tables?.suggest(word)?.let(emojiStore.recents::variant)
    }

    private val emojiActions = object : EmojiPanel.Listener {
        override fun onEmoji(text: String) = typeEmoji(text)

        override fun onTone(base: String, tone: Int) {
            if (remembersEmoji()) emojiStore.setTone(base, tone)
        }

        override fun onClearRecent() = emojiStore.clear()

        override fun onSearch() = searchEmoji()

        override fun onDelete() = logic.onBackspace()

        override fun onLetters() = closeEmoji()
    }

    private val emojiSearchActions = object : EmojiSearchBar.Listener {
        override fun onBack() = showEmoji()

        override fun onEmoji(text: String) = typeEmoji(text)

        override fun onClear() {
            emojiQuery.clear()
            updateSearch()
        }

        override fun onCursor(offset: Int) {
            emojiQuery.moveTo(offset)
            emojiSearch?.setCursor(emojiQuery.toString(), emojiQuery.cursor)
        }
    }

    /** The keys type into the search over emoji. */
    private val searching: Boolean get() = emojiSearch?.visibility == View.VISIBLE

    private fun loadEmoji(onReady: (EmojiData.Tables) -> Unit = {}) = emoji.load(active.map { it.tag }, onReady)

    /** Every emoji, in place of the strip and the keys. */
    private fun showEmoji() {
        val keys = keyboard ?: return
        val panel = emojiPanel ?: return
        hideClipboard()
        hideVoice()
        // Back from the search, the panel is as tall as it was.
        val height = if (searching) panel.height else keys.height + stripHeight()
        emojiSearch?.visibility = View.GONE
        // What ABC goes back to.
        showLayout(LETTERS)
        panel.show(theme(), keys.width, height)
        loadEmoji(panel::setTables)
        stripArea?.visibility = View.GONE
        keys.visibility = View.GONE
    }

    /** The search over emoji above the keys, which type into it. */
    private fun searchEmoji() {
        val keys = keyboard ?: return
        val search = emojiSearch ?: return
        emojiQuery.clear()
        emojiPanel?.visibility = View.GONE
        keys.visibility = View.VISIBLE
        search.show(theme(), keys.width)
        showLayout(LETTERS)
        loadEmoji { if (searching) updateSearch() }
    }

    /** Back to typing: the strip and the keys. */
    private fun closeEmoji() {
        hideEmoji()
        emojiStore.save()
        currentInputEditorInfo?.let { logic.updatePolicy(policyFor(it, isUnlocked())) }
        updateAutoCaps()
    }

    private fun hideEmoji() {
        val open = searching || emojiPanel?.visibility == View.VISIBLE
        if (!open) return
        emojiPanel?.visibility = View.GONE
        emojiSearch?.visibility = View.GONE
        stripArea?.visibility = View.VISIBLE
        keyboard?.visibility = View.VISIBLE
        showLayout(LETTERS)
    }

    private fun updateSearch() {
        val tables = emoji.tables
        val cells = when {
            tables == null -> emptyList()
            emojiQuery.isEmpty -> tables.recent(emojiStore.recents)
            else -> tables.search(emojiQuery.toString())
        }
        emojiSearch?.update(emojiQuery.toString(), emojiQuery.cursor, cells)
    }

    private fun onSearchKey(action: KeyAction) {
        when (action) {
            is KeyAction.Text -> emojiQuery.type(action.text)
            KeyAction.Space -> emojiQuery.type(" ")
            KeyAction.Backspace -> emojiQuery.delete()
            KeyAction.Enter -> {
                // The best match; before anything is typed, back to the panel.
                if (emojiQuery.isEmpty) return showEmoji()
                val best = emoji.tables?.search(emojiQuery.toString())?.firstOrNull() ?: return
                return typeEmoji(emojiStore.recents.shown(best))
            }
            is KeyAction.SwitchLayout -> return showLayout(action.layoutId)
            KeyAction.Emoji -> return showEmoji()
            KeyAction.Shift, is KeyAction.Edit, is KeyAction.Modifier -> return
        }
        updateSearch()
    }

    private fun onSearchGlide(points: List<GlidePoint>) {
        val word = engine.glide(points, WordContext.NONE, personal = false).firstOrNull() ?: return
        emojiQuery.type(" $word")
        updateSearch()
    }

    private fun typeEmoji(text: String) {
        logic.onEmoji(text)
        emojiUsed(text)
    }

    private fun emojiUsed(text: String) {
        if (remembersEmoji()) emojiStore.used(text)
    }

    /** Recent emoji are kept as words are learned: not in passwords, incognito or before the first unlock. */
    private fun remembersEmoji(): Boolean =
        currentInputEditorInfo?.let { policyFor(it, isUnlocked()).personal } ?: false

    /** An editing key: the word being typed stays as typed, then the key goes to the field. */
    private fun edit(command: EditCommand, modifiers: Int) {
        val connection = currentInputConnection ?: return
        when (command) {
            EditCommand.SELECT -> {
                logic.finishWord()
                selecting = !selecting
                if (!selecting) connection.clearMetaKeyStates(KeyEvent.META_SHIFT_ON)
                showKeyStates()
            }
            EditCommand.SELECT_ALL -> contextAction(android.R.id.selectAll, endSelect = false)
            EditCommand.CUT -> contextAction(android.R.id.cut, endSelect = true)
            EditCommand.COPY -> contextAction(android.R.id.copy, endSelect = true)
            EditCommand.PASTE -> contextAction(android.R.id.paste, endSelect = true)
            else -> {
                val code = KeyCodes.of(command) ?: return
                val select = if (selecting && KeyCodes.moves(command)) KeyCodes.SHIFT else 0
                sendKey(code, modifiers or select)
            }
        }
    }

    private fun contextAction(id: Int, endSelect: Boolean) {
        logic.finishWord()
        currentInputConnection?.performContextMenuAction(id)
        // Cut and Paste change the text: the field reports what came of it.
        logic.keySent()
        if (endSelect && selecting) {
            selecting = false
            currentInputConnection?.clearMetaKeyStates(KeyEvent.META_SHIFT_ON)
            showKeyStates()
        }
    }

    /**
     * Sends a key press with [meta] held, as a hardware keyboard does. With
     * Shift, the Shift key goes down first, since text fields select only
     * while it is down. Ctrl and Alt held for one key are released after it.
     */
    private fun sendKey(code: Int, meta: Int) {
        val connection = currentInputConnection ?: return
        logic.finishWord()
        val shifted = (meta and KeyEvent.META_SHIFT_ON) != 0
        if (shifted) connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, meta))
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, code, meta))
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP, code, meta))
        if (shifted) {
            connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, meta and KeyCodes.SHIFT.inv()))
            connection.clearMetaKeyStates(KeyEvent.META_SHIFT_ON)
        }
        if (ctrl.isOn || alt.isOn) {
            ctrl.used()
            alt.used()
            showKeyStates()
        }
        logic.keySent()
    }

    private fun keyEvent(action: Int, code: Int, meta: Int): KeyEvent {
        val now = SystemClock.uptimeMillis()
        return KeyEvent(
            now, now, action, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
        )
    }

    private fun showKeyStates() {
        val on = mutableSetOf<KeyAction>()
        val locked = mutableSetOf<KeyAction>()
        for ((latch, key) in listOf(ctrl to ModifierKey.CTRL, alt to ModifierKey.ALT)) {
            when (latch.state) {
                Latch.State.ONCE -> on += KeyAction.Modifier(key)
                Latch.State.LOCKED -> locked += KeyAction.Modifier(key)
                Latch.State.OFF -> Unit
            }
        }
        if (selecting) on += KeyAction.Edit(EditCommand.SELECT)
        keyboard?.setKeyStates(on, locked)
    }

    /**
     * Shows a layout; "letters" means the current language's letters. The
     * terminal rows go on top only in apps where the user turned them on: a
     * field that takes raw keys is not enough (a web page's search box may say
     * it does).
     */
    private fun showLayout(id: String) {
        val language = active.firstOrNull()
        val resolved = if (id == LETTERS) language?.layout ?: LETTERS else id
        val tag = language?.tag.orEmpty()
        val base = builtinLayoutFor(resolved, tag) ?: builtinLayoutFor(LETTERS, tag) ?: return
        layoutId = id
        if (selecting) {
            selecting = false
            currentInputConnection?.clearMetaKeyStates(KeyEvent.META_SHIFT_ON)
        }
        val rawKeys = currentInputEditorInfo?.let { FieldPolicy.takesRawKeys(it.inputType) } ?: false
        keyboard?.holdDeletesWords = !rawKeys
        val terminal = id != EDITING && !searching && settings.terminalKeys(currentInputEditorInfo?.packageName)
        // The digits go above the letters, where the user wants them; the emoji search has no use for them.
        val lettered = if (id == LETTERS && !searching && settings.numberRow) withNumberRow(base) else base
        val layout = if (terminal) lettered.copy(rows = terminalRows() + lettered.rows) else lettered
        val label = if (active.size > 1) language?.name.orEmpty() else ""
        keyboard?.show(layout, shownShift(), locale(), label)
        showKeyStates()
    }

    /** The search over emoji is typed in small letters. */
    private fun shownShift(): ShiftState = if (searching) ShiftState.OFF else shift.state

    private fun showShift() {
        keyboard?.setShift(shownShift())
    }

    private fun updateAutoCaps() {
        capsPending = false
        currentInputEditorInfo?.let { shift.onAutoCaps(startsWithCapital(it)) }
        showShift()
    }

    /**
     * After an edit of the keyboard's own: the capitals follow at once where
     * the text is known. After Enter or a Delete key press the field knows
     * what happened: they follow with its report, or before the next letter.
     */
    private fun capsAfterEdit() {
        if (logic.knowsTextBefore()) {
            updateAutoCaps()
        } else {
            capsPending = true
            showShift()
        }
    }

    /**
     * Whether the next letter starts with a capital by the field's rules
     * (sentences, words, all capitals). Worked out from the text before the
     * cursor as fields do themselves, so that typing does not wait for the app.
     */
    private fun startsWithCapital(info: EditorInfo): Boolean {
        if ((info.inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        val modes = info.inputType and CAPS_MODES
        if (modes == 0) return false
        val before = logic.textBefore(TextCache.KEEP)
        // A field that does not give its text is asked.
            ?: return currentInputConnection?.let { it.getCursorCapsMode(modes) != 0 } ?: false
        return TextUtils.getCapsMode(before, before.length, modes) != 0
    }

    private fun padForBars(view: View, insets: WindowInsets) {
        val (left, right, bottom) = keyEdges(insets)
        if (view.paddingLeft == left && view.paddingRight == right && view.paddingBottom == bottom) return
        view.setPadding(left, 0, right, bottom)
        // Insets can arrive while Android lays out the window, and that pass
        // keeps the old window height: ask for another pass after it.
        view.post { view.requestLayout() }
    }

    /**
     * Left, right and bottom space the keys keep clear. From Android 15 the
     * keyboard draws behind the navigation bar. With gesture navigation the bar
     * under a keyboard holds the hide and switch-keyboard buttons, which are
     * taller than the bar's own inset: tappableElement, not navigationBars
     * (24 dp against 48 dp on Android 16). The sides cover a bar or a camera
     * cutout in landscape.
     */
    private fun keyEdges(insets: WindowInsets): IntArray =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val types = WindowInsets.Type.navigationBars() or WindowInsets.Type.tappableElement() or
                WindowInsets.Type.displayCutout()
            val edges = insets.getInsets(types)
            intArrayOf(edges.left, edges.right, edges.bottom)
        } else {
            @Suppress("DEPRECATION")
            intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }

    private companion object {
        /** ClipDescription.EXTRA_IS_SENSITIVE (API 33); apps set it on older versions too. */
        const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

        /** The strip's height (SuggestionStripView), and a password manager's chip in it. */
        const val STRIP_DP = 44

        /** What a field can ask capitals for: every letter, each word, each sentence. */
        const val CAPS_MODES = InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
            InputType.TYPE_TEXT_FLAG_CAP_WORDS or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        const val CHIP_DP = 36
        const val LETTERS = LayoutIds.LETTERS
        const val EDITING = LayoutIds.EDITING
    }
}

/** A key's letter in upper case, unless that is not one letter (ß stays ß, not SS). */
fun upperCase(text: String, locale: Locale): String {
    val upper = text.uppercase(locale)
    return if (upper.codePointCount(0, upper.length) == text.codePointCount(0, text.length)) upper else text
}
