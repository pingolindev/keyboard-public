// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import java.util.Locale

/**
 * E-mail and web addresses typed in ordinary text ("write to bob@example.com",
 * "see www.example.com"). Inside one, a period or a colon gets no automatic
 * space, so no capital either, and its words are neither corrected nor
 * learned. Fields made for addresses say so and get none of that anyway.
 * Pure functions on the text, for JVM tests.
 */
object Addresses {
    /**
     * Whether [token], the characters typed since the last space with the one
     * being typed, is part of an address: an "@" after a name, "www." or a web
     * scheme at its start, "://", or a name with a domain ending
     * ("example.com", "example.co.uk/page"). A mention ("@john") is not one.
     */
    fun isAddress(token: String): Boolean {
        val lower = token.lowercase(Locale.ROOT)
        return token.indexOf('@') > 0 ||
            lower.startsWith("www.") ||
            lower.startsWith("http:") ||
            lower.startsWith("https:") ||
            "://" in token ||
            DOMAIN.containsMatchIn(lower)
    }

    /**
     * Whether [mark], the last character of [token], belongs to the address:
     * a period or a colon inside one, and a question mark only in the path
     * of a web address ("example.com/search?q=1"). Other marks end it, and a
     * question mark after an e-mail address or a bare domain ends a sentence.
     */
    fun continues(token: String, mark: String): Boolean = when (mark) {
        ".", ":" -> isAddress(token)
        "?" -> isAddress(token) && token.indexOf('@') <= 0 && '/' in token.substringAfter("://")
        else -> false
    }

    /**
     * The domain endings that join the word before them across an automatic
     * ". " ("example. com" to "example.com"), for [languages] (BCP 47 tags).
     * Each is no everyday word, except in some languages, where it is left
     * out: Portuguese "com" (with), Italian "io" (I), Polish and Czech "co"
     * (what). "net" is an English and a Dutch word, and is not one of them.
     */
    fun endings(languages: List<String>): Set<String> =
        ENDINGS - languages.flatMap { WORDS[it.substringBefore('-').lowercase(Locale.ROOT)].orEmpty() }.toSet()

    private val ENDINGS = setOf("com", "org", "io", "co")

    private val WORDS = mapOf(
        "pt" to setOf("com"),
        "it" to setOf("io"),
        "pl" to setOf("co"),
        "cs" to setOf("co"),
    )

    /**
     * A name, a dot and a domain ending, at the end or before more of the
     * address. Two-letter endings are listed one by one: abbreviations such
     * as the Spanish "EE.UU." must not count.
     */
    private val DOMAIN = Regex(
        "[\\p{L}\\p{N}]\\.(com|org|net|edu|gov|mil|int|info|biz|app|dev|" +
            "io|ai|co|me|tv|fm|ly|uk|us|eu|de|fr|es|it|nl|be|ch|at|se|no|dk|fi|pl|cz|sk|pt|ie|gr|ro|hu|bg|hr|si|rs|" +
            "ru|ua|by|lt|lv|ee|is|lu|tr|il|in|cn|jp|kr|tw|hk|sg|my|id|ph|th|vn|au|nz|ca|mx|br|ar|cl|pe|ve|za|ng|" +
            "ke|eg|ma|ae|sa|ir|pk)(?![\\p{L}\\p{N}])",
    )
}
