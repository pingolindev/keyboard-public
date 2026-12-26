// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper

/** What the tools row of the strip offers. */
enum class Tool(val icon: Int, val label: Int, val checkable: Boolean) {
    INCOGNITO(R.drawable.ic_incognito, R.string.tool_incognito, true),
    TEXT_EDITING(R.drawable.ic_text_editing, R.string.tool_text_editing, false),
    TERMINAL(R.drawable.ic_terminal, R.string.tool_terminal, true),
    CLIPBOARD(R.drawable.ic_clipboard, R.string.tool_clipboard, false),
    SETTINGS(R.drawable.ic_settings, R.string.tool_settings, false),
}

/**
 * The strip above the keys: a tools button, then three words, the middle one
 * being what a space will do, and a microphone that starts voice typing. An
 * autocorrection shows in bold; the typed word it would replace shows in
 * quotes, so a tap keeps it. The tools button swaps the words for the tools
 * row. In incognito the strip is tinted and the button shows the incognito
 * mark. Holding a word the keyboard learned from the user asks whether to
 * forget it: the strip shows the question and a Forget button, and the tools
 * button cancels.
 */
@SuppressLint("ViewConstructor") // only KeyboardService creates it, in code
class SuggestionStripView(
    context: Context,
    private val onPick: (Slot) -> Unit,
    private val onTool: (Tool) -> Unit,
    private val onMicrophone: () -> Unit,
    /** The user chose to forget a word the keyboard learned from them. */
    private val onForget: (String) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val stripHeight = (44 * density).toInt()
    private val padding = 8 * density
    private val iconSize = (24 * density).toInt()
    private var strip = Strip.EMPTY
    private var toolsOpen = false
    private var incognito = false
    private var checked: Set<Tool> = emptySet()
    private var microphone = false
    private var pressed = NONE
    private val rect = RectF()

    /** The word the strip asks about forgetting, or null. */
    private var forgetting: String? = null

    /** The press became a long press: lifting the finger picks nothing. */
    private var held = false
    private val hold = Runnable {
        val word = slotAt(pressed)?.takeIf { it.own }?.text ?: return@Runnable
        held = true
        KeyFeedback.longPress(this)
        ask(word)
    }

    private var labelColor = 0
    private var accentColor = 0
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 17f, resources.displayMetrics)
    }
    private val boldPaint = TextPaint(textPaint).apply { typeface = Typeface.DEFAULT_BOLD }
    private val dividerPaint = Paint()
    private val pressedPaint = Paint()
    private val checkedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var backgroundColor = 0
    private var incognitoColor = 0
    private val icons = HashMap<Int, Drawable>()

    private val accessibility = StripAccessibility()

    init {
        ViewCompat.setAccessibilityDelegate(this, accessibility)
        setTheme(KeyboardTheme.LIGHT)
    }

    fun setTheme(theme: KeyboardTheme) {
        labelColor = theme.label
        accentColor = theme.accent
        textPaint.color = theme.label
        boldPaint.color = theme.label
        dividerPaint.color = theme.functionKey
        pressedPaint.color = theme.pressed
        checkedPaint.color = theme.functionKey
        backgroundColor = theme.background
        incognitoColor = theme.incognito
        invalidate()
    }

    fun show(strip: Strip) {
        if (strip == this.strip) return
        this.strip = strip
        // The word under the finger is another one now; the buttons at the ends stay.
        if (!toolsOpen && pressed != BUTTON && pressed != MICROPHONE) pressed = NONE
        changed()
    }

    /** Marks the strip: nothing is learned here and learned words are not used. */
    fun setIncognito(on: Boolean) {
        if (incognito == on) return
        incognito = on
        changed()
    }

    /** Whether the microphone shows: not in password and number fields. */
    fun setMicrophone(on: Boolean) {
        if (microphone == on) return
        microphone = on
        changed()
    }

    /** The tools shown as switched on. */
    fun setChecked(tools: Set<Tool>) {
        if (checked == tools) return
        checked = tools
        changed()
    }

    /** Back to the words: the tools row or a question about forgetting goes. */
    fun closeTools() {
        if (!toolsOpen && forgetting == null) return
        toolsOpen = false
        forgetting = null
        pressed = NONE
        changed()
    }

    private fun ask(word: String) {
        forgetting = word
        toolsOpen = false
        pressed = NONE
        changed()
        // With TalkBack on, the question is read out.
        accessibility.getAccessibilityNodeProvider(this)?.performAction(QUESTION, AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    private fun changed() {
        invalidate()
        accessibility.invalidateRoot()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), stripHeight)
    }

    private val rtl: Boolean get() = layoutDirection == LAYOUT_DIRECTION_RTL

    private fun cells(): Int = if (toolsOpen) TOOLS.size else SLOTS

    private fun geometry() = StripGeometry(width.toFloat(), height.toFloat(), rtl, microphone, cells())

    /** The question about forgetting: the first two cells; the Forget button: the last. */
    private fun questionBounds(out: RectF) {
        bounds(if (rtl) 2 else 1, out)
        val first = out.left
        bounds(if (rtl) 3 else 2, out)
        out.set(minOf(first, out.left), 0f, maxOf(first + out.width(), out.right), height.toFloat())
    }

    private fun forgetBounds(out: RectF) = bounds(if (rtl) 1 else SLOTS, out)

    private fun bounds(id: Int, out: RectF) {
        val strip = geometry()
        out.set(strip.left(id), 0f, strip.right(id), height.toFloat())
    }

    private fun itemAt(x: Float): Int {
        val item = geometry().itemAt(x)
        if (forgetting == null || item == BUTTON || item == MICROPHONE) return item
        forgetBounds(rect)
        return if (x >= rect.left && x < rect.right) FORGET else QUESTION
    }

    /** The word in cell [id]; the middle stays in the middle. */
    private fun slotAt(id: Int): Slot? {
        if (toolsOpen || forgetting != null || id == BUTTON || id > SLOTS) return null
        val index = id - 1
        return strip.slots.getOrNull(if (rtl) SLOTS - 1 - index else index)
    }

    /** The tool in cell [id], the first next to the button. */
    private fun toolAt(id: Int): Tool? {
        if (!toolsOpen || forgetting != null || id == BUTTON || id > TOOLS.size) return null
        val index = id - 1
        return TOOLS.getOrNull(if (rtl) TOOLS.size - 1 - index else index)
    }

    private fun hasItem(id: Int): Boolean = when {
        id == MICROPHONE -> microphone
        forgetting != null -> id == BUTTON || id == FORGET
        else -> id == BUTTON || slotAt(id) != null || toolAt(id) != null
    }

    private fun buttonIcon(): Int = when {
        toolsOpen || forgetting != null -> R.drawable.ic_tools_close
        incognito -> R.drawable.ic_incognito
        else -> R.drawable.ic_tools_open
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(if (incognito) incognitoColor else backgroundColor)
        bounds(BUTTON, rect)
        if (pressed == BUTTON) canvas.drawRect(rect, pressedPaint)
        drawIcon(canvas, buttonIcon(), rect, labelColor)
        if (microphone) {
            bounds(MICROPHONE, rect)
            if (pressed == MICROPHONE) canvas.drawRect(rect, pressedPaint)
            drawIcon(canvas, R.drawable.ic_mic, rect, labelColor)
        }
        val word = forgetting
        if (word != null) {
            drawQuestion(canvas, word)
            return
        }
        for (id in 1..cells()) {
            bounds(id, rect)
            if (id == pressed && hasItem(id)) canvas.drawRect(rect, pressedPaint)
            val tool = toolAt(id)
            if (tool != null) {
                val on = tool in checked
                if (on) {
                    val inset = 4 * density
                    canvas.drawRoundRect(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset, 8 * density, 8 * density, checkedPaint)
                }
                drawIcon(canvas, tool.icon, rect, if (on) accentColor else labelColor)
                continue
            }
            if (id > 1) canvas.drawRect(rect.left, height * 0.25f, rect.left + density, height * 0.75f, dividerPaint)
            val slot = slotAt(id) ?: continue
            val paint = if (slot.role == Slot.Role.AUTOCORRECT) boldPaint else textPaint
            // A long word is drawn narrower before it is cut.
            val room = rect.width() - 2 * padding
            paint.textScaleX = (room / paint.measureText(display(slot))).coerceIn(NARROWEST, 1f)
            val label = TextUtils.ellipsize(display(slot), paint, room, TextUtils.TruncateAt.END)
            val baseline = height / 2f - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText(label, 0, label.length, rect.centerX(), baseline, paint)
            paint.textScaleX = 1f
        }
    }

    private fun drawQuestion(canvas: Canvas, word: String) {
        val baseline = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        questionBounds(rect)
        val question = TextUtils.ellipsize(context.getString(R.string.forget_question, word), textPaint, rect.width() - 2 * padding, TextUtils.TruncateAt.MIDDLE)
        canvas.drawText(question, 0, question.length, rect.centerX(), baseline, textPaint)
        forgetBounds(rect)
        if (pressed == FORGET) canvas.drawRect(rect, pressedPaint)
        val inset = 6 * density
        canvas.drawRoundRect(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset, 8 * density, 8 * density, checkedPaint)
        boldPaint.color = accentColor
        canvas.drawText(context.getString(R.string.forget_button), rect.centerX(), baseline, boldPaint)
        boldPaint.color = labelColor
    }

    private fun drawIcon(canvas: Canvas, res: Int, area: RectF, color: Int) {
        val icon = icons.getOrPut(res) { requireNotNull(context.getDrawable(res)).mutate() }
        val left = (area.centerX() - iconSize / 2f).toInt()
        val top = (area.centerY() - iconSize / 2f).toInt()
        icon.setBounds(left, top, left + iconSize, top + iconSize)
        icon.setTint(color)
        icon.draw(canvas)
    }

    private fun display(slot: Slot): String =
        if (slot.role == Slot.Role.TYPED) "“${slot.text}”" else slot.text

    private fun describe(id: Int): String {
        if (id == MICROPHONE) return context.getString(R.string.tool_voice)
        forgetting?.let { word ->
            return when (id) {
                BUTTON -> context.getString(android.R.string.cancel)
                FORGET -> context.getString(R.string.forget_button)
                else -> context.getString(R.string.forget_question, word)
            }
        }
        if (id == BUTTON) {
            return context.getString(
                when {
                    toolsOpen -> R.string.tools_close
                    incognito -> R.string.tools_incognito
                    else -> R.string.tools
                },
            )
        }
        toolAt(id)?.let { return context.getString(it.label) }
        val slot = slotAt(id) ?: return ""
        return if (slot.role == Slot.Role.EMOJI) context.getString(R.string.emoji_suggestion, slot.text) else display(slot)
    }

    private fun activate(id: Int) {
        if (id == MICROPHONE) {
            closeTools()
            onMicrophone()
            return
        }
        val word = forgetting
        if (word != null) {
            closeTools()
            if (id == FORGET) onForget(word)
            return
        }
        if (id == BUTTON) {
            toolsOpen = !toolsOpen
            changed()
            return
        }
        val tool = toolAt(id)
        if (tool != null) {
            if (!tool.checkable) closeTools()
            onTool(tool)
            return
        }
        slotAt(id)?.let(onPick)
    }

    @SuppressLint("ClickableViewAccessibility") // items are virtual views, see StripAccessibility
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val item = itemAt(event.x)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = item
                held = false
                if (slotAt(item)?.own == true) postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (item != pressed && pressed != NONE) {
                removeCallbacks(hold)
                pressed = NONE
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                val hit = item == pressed && hasItem(item) && !held
                pressed = NONE
                held = false
                invalidate()
                if (hit) {
                    KeyFeedback.tap(this)
                    activate(item)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                pressed = NONE
                held = false
                invalidate()
            }
        }
        return true
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        accessibility.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    private inner class StripAccessibility : ExploreByTouchHelper(this@SuggestionStripView) {
        private val box = Rect()
        private val area = RectF()

        override fun getVirtualViewAt(x: Float, y: Float): Int {
            val item = itemAt(x)
            return if (hasItem(item) || item == QUESTION) item else INVALID_ID
        }

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            virtualViewIds.add(BUTTON)
            if (forgetting != null) {
                virtualViewIds.add(QUESTION)
                virtualViewIds.add(FORGET)
            } else {
                for (id in 1..cells()) if (hasItem(id)) virtualViewIds.add(id)
            }
            if (microphone) virtualViewIds.add(MICROPHONE)
        }

        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            node.className = Button::class.java.name
            node.contentDescription = describe(virtualViewId)
            toolAt(virtualViewId)?.takeIf { it.checkable }?.let {
                node.isCheckable = true
                node.isChecked = it in checked
            }
            when {
                forgetting != null && virtualViewId == QUESTION -> questionBounds(area)
                forgetting != null && virtualViewId == FORGET -> forgetBounds(area)
                else -> bounds(virtualViewId, area)
            }
            box.set(area.left.toInt(), 0, area.right.toInt(), height.coerceAtLeast(1))
            @Suppress("DEPRECATION") // ExploreByTouchHelper still needs bounds in the parent
            node.setBoundsInParent(box)
            if (forgetting != null && virtualViewId == QUESTION) node.className = android.widget.TextView::class.java.name
            if (hasItem(virtualViewId)) node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
            // A word the keyboard learned from the user can be forgotten from here too.
            if (slotAt(virtualViewId)?.own == true) {
                node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(R.id.action_forget_word, context.getString(R.string.action_forget_word)))
            }
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (action == R.id.action_forget_word) {
                val word = slotAt(virtualViewId)?.takeIf { it.own }?.text ?: return false
                ask(word)
                return true
            }
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK || !hasItem(virtualViewId)) return false
            activate(virtualViewId)
            sendEventForVirtualView(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED)
            return true
        }
    }

    private companion object {
        const val SLOTS = 3
        const val BUTTON = StripGeometry.BUTTON
        const val MICROPHONE = StripGeometry.MICROPHONE
        const val NONE = -1

        /** The question about forgetting a word, and its Forget button. */
        const val QUESTION = 100
        const val FORGET = 101

        /** How narrow a long word gets before it is cut. */
        const val NARROWEST = 0.8f
        val TOOLS = Tool.entries
    }
}
