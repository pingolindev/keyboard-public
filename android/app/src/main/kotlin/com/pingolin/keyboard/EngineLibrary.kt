// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.os.Build
import android.os.Process
import java.io.File
import java.io.IOException

/**
 * Which build of the engine this phone loads. Newer 64-bit phones (the first
 * came in 2018) have dot product instructions, and the build for them runs the
 * largest voice model three times as fast.
 */
object EngineLibrary {
    /** Where the engine's bindings look for another library name. */
    private const val OVERRIDE = "uniffi.component.pingolin_keyboard_engine.libraryOverride"
    private const val DOT_PRODUCT = "pingolin_keyboard_engine_dotprod"

    /** What the faster build uses, as Linux names it. */
    private val NEEDED = listOf("asimddp", "fphp", "asimdhp")

    /** Whether this phone runs the faster build. */
    val isFast: Boolean by lazy {
        Process.is64Bit() && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && hasDotProduct(cpuInfo())
    }

    /** Call before the first use of the engine: its library is loaded once. */
    fun choose() {
        if (isFast) System.setProperty(OVERRIDE, DOT_PRODUCT)
    }

    /** Whether every core listed in [cpuInfo] (/proc/cpuinfo) has what the faster build uses. */
    fun hasDotProduct(cpuInfo: String): Boolean {
        val cores = cpuInfo.lines()
            .filter { it.startsWith("Features") }
            .map { it.substringAfter(':').trim().split(' ').toSet() }
        return cores.isNotEmpty() && cores.all { it.containsAll(NEEDED) }
    }

    private fun cpuInfo(): String = try {
        File("/proc/cpuinfo").readText()
    } catch (e: IOException) {
        ""
    }
}
