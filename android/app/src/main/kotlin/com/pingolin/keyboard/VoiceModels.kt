// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** A voice model the keyboard knows, from assets/voice/official.tsv. */
data class VoiceModelFile(
    val file: String,
    val sha256: String,
    val bytes: Long,
    /** Writes while the user speaks. The others write once the user stops, and are no longer offered. */
    val live: Boolean,
    /** Codes of the languages it knows; empty for all [WHISPER_LANGUAGES] of Whisper. */
    val languages: Set<String>,
    val name: String,
) {
    /** Whether it knows the keyboard language [tag]. */
    fun knows(tag: String): Boolean = languages.isEmpty() || VoiceModels.languageCode(tag) in languages

    /** How many languages it knows besides those of [tags]: English (US) and (UK) are one. */
    fun othersThan(tags: List<String>): Int =
        (if (languages.isEmpty()) WHISPER_LANGUAGES else languages.size) - tags.filter(::knows).map(VoiceModels::languageCode).toSet().size

    private companion object {
        const val WHISPER_LANGUAGES = 99
    }
}

/**
 * The voice model on the phone, one at a time, in credential-encrypted
 * storage. Only official models are accepted: whisper's loader is not fuzzed
 * like the engine's parsers.
 */
class VoiceModels private constructor(context: Context) {
    private val app = context.applicationContext
    private val dir: File get() = File(app.filesDir, DIR)

    val official: List<VoiceModelFile> by lazy { read(app.assets.open(OFFICIAL).bufferedReader().readText()) }

    /** The installed model and its file, or null. */
    fun installed(): Pair<VoiceModelFile, File>? =
        official.firstNotNullOfOrNull { model -> File(dir, model.file).takeIf { it.isFile }?.let { model to it } }

    sealed interface Result {
        data class Installed(val model: VoiceModelFile) : Result

        data object NotOfficial : Result

        data object NoSpace : Result

        data object Failed : Result
    }

    /**
     * Copies a model from [input] while hashing it, and keeps it only if it
     * is an official one. Replaces the model installed before.
     */
    @Synchronized
    fun install(input: InputStream): Result {
        val largest = official.maxOf { it.bytes }
        val temp = File(dir, "$DIR.part")
        return try {
            dir.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            temp.outputStream().use { out ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > largest) return Result.NotOfficial
                    digest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val model = official.firstOrNull { it.sha256 == hash && it.bytes == total } ?: return Result.NotOfficial
            dir.listFiles().orEmpty().filter { it.name != temp.name }.forEach { it.delete() }
            if (!temp.renameTo(File(dir, model.file))) return Result.Failed
            Result.Installed(model)
        } catch (e: IOException) {
            if ((e.cause as? ErrnoException)?.errno == OsConstants.ENOSPC) Result.NoSpace else Result.Failed
        } finally {
            temp.delete()
        }
    }

    @Synchronized
    fun remove() {
        dir.listFiles().orEmpty().forEach { it.delete() }
    }

    companion object {
        private const val DIR = "voice"
        private const val OFFICIAL = "voice/official.tsv"

        /** Every model offered for download is an asset of this release. */
        private const val RELEASE = "https://github.com/pingolindev/keyboard-public/releases/download/voice-models-1"

        /** Phones with less memory than this are not offered models of [LARGE] bytes or more, unless a language has no other. */
        private const val ENOUGH_MEMORY = 3_000_000_000L
        private const val LARGE = 200_000_000L

        @Volatile private var instance: VoiceModels? = null

        fun get(context: Context): VoiceModels =
            instance ?: synchronized(this) { instance ?: VoiceModels(context).also { instance = it } }

        /** Where the browser gets [model]. */
        fun downloadUrl(model: VoiceModelFile): String = "$RELEASE/${model.file}"

        /**
         * The models of [official] to offer, the best first: those that know
         * more of the user's [languages] (keyboard tags), then as the list has
         * them. On a phone without the [fast] engine the largest are slower
         * than speech: of those that know as many languages, a smaller one
         * comes first. With little [memory] the large ones are left out,
         * unless one of the languages has no other.
         */
        fun offer(official: List<VoiceModelFile>, languages: List<String>, fast: Boolean, memory: Long): List<VoiceModelFile> {
            val known = { model: VoiceModelFile -> languages.count(model::knows) }
            val useful = official.filter { it.live && known(it) > 0 }
            val small = useful.filter { it.bytes < LARGE }
            val smallWillDo = languages.all { tag -> small.any { it.knows(tag) } || useful.none { it.knows(tag) } }
            return (if (memory < ENOUGH_MEMORY && smallWillDo) small else useful).sortedWith(
                compareByDescending(known).thenBy { !fast && it.bytes >= LARGE },
            )
        }

        /** Reads the official list: file, sha256, bytes, "live" or "old", languages ("all", or codes with commas), name. */
        fun read(tsv: String): List<VoiceModelFile> = tsv.lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .mapNotNull { line ->
                val f = line.split('\t')
                if (f.size != 6 || f[1].length != 64) return@mapNotNull null
                val languages = if (f[4] == "all") emptySet() else f[4].split(',').toSet()
                VoiceModelFile(f[0], f[1], f[2].toLongOrNull() ?: return@mapNotNull null, f[3] == "live", languages, f[5])
            }

        /** The code voice models use for a keyboard language tag ("pt-BR" is "pt", Norwegian is "no"). */
        fun languageCode(tag: String): String = when (val language = tag.substringBefore('-').lowercase()) {
            "nb", "nn" -> "no"
            else -> language
        }
    }
}
