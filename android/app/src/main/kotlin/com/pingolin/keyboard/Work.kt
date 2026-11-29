// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.os.Handler
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/**
 * Where the engine's work runs. Looking up words takes a few milliseconds a
 * key on a slow phone: off the main thread, the keys stay quick.
 */
interface Work {
    /** Runs [task], then [done] with its result on the thread that asked. Results come in the order asked. */
    fun <T> run(task: () -> T, done: (T) -> Unit)

    /** Waits for everything asked so far: each [run]'s done has been called when this returns. */
    fun finish()

    /** Everything at once, on the thread that asks. */
    object Inline : Work {
        override fun <T> run(task: () -> T, done: (T) -> Unit) = done(task())

        override fun finish() = Unit
    }
}

/** The engine's thread: results go back to the main thread, which is the only one to ask. */
class ThreadWork(private val thread: ExecutorService, private val main: Handler) : Work {
    private class Job<T>(val result: Future<T>, val done: (T) -> Unit) {
        fun deliver() {
            val value = try {
                result.get()
            } catch (e: ExecutionException) {
                // As if the task had run on the main thread.
                throw e.cause ?: e
            }
            done(value)
        }
    }

    private val jobs = ArrayDeque<Job<*>>()
    private val ready = Runnable {
        while (jobs.firstOrNull()?.result?.isDone == true) jobs.removeFirst().deliver()
    }

    override fun <T> run(task: () -> T, done: (T) -> Unit) {
        jobs.addLast(Job(thread.submit(Callable { task() }), done))
        // Behind the task on the same thread: it is done when this says so.
        thread.execute { main.post(ready) }
    }

    override fun finish() {
        while (jobs.isNotEmpty()) jobs.removeFirst().deliver()
    }
}
