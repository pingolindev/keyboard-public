// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceDownloadsTest {
    @get:Rule
    val downloads = TemporaryFolder()

    private val models = listOf("voice-a.pkv" to 10L, "voice-b.pkv" to 20L).map { (file, bytes) ->
        VoiceModelFile(file, "", bytes, live = true, languages = emptySet(), name = file)
    }

    private fun download(name: String, bytes: Int) = File(downloads.root, name).writeBytes(ByteArray(bytes))

    private fun found(): String? = VoiceDownloads.find(models, downloads.root)?.name

    @Test
    fun aFinishedDownloadIsFoundByNameAndSize() {
        assertNull(found())
        // Half of it so far, and something else of that size.
        download("voice-b.pkv", 12)
        download("holiday.jpg", 20)
        assertNull(found())
        download("voice-b.pkv", 20)
        assertEquals("voice-b.pkv", found())
        // The better model comes first.
        download("voice-a.pkv", 10)
        assertEquals("voice-a.pkv", found())
    }

    @Test
    fun aFileDownloadedAgainIsFoundUnderItsNewName() {
        for (name in listOf("voice-a (1).pkv", "voice-a(2).pkv", "voice-a.pkv (3)")) {
            download(name, 10)
            assertEquals(name, found())
            File(downloads.root, name).delete()
        }
    }
}
