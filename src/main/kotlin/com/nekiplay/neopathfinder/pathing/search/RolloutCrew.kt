package com.nekiplay.neopathfinder.pathing.search

import com.nekiplay.neopathfinder.pathing.core.PLANNER_THREAD_PRIORITY
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * Persistent workers for parallel rollout batches. A crew can be reused across
 * searches (for example every plan improver step); only [close] stops its threads.
 */
internal class RolloutCrew(workers: Int) {
    class Round internal constructor() {
        @Volatile internal var rollouts: AnchorRollout? = null
        @Volatile internal var batch: List<AnchorRollout.PreparedRollout> = emptyList()
        @Volatile internal var discarded = false
        internal val next = AtomicInteger()
        internal val unfinished = AtomicInteger()
    }

    @Volatile
    private var round: Round? = null

    @Volatile
    private var closed = false

    private val threads = List(workers) { index ->
        Thread({ work(adaptive = index >= HOT_WORKERS) }, "PathPlanner-rollout-$index").apply {
            isDaemon = true
            priority = PLANNER_THREAD_PRIORITY
            start()
        }
    }

    fun run(rollouts: AnchorRollout, batch: List<AnchorRollout.PreparedRollout>) =
        finish(start(rollouts, batch))

    fun start(rollouts: AnchorRollout, batch: List<AnchorRollout.PreparedRollout>): Round {
        val current = Round()
        current.rollouts = rollouts
        current.batch = batch
        current.unfinished.set(batch.size)
        round = current
        for (i in 0 until minOf(batch.size, threads.size)) LockSupport.unpark(threads[i])
        return current
    }

    fun finish(current: Round, discardPending: Boolean = false) {
        if (discardPending) {
            // Workers stop at their next frame. Wait for them before releasing their inputs.
            current.discarded = true
            val claimed = current.next.getAndSet(current.batch.size)
            val skipped = current.batch.size - claimed
            if (skipped > 0) current.unfinished.addAndGet(-skipped)
        } else claim(current)
        var spins = 0
        while (current.unfinished.get() > 0) {
            if (spins++ < FINISH_SPINS) Thread.onSpinWait()
            else LockSupport.parkNanos(FINISH_PARK_NANOS)
        }
    }

    fun close() {
        closed = true
        threads.forEach(LockSupport::unpark)
    }

    private fun work(adaptive: Boolean) {
        var seen: Round? = null
        var limit = MAX_SPINS
        while (!closed) {
            var spins = 0
            var current = round
            while (current === seen && !closed) {
                if (spins < limit) {
                    spins++
                    Thread.onSpinWait()
                } else LockSupport.park(this)
                current = round
            }
            if (adaptive) limit = if (spins < limit) minOf(limit * 2, MAX_SPINS) else maxOf(limit / 2, MIN_SPINS)
            seen = current
            if (current != null) claim(current)
        }
    }

    private fun claim(current: Round) {
        val batch = current.batch
        while (true) {
            val index = current.next.getAndIncrement()
            if (index >= batch.size) return
            try {
                if (!current.discarded) current.rollouts?.execute(batch[index], current)
            } finally {
                current.unfinished.decrementAndGet()
            }
        }
    }

    private companion object {
        const val HOT_WORKERS = 3

        const val MIN_SPINS = 100

        const val MAX_SPINS = 2_000

        const val FINISH_SPINS = 64

        const val FINISH_PARK_NANOS = 100_000L
    }
}
