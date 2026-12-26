// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.pingolin.keyboard.engine.Dictation
import com.pingolin.keyboard.engine.VoiceModel
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Records speech and turns it into text on the phone. Sound stays in memory and
 * is dropped once written down. Recording stops on [stop], after a pause in
 * speech, or after ten minutes (two with a model that is not live). The
 * engine's Dictation decides what to write and when. Its two threads are here.
 * Callbacks come on the main thread.
 */
class VoiceInput(private val listener: Listener) {
    interface Listener {
        /** Loudness, 0 to 1, a few times a second while listening. */
        fun onLevel(level: Float)

        /** New text: [settled] stays, [open] is what the user is saying, until the next text replaces it. */
        fun onText(settled: String, open: String)

        /** Recording has stopped; the rest of the text is on its way. */
        fun onWriting()

        /** All is written. */
        fun onDone()

        fun onFailed()
    }

    /** One dictation. A cancelled one says nothing more. */
    private class Session(val live: Boolean) {
        val dictation = Dictation(live)

        @Volatile var stopped = false

        /** The microphone did not work. */
        @Volatile var deaf = false

        @Volatile var cancelled = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null

    /** Dictations are written down one after the other: there is one model. */
    private val writer = Executors.newSingleThreadScheduledExecutor { Thread(it, "voice-text") }

    /** The model and its file, kept a little while for the next dictation. Only [writer] touches it. */
    private var loaded: Pair<File, VoiceModel>? = null
    private var uses = 0

    val isRunning: Boolean get() = session != null

    /** Starts listening. The caller has checked the microphone permission. [language]: a code, or null to detect it. */
    fun start(model: File, live: Boolean, language: String?) {
        cancel()
        val s = Session(live)
        session = s
        Thread({ record(s) }, "voice").start()
        writer.execute { write(s, model, language) }
    }

    /** Stops listening and writes the rest of what was said. */
    fun stop() {
        session?.stopped = true
    }

    /** Stops without writing anything more. */
    fun cancel() {
        val s = session ?: return
        session = null
        s.cancelled = true
        s.stopped = true
        s.dictation.cancel()
    }

    /** The keyboard goes away. */
    fun close() {
        cancel()
        writer.execute(::unload)
        writer.shutdown()
    }

    private fun write(s: Session, file: File, language: String?) {
        try {
            // Loads while the user starts to speak: the sound waits in the dictation.
            val model = model(file)
            while (!s.cancelled && !s.deaf) {
                val part = s.dictation.nextPart(model, language, THREADS)
                post(s) { listener.onText(clean(part.settled), clean(part.open)) }
                if (part.last) break
            }
            if (!s.deaf) finish(s) { listener.onDone() }
        } catch (e: Exception) {
            Log.w(TAG, "voice typing failed: ${e.javaClass.simpleName}")
            finish(s) { listener.onFailed() }
        }
        val use = ++uses
        if (!writer.isShutdown) writer.schedule({ if (use == uses) unload() }, KEEP_SECONDS, TimeUnit.SECONDS)
    }

    private fun model(file: File): VoiceModel {
        loaded?.let { (from, model) -> if (from == file) return model }
        unload()
        return VoiceModel.open(file.absolutePath).also { loaded = file to it }
    }

    private fun unload() {
        loaded?.second?.destroy()
        loaded = null
    }

    @SuppressLint("MissingPermission") // checked by the caller before start()
    private fun record(s: Session) {
        val recorder = try {
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, BYTES_A_SECOND / 2))
        } catch (e: Exception) {
            null
        }
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder?.release()
            return microphoneFailed(s)
        }
        try {
            recorder.startRecording()
            val chunk = ByteArray(BYTES_A_SECOND / 10)
            var bytes = 0
            // The last word may end just after the tap on Stop.
            var rest = 3
            val most = if (s.live) MAX_BYTES else MAX_BYTES_AT_ONCE
            while (bytes < most && !s.cancelled) {
                if (s.stopped && rest-- == 0) break
                val n = recorder.read(chunk, 0, chunk.size)
                if (n <= 0) {
                    if (bytes == 0) return microphoneFailed(s)
                    break
                }
                bytes += n
                val sound = s.dictation.addSound(chunk.copyOf(n))
                post(s) { listener.onLevel((sound.level * 8).coerceIn(0f, 1f)) }
                if (sound.paused) break
            }
        } catch (e: IllegalStateException) {
            return microphoneFailed(s)
        } finally {
            try {
                recorder.stop()
            } catch (e: IllegalStateException) {
                // never started
            }
            recorder.release()
        }
        post(s) { listener.onWriting() }
        s.dictation.endSound()
    }

    /** Another app has the microphone, or it does not work. */
    private fun microphoneFailed(s: Session) {
        s.deaf = true
        s.dictation.cancel()
        finish(s) { listener.onFailed() }
    }

    private fun post(s: Session, block: () -> Unit) {
        main.post { if (!s.cancelled) block() }
    }

    /** Ends a dictation: [block] is its last callback. */
    private fun finish(s: Session, block: () -> Unit) = post(s) {
        s.cancelled = true
        if (session === s) session = null
        block()
    }

    companion object {
        private const val TAG = "PingolinKeyboard"
        private const val RATE = 16_000
        private const val BYTES_A_SECOND = RATE * 2
        private const val MAX_BYTES = BYTES_A_SECOND * 600
        private const val MAX_BYTES_AT_ONCE = BYTES_A_SECOND * 120

        /** How long a model stays loaded after a dictation. */
        private const val KEEP_SECONDS = 30L

        private val THREADS: UInt by lazy { threads(coreSizes(), Runtime.getRuntime().availableProcessors()).toUInt() }

        /**
         * Threads for a model: one for each of the phone's fast cores, 2 to 4,
         * because a slow core would keep the fast ones waiting. [sizes]: how
         * much each core gets done. If Linux does not say, [count] decides, the
         * number of cores: 1 to 4 threads.
         */
        fun threads(sizes: List<Int>, count: Int): Int {
            val largest = sizes.maxOrNull() ?: return count.coerceIn(1, 4)
            return sizes.count { it * 2 > largest }.coerceIn(2, 4)
        }

        private fun coreSizes(): List<Int> =
            (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { core ->
                try {
                    File("/sys/devices/system/cpu/cpu$core/cpu_capacity").readText().trim().toIntOrNull()
                } catch (e: IOException) {
                    null
                }
            }

        /** Whisper marks silence and sounds in brackets: "[BLANK_AUDIO]", "(music)". */
        fun clean(text: String): String =
            text.replace(Regex("""\[[^\]]*]|\([^)]*\)"""), "").replace(Regex("""\s+"""), " ").trim()
    }
}
