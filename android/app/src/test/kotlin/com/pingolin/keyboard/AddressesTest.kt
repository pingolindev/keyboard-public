// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddressesTest {
    @Test
    fun emailAndWebAddressesAreKnownAsTheyAreTyped() {
        val addresses = listOf(
            "bob@", "bob@gmail.", "mike.jones@gmail.com", "www.", "WWW.example", "http:", "https:",
            "https://example.org/a", "ftp://files", "example.com", "example.com/page.", "example.co.uk",
            "example.com.", "example.org:8080", "github.io", "uol.com.br",
        )
        for (token in addresses) assertTrue(token, Addresses.isAddress(token))
        val words = listOf(
            "", "hello", "hello.", "@john", "@john.", "e.g.", "i.e.", "U.S.", "z.B.", "EE.UU.", "RR.HH.",
            "Mr.", "3.14", "v1.2", "and/or", "Mo.-Fr.", "end.", "a.m.", "Ph.D.",
        )
        for (token in words) assertFalse(token, Addresses.isAddress(token))
    }

    @Test
    fun aMarkBelongsToTheAddressOnlyWhereItCan() {
        assertTrue(Addresses.continues("bob@gmail.", "."))
        assertTrue(Addresses.continues("www.", "."))
        assertTrue(Addresses.continues("https:", ":"))
        assertTrue(Addresses.continues("example.com:", ":"))
        assertTrue(Addresses.continues("example.com/search?", "?"))
        assertTrue(Addresses.continues("https://example.com/a?", "?"))
        // A question about an e-mail address or a site ends a sentence.
        assertFalse(Addresses.continues("bob@gmail.com?", "?"))
        assertFalse(Addresses.continues("https://example.com?", "?"))
        // Commas and exclamation marks are never part of one.
        assertFalse(Addresses.continues("bob@gmail.com,", ","))
        assertFalse(Addresses.continues("bob@gmail.com!", "!"))
        assertFalse(Addresses.continues("hello.", "."))
        assertFalse(Addresses.continues("bob@gmail.com", ""))
    }

    @Test
    fun endingsLeaveOutWordsOfTheLanguagesTyped() {
        assertEquals(setOf("com", "org", "io", "co"), Addresses.endings(listOf("en-US")))
        assertEquals(setOf("org", "io", "co"), Addresses.endings(listOf("en-US", "pt-BR")))
        assertEquals(setOf("com", "org", "co"), Addresses.endings(listOf("it")))
        assertEquals(setOf("com", "org", "io"), Addresses.endings(listOf("pl")))
        assertEquals(setOf("com", "org", "io"), Addresses.endings(listOf("de", "cs")))
        assertEquals(setOf("com", "org", "io", "co"), Addresses.endings(emptyList()))
    }
}
