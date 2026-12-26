// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineLibraryTest {
    private val old = "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 cpuid"
    private val new = "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp"

    private fun info(vararg cores: String) = cores.withIndex().joinToString("\n") { (i, features) -> "processor\t: $i\n$features\nCPU part\t: 0xd05\n" }

    @Test
    fun theFasterBuildNeedsItsInstructionsOnEveryCore() {
        assertTrue(EngineLibrary.hasDotProduct(info(new, new)))
        assertFalse(EngineLibrary.hasDotProduct(info(old, old)))
        assertFalse(EngineLibrary.hasDotProduct(info(old, new)))
        assertFalse(EngineLibrary.hasDotProduct(""))
        // Dot product alone is not enough.
        assertFalse(EngineLibrary.hasDotProduct(info(new.replace(" asimdhp", ""))))
    }
}
