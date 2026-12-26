// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Copied text and learned words stay off the lock screen. The service needs a
 * phone to run, so these tests read its source.
 */
class LockScreenTest {
    private val service = File("src/main/kotlin/com/pingolin/keyboard/KeyboardService.kt").readText()

    private fun function(start: String): String {
        assertTrue(start, service.contains(start))
        return service.substringAfter(start).substringBefore("\n    }\n")
    }

    @Test
    fun copiedTextIsNotShownThere() {
        assertTrue(service.substringAfter("private fun isLocked(): Boolean =").substringBefore("\n\n").contains("isDeviceLocked"))
        val show = function("private fun showClipboard() {")
        assertTrue(show, show.contains("panel.show(clipboard.history.takeUnless { isLocked() }, theme(), keys.height)"))
        assertEquals("shown in one place", 1, Regex("""panel\.show\(clipboard""").findAll(service).count())
    }

    @Test
    fun learnedWordsAreNotUsedThereNorNewOnesLearned() {
        val policy = function("private fun policyFor(info: EditorInfo, unlocked: Boolean): InputPolicy {")
        assertTrue(policy, policy.contains("val personal = unlocked && !isLocked() && "))
        assertTrue(policy, policy.contains("personal = personal,"))
        assertTrue(policy, policy.contains("learn = personal && "))
    }

    /** Locking the phone takes no language away: a password needs the layout it was set with, an added one included. */
    @Test
    fun theLanguagesStay() {
        assertTrue(service.substringAfter("private fun isUnlocked(): Boolean =").substringBefore("\n\n").contains("isUserUnlocked"))
        assertTrue(function("override fun onStartInputView(info: EditorInfo, restarting: Boolean) {").contains("val unlocked = isUnlocked()\n"))
    }
}
