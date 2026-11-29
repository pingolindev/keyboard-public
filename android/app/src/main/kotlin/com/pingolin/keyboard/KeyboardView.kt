// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import com.pingolin.keyboard.engine.EditCommand
import com.pingolin.keyboard.engine.Key
import com.pingolin.keyboard.engine.KeyAction
import com.pingolin.keyboard.engine.KeyCenter
import com.pingolin.keyboard.engine.KeyboardLayout
import com.pingolin.keyboard.engine.ModifierKey
import java.util.Locale
import kotlin.math.abs

/**
 * Draws a layout from the engine and turns touches into key actions. Keys act
 * when the finger lifts, with the point where it lifted (null for TalkBack and
 * key repeat); Delete and the arrows act at once and repeat while held. Delete
 * held down deletes whole words, faster and faster. A long press on a key
 * with alternates (accented letters, other quotes, the top row's digits)
 * shows them in a row over it: the finger slides to one and lifts to type it.
 * A pressed letter shows in a box above the finger. A finger sliding along
 * Space moves the cursor.
 * Ctrl, Alt and Select show whether they are on or locked. [onKeysPlaced]
 * gets the centers and sizes of the keys that type text, and of Space,
 * whenever they move, for the touch model.
 */
@SuppressLint("ViewConstructor") // only KeyboardService creates it, in code
class KeyboardView(
    context: Context,
    private val onKey: (KeyAction, PointF?) -> Unit,
    private val onKeysPlaced: (List<KeyCenter>) -> Unit,
    /** A long press on Space: the next language. */
    private val onSpaceLongPress: () -> Unit,
    /** A glide: the finger slid from a letter over the keys (glide typing). */
    private val onGlide: (List<GlidePoint>) -> Unit,
    /** The path so far of a glide still under the finger, a few times a second. */
    private val onGlideMove: (List<GlidePoint>) -> Unit,
    /** A glide ended without a word (a second finger, a touch taken away). */
    private val onGlideCancel: () -> Unit,
    /** Delete held down: the next word goes. */
    private val onDeleteWord: () -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private var rowHeight = ROW_DP * density
    private var heightScale = 1f

    /** The height of what the window shows above the keys (the strip), for a low screen's row height. */
    var above = 0
        set(value) {
            field = value
            sizeRows()
        }
    private val gap = 3f * density
    private val corner = 6f * density

    private var backgroundColor = 0
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val functionKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lockPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val spacePaint = Paint(labelPaint)
    private val wordPaint = Paint(labelPaint)
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.RIGHT }
    private val popupPaint = Paint(labelPaint)
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 5 * resources.displayMetrics.density
    }
    private val trail = Path()
    private val emojiIcon = requireNotNull(context.getDrawable(R.drawable.ic_emoji)).mutate()
    private var iconSize = ICON_DP * density

    /** Glide typing: a touch that starts on a letter and slides becomes a glide. */
    private var glideEnabled = false
    private var glideFrom: PointF? = null
    private var glideKeyWidth = 0f
    private var gliding = false
    private val glidePoints = ArrayList<GlidePoint>()
    private var glideShownAt = 0L

    private var layout: KeyboardLayout? = null
    private var keys: List<Key> = emptyList()
    private var cells: List<KeyRect> = emptyList()
    private var drawRects: List<RectF> = emptyList()
    private var shift = ShiftState.OFF
    private var locale: Locale = Locale.ROOT
    private var spaceLabel = ""
    private var onKeys: Set<KeyAction> = emptySet()
    private var lockedKeys: Set<KeyAction> = emptySet()

    private var pressed = -1
    private var pointerId = -1
    private var longPressed = false
    private val touch = PointF()
    private val spaceHeld = Runnable {
        longPressed = true
        KeyFeedback.longPress(this)
        onSpaceLongPress()
    }

    /** A long press on a key with alternates: what they type, how they show, where, and the one picked. */
    private var offerTexts: List<String> = emptyList()
    private var offers: List<String> = emptyList()
    private val offerRects = ArrayList<RectF>()
    private val offerPanel = RectF()
    private var offerIndex = 0

    /** Where the finger was when the offers came up: it picks another only once it has moved. */
    private var offerFrom = Float.NaN
    private val offerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val offerEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val offerPicked = Paint(Paint.ANTI_ALIAS_FLAG)
    private val offerHeld = Runnable { showOffers() }

    /** A pressed letter shows above the finger. Off where the user says so, and in passwords. */
    var popupEnabled = true
        set(value) {
            field = value
            if (!value) hidePopup(linger = false)
        }

    /** The key whose letter shows above it, or -1. */
    private var popupKey = -1
    private val popupBox = RectF()
    private val popupGone = Runnable {
        popupKey = -1
        refloat()
    }

    /**
     * The pressed key's letter and a key's long-press offers, drawn over the
     * whole keyboard window: above the top row they reach into the strip.
     */
    private val floating = object : Drawable() {
        override fun draw(canvas: Canvas) {
            if (offers.isEmpty() && popupKey < 0) return
            val saved = canvas.save()
            canvas.translate(left.toFloat(), top.toFloat())
            drawFloating(canvas)
            canvas.restoreToCount(saved)
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(filter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** A finger on Space: where its slide counts from, and whether it moves the cursor. */
    private var slideFrom = Float.NaN
    private var sliding = false
    /** Delete held down deletes words; off where the field takes raw keys, as terminals do. */
    var holdDeletesWords = true

    private var repeating: KeyAction? = null
    private var repeated = 0
    private val repeat = object : Runnable {
        override fun run() {
            val action = repeating ?: return
            if (action == KeyAction.Backspace && holdDeletesWords) {
                KeyFeedback.tap(this@KeyboardView, AudioManager.FX_KEYPRESS_DELETE)
                onDeleteWord()
                postDelayed(this, KeyRepeat.wordInterval(repeated++))
            } else {
                onKey(action, null)
                postDelayed(this, KeyRepeat.INTERVAL_MS)
            }
        }
    }

    private val accessibility = KeyboardAccessibility(this)

    init {
        ViewCompat.setAccessibilityDelegate(this, accessibility)
        setStyle(KeyboardTheme.LIGHT, 100)
    }

    /** The colors, and the height as a percentage of the usual one. */
    fun setStyle(theme: KeyboardTheme, heightPercent: Int) {
        backgroundColor = theme.background
        trailPaint.color = theme.accent
        trailPaint.alpha = 200
        keyPaint.color = theme.key
        functionKeyPaint.color = theme.functionKey
        pressedPaint.color = theme.pressed
        lockPaint.color = theme.label
        offerPaint.color = theme.functionKey
        offerEdge.color = theme.label
        offerEdge.alpha = 70
        offerEdge.strokeWidth = density
        offerPicked.color = theme.accent
        offerPicked.alpha = 90
        heightScale = heightPercent.coerceIn(KeyboardSettings.MIN_HEIGHT, KeyboardSettings.MAX_HEIGHT) / 100f
        emojiIcon.setTint(theme.label)
        for (paint in listOf(labelPaint, spacePaint, wordPaint, popupPaint)) paint.color = theme.label
        hintPaint.color = theme.label
        hintPaint.alpha = 150
        sizeRows()
    }

    /**
     * The rows' height: the user's, and lower on a phone held on its side,
     * where the usual keys would leave the app a strip of the screen.
     */
    private fun sizeRows() {
        val rows = layout?.rows?.size ?: DEFAULT_ROWS
        val metrics = resources.displayMetrics
        val usual = ROW_DP * density
        val fitted = KeyGeometry.rowHeight(
            usual, rows, metrics.widthPixels.toFloat(), metrics.heightPixels.toFloat(), above.toFloat(), MIN_ROW_DP * density,
        )
        rowHeight = fitted * heightScale
        // Labels grow and shrink with the keys, within limits.
        val text = (rowHeight / usual).coerceIn(0.85f, 1.15f)
        iconSize = ICON_DP * density * text
        for ((paint, sp) in listOf(labelPaint to 22f, spacePaint to 14f, wordPaint to 15f, hintPaint to 10f, popupPaint to 28f)) {
            paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp * text, metrics)
        }
        requestLayout()
        placeKeys()
        invalidate()
    }

    val keyCount: Int get() = keys.size

    /**
     * Shows [layout]. Letters are shown in upper case the way [locale] writes
     * them (Turkish i becomes İ); [spaceLabel] names the language on Space.
     */
    fun show(layout: KeyboardLayout, shift: ShiftState, locale: Locale = Locale.ROOT, spaceLabel: String = "") {
        removeCallbacks(repeat)
        removeCallbacks(spaceHeld)
        removeCallbacks(offerHeld)
        val rows = this.layout?.rows?.size
        this.layout = layout
        keys = layout.rows.flatten()
        this.shift = shift
        this.locale = locale
        this.spaceLabel = spaceLabel
        // A glide over the keys that were: given up.
        endGlide()
        pressed = -1
        pointerId = -1
        sliding = false
        slideFrom = Float.NaN
        offers = emptyList()
        hidePopup(linger = false)
        // More or fewer rows: on a low screen their height follows.
        if (rows != layout.rows.size) sizeRows()
        requestLayout()
        placeKeys()
        invalidate()
        accessibility.invalidateRoot()
    }

    fun setShift(shift: ShiftState) {
        if (this.shift == shift) return
        this.shift = shift
        invalidate()
        accessibility.invalidateRoot()
    }

    /** Glide typing on or off (off in passwords and other plain fields). */
    fun setGlideEnabled(on: Boolean) {
        glideEnabled = on
        if (!on) endGlide()
    }

    /** The glide is over; [typed] when its word is about to be typed. */
    private fun endGlide(typed: Boolean = false) {
        glideFrom = null
        if (gliding) {
            gliding = false
            invalidate()
            if (!typed) onGlideCancel()
        }
        glidePoints.clear()
    }

    private fun addGlidePoint(x: Float, y: Float) {
        if (glidePoints.size < MAX_GLIDE_POINTS) glidePoints += GlidePoint(x, y)
    }

    /** Ctrl, Alt or Select keys that are [on] for the next key, or [locked]. */
    fun setKeyStates(on: Set<KeyAction>, locked: Set<KeyAction>) {
        if (on == onKeys && locked == lockedKeys) return
        onKeys = on
        lockedKeys = locked
        invalidate()
        accessibility.invalidateRoot()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rows = layout?.rows?.size ?: DEFAULT_ROWS
        val height = (rows * rowHeight).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        placeKeys()
    }

    private fun placeKeys() {
        val rows = layout?.rows ?: return
        cells = KeyGeometry.place(rows.map { row -> row.map { it.width } }, width.toFloat(), rowHeight, paddingTop.toFloat())
        drawRects = cells.map { RectF(it.left + gap / 2, it.top + gap / 2, it.right - gap / 2, it.bottom - gap / 2) }
        if (cells.isNotEmpty()) onKeysPlaced(letterKeys())
    }

    /**
     * The keys that type text, for the touch model, and the space bar as a
     * key that types a space: a letter hit just above the bar between two
     * words is read as the space that was meant.
     */
    private fun letterKeys(): List<KeyCenter> = keys.zip(cells).mapNotNull { (key, cell) ->
        val text = when (val action = key.action) {
            is KeyAction.Text -> action.text
            KeyAction.Space -> " "
            else -> return@mapNotNull null
        }
        KeyCenter(text, cell.centerX, cell.centerY, cell.right - cell.left, cell.bottom - cell.top)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(backgroundColor)
        keys.forEachIndexed { index, key ->
            val rect = drawRects.getOrNull(index) ?: return@forEachIndexed
            val paint = when {
                index == pressed || key.action in onKeys || key.action in lockedKeys -> pressedPaint
                key.action is KeyAction.Text || key.action == KeyAction.Space -> keyPaint
                else -> functionKeyPaint
            }
            canvas.drawRoundRect(rect, corner, corner, paint)
            if (key.action in lockedKeys) {
                // Locked: a bar under the label, as caps lock has its own glyph.
                val bar = 2 * density
                canvas.drawRect(rect.centerX() - 6 * density, rect.bottom - 6 * density, rect.centerX() + 6 * density, rect.bottom - 6 * density + bar, lockPaint)
            }
            val label = labelFor(key)
            val labelPaint = when {
                key.action == KeyAction.Space -> spacePaint
                label.codePointCount(0, label.length) > 2 -> wordPaint
                else -> labelPaint
            }
            if (label.isNotEmpty()) {
                val baseline = rect.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2f
                canvas.drawText(label, rect.centerX(), baseline, labelPaint)
            }
            if (key.hint.isNotEmpty()) {
                // What a long press types, small in the corner.
                canvas.drawText(key.hint, rect.right - 4 * density, rect.top + 3 * density - hintPaint.ascent(), hintPaint)
            }
            if (key.action == KeyAction.Emoji) {
                val left = (rect.centerX() - iconSize / 2).toInt()
                val top = (rect.centerY() - iconSize / 2).toInt()
                emojiIcon.setBounds(left, top, left + iconSize.toInt(), top + iconSize.toInt())
                emojiIcon.draw(canvas)
            }
        }
        if (gliding && glidePoints.size > 1) {
            trail.rewind()
            trail.moveTo(glidePoints[0].x, glidePoints[0].y)
            for (i in 1 until glidePoints.size) trail.lineTo(glidePoints[i].x, glidePoints[i].y)
            canvas.drawPath(trail, trailPaint)
        }
    }

    /** In this view's coordinates; above the top row y is negative. */
    private fun drawFloating(canvas: Canvas) {
        if (offers.isNotEmpty()) {
            canvas.drawRoundRect(offerPanel, corner, corner, offerPaint)
            canvas.drawRoundRect(offerPanel, corner, corner, offerEdge)
            offerRects.forEachIndexed { i, r ->
                if (i == offerIndex) {
                    canvas.drawRoundRect(r.left + gap / 2, r.top + gap / 2, r.right - gap / 2, r.bottom - gap / 2, corner, corner, offerPicked)
                }
                val baseline = r.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2f
                canvas.drawText(offers[i], r.centerX(), baseline, labelPaint)
            }
            return
        }
        val key = keys.getOrNull(popupKey) ?: return
        val cell = cells.getOrNull(popupKey) ?: return
        val box = KeyGeometry.popup(cell, rowHeight, width.toFloat(), top.toFloat(), POPUP_MIN_DP * density)
        popupBox.set(box.left + gap / 2, box.top + gap / 2, box.right - gap / 2, box.bottom - gap / 2)
        canvas.drawRoundRect(popupBox, corner, corner, offerPaint)
        canvas.drawRoundRect(popupBox, corner, corner, offerEdge)
        val baseline = popupBox.centerY() - (popupPaint.descent() + popupPaint.ascent()) / 2f
        canvas.drawText(labelFor(key), popupBox.centerX(), baseline, popupPaint)
    }

    /** What floats over the keys changed: the window around the keys draws it. */
    private fun refloat() {
        val host = parent as? View ?: return
        floating.setBounds(0, 0, host.width, host.height)
        floating.invalidateSelf()
    }

    private fun showPopup(index: Int) {
        removeCallbacks(popupGone)
        val wanted = if (popupEnabled && hasPopup(index)) index else -1
        if (wanted == popupKey) return
        popupKey = wanted
        refloat()
    }

    /** With [linger], a quick tap's letter still shows for a moment. */
    private fun hidePopup(linger: Boolean) {
        removeCallbacks(popupGone)
        if (popupKey < 0) return
        if (linger) postDelayed(popupGone, POPUP_LINGER_MS) else popupGone.run()
    }

    /** Letters and signs on keys of a letter's size; not the large keys of the number pads. */
    private fun hasPopup(index: Int): Boolean {
        val key = keys.getOrNull(index) ?: return false
        return key.action is KeyAction.Text && key.width <= POPUP_MAX_WIDTH && key.label.codePointCount(0, key.label.length) <= 2
    }

    @SuppressLint("ClickableViewAccessibility") // keys are virtual views, see KeyboardAccessibility
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (gliding) {
                    // A second finger ends a glide without typing.
                    endGlide()
                    pressed = -1
                    pointerId = -1
                    return true
                }
                endGlide()
                // A second finger types the key under the first one straight away.
                release(commit = true)
                val index = event.actionIndex
                pointerId = event.getPointerId(index)
                touch.set(event.getX(index), event.getY(index))
                val key = indexAt(touch.x, touch.y)
                press(key)
                slideFrom = if (keys.getOrNull(key)?.action == KeyAction.Space) touch.x else Float.NaN
                if (glideEnabled && isLetterKey(key)) {
                    glideFrom = PointF(touch.x, touch.y)
                    glideKeyWidth = cells[key].right - cells[key].left
                    addGlidePoint(touch.x, touch.y)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointerId)
                if (index >= 0) touch.set(event.getX(index), event.getY(index))
                if (offers.isNotEmpty()) {
                    pickOffer(touch.x)
                    return true
                }
                val from = glideFrom
                if (index >= 0 && from != null) {
                    for (h in 0 until event.historySize) addGlidePoint(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
                    addGlidePoint(touch.x, touch.y)
                    if (!gliding && Math.hypot((touch.x - from.x).toDouble(), (touch.y - from.y).toDouble()) > GLIDE_START * glideKeyWidth) {
                        gliding = true
                        glideShownAt = event.eventTime
                        removeCallbacks(repeat)
                        removeCallbacks(spaceHeld)
                        removeCallbacks(offerHeld)
                        pressed = -1
                        hidePopup(linger = false)
                    }
                    if (gliding) {
                        if (event.eventTime - glideShownAt >= GLIDE_SHOW_MS) {
                            glideShownAt = event.eventTime
                            onGlideMove(glidePoints.toList())
                        }
                        invalidate()
                        return true
                    }
                }
                if (index >= 0 && slide(touch.x)) return true
                if (index >= 0 && pressed >= 0 && !repeats(keys[pressed].action)) {
                    val key = indexAt(touch.x, touch.y)
                    if (key != pressed) {
                        removeCallbacks(spaceHeld)
                        removeCallbacks(offerHeld)
                        pressed = key
                        showPopup(key)
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                if (event.getPointerId(event.actionIndex) == pointerId) {
                    touch.set(event.getX(event.actionIndex), event.getY(event.actionIndex))
                    if (gliding) {
                        addGlidePoint(touch.x, touch.y)
                        val points = glidePoints.toList()
                        endGlide(typed = true)
                        pointerId = -1
                        onGlide(points)
                    } else {
                        endGlide()
                        release(commit = true)
                    }
                }
            MotionEvent.ACTION_CANCEL -> {
                endGlide()
                release(commit = false)
            }
        }
        return true
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        accessibility.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as? ViewGroup)?.overlay?.add(floating)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(repeat)
        removeCallbacks(spaceHeld)
        removeCallbacks(offerHeld)
        removeCallbacks(popupGone)
        offers = emptyList()
        popupKey = -1
        (parent as? ViewGroup)?.overlay?.remove(floating)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // Another panel takes the keys' place: nothing of theirs stays over it.
        if (visibility != VISIBLE && (popupKey >= 0 || offers.isNotEmpty())) {
            offers = emptyList()
            hidePopup(linger = false)
            refloat()
        }
    }

    /**
     * A finger that slides along Space moves the cursor, a character for
     * every [SLIDE_STEP_DP], and types no space when it lifts. Not after the
     * long press that changed the language.
     */
    private fun slide(x: Float): Boolean {
        if (slideFrom.isNaN() || longPressed || keys.getOrNull(pressed)?.action != KeyAction.Space) return false
        val step = SLIDE_STEP_DP * density
        if (!sliding) {
            val start = SLIDE_START_DP * density
            if (abs(x - slideFrom) < start) return false
            sliding = true
            removeCallbacks(spaceHeld)
            // The first step comes with the start.
            slideFrom += (if (x > slideFrom) 1 else -1) * (start - step)
        }
        val steps = ((x - slideFrom) / step).toInt()
        if (steps != 0) {
            slideFrom += steps * step
            val arrow = KeyAction.Edit(if (steps > 0) EditCommand.RIGHT else EditCommand.LEFT)
            repeat(abs(steps)) { onKey(arrow, null) }
            KeyFeedback.step(this)
        }
        return true
    }

    fun indexAt(x: Float, y: Float): Int = KeyGeometry.nearest(cells, x, y)

    /** Whether key [index] is Space, which switches language when there are several. */
    fun isLanguageKey(index: Int): Boolean = spaceLabel.isNotEmpty() && keys.getOrNull(index)?.action == KeyAction.Space

    /** The next language, as a long press on Space does. TalkBack uses this. */
    fun nextLanguage() = onSpaceLongPress()

    /** Acts as if key [index] were tapped. TalkBack uses this. */
    fun performKey(index: Int) {
        keys.getOrNull(index)?.let { onKey(it.action, null) }
    }

    fun keyBounds(index: Int, out: Rect) {
        val cell = cells.getOrNull(index)
        if (cell == null) out.set(0, 0, 1, 1) else out.set(cell.left.toInt(), cell.top.toInt(), cell.right.toInt(), cell.bottom.toInt())
    }

    /** What TalkBack reads for key [index]. */
    fun describe(index: Int): String {
        val key = keys.getOrNull(index) ?: return ""
        return when (val action = key.action) {
            is KeyAction.Text -> labelFor(key)
            KeyAction.Shift -> context.getString(if (shift == ShiftState.LOCKED) R.string.key_caps_lock else R.string.key_shift)
            KeyAction.Backspace -> context.getString(R.string.key_delete)
            KeyAction.Enter -> context.getString(R.string.key_enter)
            KeyAction.Space -> if (spaceLabel.isEmpty()) {
                context.getString(R.string.key_space)
            } else {
                context.getString(R.string.key_space_language, spaceLabel)
            }
            is KeyAction.SwitchLayout -> context.getString(
                when (action.layoutId) {
                    LayoutIds.LETTERS -> R.string.key_letters
                    LayoutIds.MORE_SYMBOLS -> R.string.key_more_symbols
                    else -> R.string.key_symbols
                },
            )
            is KeyAction.Edit -> withState(context.getString(editName(action.command)), action)
            is KeyAction.Modifier -> withState(
                context.getString(if (action.key == ModifierKey.CTRL) R.string.key_ctrl else R.string.key_alt),
                action,
            )
            KeyAction.Emoji -> context.getString(R.string.key_emoji)
        }
    }

    private fun withState(name: String, action: KeyAction): String = when (action) {
        in lockedKeys -> context.getString(R.string.key_state_locked, name)
        in onKeys -> context.getString(R.string.key_state_on, name)
        else -> name
    }

    private fun editName(command: EditCommand): Int = when (command) {
        EditCommand.LEFT -> R.string.key_left
        EditCommand.RIGHT -> R.string.key_right
        EditCommand.UP -> R.string.key_up
        EditCommand.DOWN -> R.string.key_down
        EditCommand.HOME -> R.string.key_home
        EditCommand.END -> R.string.key_end
        EditCommand.PAGE_UP -> R.string.key_page_up
        EditCommand.PAGE_DOWN -> R.string.key_page_down
        EditCommand.FORWARD_DELETE -> R.string.key_forward_delete
        EditCommand.ESCAPE -> R.string.key_escape
        EditCommand.TAB -> R.string.key_tab
        EditCommand.SELECT -> R.string.key_select
        EditCommand.SELECT_ALL -> R.string.key_select_all
        EditCommand.CUT -> R.string.key_cut
        EditCommand.COPY -> R.string.key_copy
        EditCommand.PASTE -> R.string.key_paste
    }

    private fun editLabel(command: EditCommand): String = when (command) {
        EditCommand.LEFT -> "←"
        EditCommand.RIGHT -> "→"
        EditCommand.UP -> "↑"
        EditCommand.DOWN -> "↓"
        EditCommand.FORWARD_DELETE -> "⌦"
        EditCommand.PAGE_UP -> context.getString(R.string.label_page_up)
        EditCommand.PAGE_DOWN -> context.getString(R.string.label_page_down)
        EditCommand.ESCAPE -> context.getString(R.string.label_escape)
        else -> context.getString(editName(command))
    }

    private fun labelFor(key: Key): String = when (val action = key.action) {
        is KeyAction.Text -> if (shift == ShiftState.OFF) key.label else upperCase(key.label, locale)
        // A small Space (the number pads) shows what it is rather than the language.
        KeyAction.Space -> if (key.width >= LANGUAGE_SPACE) spaceLabel else "␣"
        KeyAction.Shift -> if (shift == ShiftState.LOCKED) "⇪" else "⇧"
        KeyAction.Backspace -> "⌫"
        KeyAction.Enter -> "⏎"
        is KeyAction.Edit -> editLabel(action.command)
        is KeyAction.Modifier -> context.getString(if (action.key == ModifierKey.CTRL) R.string.label_ctrl else R.string.label_alt)
        is KeyAction.SwitchLayout -> key.label
        // Drawn as an icon.
        KeyAction.Emoji -> ""
    }

    /** The press stayed on a key with alternates: they show over it, the likeliest picked. */
    private fun showOffers() {
        val index = pressed
        val key = keys.getOrNull(index) ?: return
        if (gliding || key.alternates.isEmpty()) return
        // From now on the finger picks an alternate: it starts no glide.
        glideFrom = null
        glidePoints.clear()
        offerTexts = key.alternates
        offers = key.alternates.map { if (shift == ShiftState.OFF) it else upperCase(it, locale) }
        offerIndex = 0
        offerFrom = touch.x
        placeOffers(cells[index])
        removeCallbacks(popupGone)
        popupKey = -1
        KeyFeedback.longPress(this)
        refloat()
    }

    /** One row of key-sized cells above the key; above the top row it reaches into the strip. */
    private fun placeOffers(cell: KeyRect) {
        val placed = KeyGeometry.offers(cell, offers.size, rowHeight, width.toFloat(), top.toFloat())
        offerRects.clear()
        placed.mapTo(offerRects) { RectF(it.left, it.top, it.right, it.bottom) }
        offerPanel.set(placed.minOf { it.left }, placed[0].top, placed.maxOf { it.right }, placed[0].bottom)
    }

    /** The alternate nearest the finger, once the finger has moved: a resting finger keeps the first. */
    private fun pickOffer(x: Float) {
        if (!offerFrom.isNaN()) {
            if (abs(x - offerFrom) < OFFER_SLOP_DP * density) return
            offerFrom = Float.NaN
        }
        val nearest = offerRects.indices.minByOrNull { abs(offerRects[it].centerX() - x) } ?: return
        if (nearest != offerIndex) {
            offerIndex = nearest
            refloat()
        }
    }

    /** A key that types a letter, where a glide may start. */
    private fun isLetterKey(index: Int): Boolean {
        val action = keys.getOrNull(index)?.action as? KeyAction.Text ?: return false
        return action.text.codePointCount(0, action.text.length) == 1 && Character.isLetter(action.text.codePointAt(0))
    }

    private fun repeats(action: KeyAction): Boolean =
        action == KeyAction.Backspace || (action is KeyAction.Edit && KeyCodes.repeats(action.command))

    private fun press(index: Int) {
        pressed = index
        longPressed = false
        sliding = false
        showPopup(index)
        if (index < 0) return
        KeyFeedback.tap(
            this,
            when (keys[index].action) {
                KeyAction.Backspace -> AudioManager.FX_KEYPRESS_DELETE
                KeyAction.Space -> AudioManager.FX_KEYPRESS_SPACEBAR
                KeyAction.Enter -> AudioManager.FX_KEYPRESS_RETURN
                else -> AudioManager.FX_KEYPRESS_STANDARD
            },
        )
        if (isLanguageKey(index)) postDelayed(spaceHeld, LONG_PRESS_MS)
        if (keys[index].alternates.isNotEmpty()) postDelayed(offerHeld, OFFER_PRESS_MS)
        val action = keys[index].action
        if (repeats(action)) {
            onKey(action, null)
            repeating = action
            repeated = 0
            postDelayed(repeat, KeyRepeat.DELAY_MS)
        }
        invalidate()
    }

    private fun release(commit: Boolean) {
        removeCallbacks(repeat)
        removeCallbacks(spaceHeld)
        removeCallbacks(offerHeld)
        val offered = if (offers.isNotEmpty()) offerTexts.getOrNull(offerIndex) else null
        if (offers.isNotEmpty()) {
            offers = emptyList()
            refloat()
        }
        hidePopup(linger = commit)
        val index = pressed
        val slid = sliding
        pressed = -1
        pointerId = -1
        sliding = false
        slideFrom = Float.NaN
        if (index < 0) return
        if (offered != null) {
            // Typed as if from the key itself, where the decoder expects its letter.
            if (commit) onKey(KeyAction.Text(offered), PointF(cells[index].centerX, cells[index].centerY))
            invalidate()
            return
        }
        val action = keys[index].action
        // A Space that changed the language or moved the cursor types no space.
        val held = (longPressed || slid) && action == KeyAction.Space
        longPressed = false
        if (commit && !repeats(action) && !held) onKey(action, PointF(touch.x, touch.y))
        invalidate()
    }

    private companion object {
        /** A touch that slides this many key widths from a letter is a glide. */
        const val GLIDE_START = 0.8
        const val MAX_GLIDE_POINTS = 2_000

        /** How often the strip shows what a glide under the finger gives so far. */
        const val GLIDE_SHOW_MS = 120L

        /** A row's height at 100%. */
        const val ROW_DP = 54f

        /** The lowest a row gets on a low screen. */
        const val MIN_ROW_DP = 32f

        /** A pressed letter's box is at least this wide, and shows this long after a quick tap. */
        const val POPUP_MIN_DP = 44f
        const val POPUP_LINGER_MS = 70L

        /** Keys wider than this (in key units) show no box. */
        const val POPUP_MAX_WIDTH = 1.3f

        /** How far a finger slides on Space before the cursor moves, and for each further character. */
        const val SLIDE_START_DP = 18f
        const val SLIDE_STEP_DP = 10f

        /** An icon on a key, at 100%. */
        const val ICON_DP = 24f
        const val DEFAULT_ROWS = 4
        const val LONG_PRESS_MS = 450L

        /** A Space at least this wide (in key units) names the language. */
        const val LANGUAGE_SPACE = 4f

        /** How long a press stays on a key before its alternates show. */
        const val OFFER_PRESS_MS = 350L

        /** How far the finger moves before it picks another alternate than the first. */
        const val OFFER_SLOP_DP = 6f
    }
}
