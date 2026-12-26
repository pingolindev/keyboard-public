// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import java.io.File

/**
 * Voice models the browser has downloaded. From Android 11 on, an app learns
 * whether a file it knows the name of is among the downloads, and its size, but
 * may read it only once the user picked it. That is enough to open the file
 * picker instead of offering the download again. Earlier versions say nothing.
 */
object VoiceDownloads {
    /** One of [models] in [folder], complete, or null. */
    fun find(models: List<VoiceModelFile>, folder: File): File? =
        models.firstNotNullOfOrNull { model ->
            names(model.file).map { File(folder, it) }.firstOrNull { it.length() == model.bytes }
        }

    /** What browsers call a file, and the same file downloaded again. */
    private fun names(file: String): List<String> {
        val name = file.substringBeforeLast('.')
        val ending = file.substringAfterLast('.')
        return listOf(file) + (1..3).flatMap { listOf("$name ($it).$ending", "$name($it).$ending", "$file ($it)") }
    }
}
