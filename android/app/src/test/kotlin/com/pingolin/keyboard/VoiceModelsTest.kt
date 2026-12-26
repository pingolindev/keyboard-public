// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceModelsTest {
    private val models = VoiceModels.read(File("src/main/assets/voice/official.tsv").readText())
    private val lots = 8_000_000_000L

    private fun offered(vararg languages: String, fast: Boolean = true, memory: Long = lots): List<String> =
        VoiceModels.offer(models, languages.toList(), fast, memory).map { it.file.removePrefix("voice-").removeSuffix(".pkv") }

    @Test
    fun theOfficialListIsWellFormed() {
        assertEquals(9, models.size)
        assertTrue(models.all { it.sha256.matches(Regex("[0-9a-f]{64}")) && it.bytes > 1_000_000 && it.file.endsWith(if (it.live) ".pkv" else ".bin") })
        assertEquals(models.size, models.map { it.file }.toSet().size)
        assertEquals(models.size, models.map { it.sha256 }.toSet().size)
        // Phones that have one of the older models keep it.
        assertEquals(5, models.count { !it.live })
    }

    @Test
    fun aModelKnowsItsLanguages() {
        val european = models.first { it.file == "voice-european.pkv" }
        assertEquals(25, european.languages.size)
        assertTrue(listOf("en-US", "en-GB", "de", "pt-BR", "el", "fi").all(european::knows))
        assertFalse(listOf("nb", "he", "sr", "tr").any(european::knows))
        val english = models.first { it.file == "voice-english.pkv" }
        assertTrue(english.knows("en-GB") && !english.knows("de"))
        assertTrue(models.first { it.file == "voice-all-languages.pkv" }.knows("he"))
    }

    @Test
    fun aModelSaysHowManyMoreLanguagesItKnows() {
        val (european, english) = listOf("european", "english").map { name -> models.first { it.file == "voice-$name.pkv" } }
        assertEquals(24, european.othersThan(listOf("en-US", "en-GB")))
        assertEquals(23, european.othersThan(listOf("en-US", "de", "tr")))
        assertEquals(0, english.othersThan(listOf("en-GB", "de")))
        assertEquals(97, models.first { it.file == "voice-all-languages.pkv" }.othersThan(listOf("de", "tr")))
    }

    @Test
    fun everyKeyboardLanguageHasAModel() {
        val tags = File("../../dictionaries").listFiles { f -> f.isDirectory }.orEmpty().map { it.name }
        assertTrue(tags.size >= 25)
        for (tag in tags) for (fast in listOf(true, false)) for (memory in listOf(2_000_000_000L, lots)) {
            assertTrue(tag, offered(tag, fast = fast, memory = memory).isNotEmpty())
        }
    }

    @Test
    fun theBestModelForThePhoneAndItsLanguagesComesFirst() {
        assertEquals(listOf("european", "english", "english-small", "all-languages"), offered("en-US"))
        assertEquals(listOf("european", "all-languages"), offered("de", "fr"))
        // It knows both languages, the others only one.
        assertEquals(listOf("all-languages", "european", "english", "english-small"), offered("en-US", "tr"))
        assertEquals(listOf("all-languages"), offered("nb"))
    }

    @Test
    fun slowPhonesAreOfferedASmallModelFirst() {
        assertEquals(listOf("english", "english-small", "european", "all-languages"), offered("en-US", fast = false))
        assertEquals(listOf("european", "all-languages"), offered("pl", fast = false))
        // Too little memory for the large ones, unless a language has no other.
        assertEquals(listOf("english", "english-small"), offered("en-US", "en-GB", memory = 2_000_000_000L))
        assertEquals(listOf("european", "all-languages"), offered("pl", memory = 2_000_000_000L))
        assertEquals(listOf("european", "all-languages", "english", "english-small"), offered("en-US", "de", memory = 2_000_000_000L))
    }

    @Test
    fun keyboardLanguagesMapToTheModelsCodes() {
        assertEquals("en", VoiceModels.languageCode("en-US"))
        assertEquals("pt", VoiceModels.languageCode("pt-BR"))
        assertEquals("no", VoiceModels.languageCode("nb"))
        assertEquals("de", VoiceModels.languageCode("de"))
    }

    @Test
    fun bracketedSoundsAreDropped() {
        assertEquals("", VoiceInput.clean(" [BLANK_AUDIO] "))
        assertEquals("Hello there", VoiceInput.clean("Hello (wind blowing) there"))
    }

    @Test
    fun modelsRunOnTheFastCores() {
        assertEquals(4, VoiceInput.threads(listOf(369, 369, 369, 369, 1024, 1024, 1024, 1024), 8))
        assertEquals(2, VoiceInput.threads(listOf(252, 252, 252, 252, 252, 252, 1024, 1024), 8))
        assertEquals(2, VoiceInput.threads(listOf(200, 200, 200, 1024), 4))
        assertEquals(4, VoiceInput.threads(List(8) { 1024 }, 8))
        // The phone does not say.
        assertEquals(4, VoiceInput.threads(emptyList(), 8))
        assertEquals(1, VoiceInput.threads(emptyList(), 1))
    }
}
