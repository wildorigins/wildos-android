package io.wildos.link.proto

import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tries several ways to one place, each starting a moment after the last, and
 * keeps the first that works. The next one does not wait when a try fails.
 * Whatever comes in later is thrown away.
 */
class Race<T : Any>(private val threads: Executor, private val stagger: Long = 300, private val discard: (T) -> Unit) {
    fun run(tries: List<() -> T?>): T? {
        val results = LinkedBlockingQueue<Result<T?>>()
        val over = AtomicBoolean()
        var started = 0
        var ended = 0
        try {
            while (ended < tries.size) {
                if (started < tries.size) {
                    val attempt = tries[started++]
                    try {
                        threads.execute {
                            val got = runCatching(attempt)
                            synchronized(over) {
                                if (over.get()) got.getOrNull()?.let(discard) else results.add(got)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        return null
                    }
                }
                val got = (if (started < tries.size) results.poll(stagger, TimeUnit.MILLISECONDS) else results.take()) ?: continue
                ended++
                got.getOrNull()?.let { return it }
            }
            return null
        } finally {
            synchronized(over) {
                over.set(true)
                results.forEach { it.getOrNull()?.let(discard) }
            }
        }
    }
}
