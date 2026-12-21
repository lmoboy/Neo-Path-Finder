package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.core.PLANNER_THREAD_PRIORITY
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Shared across journeys. Only the coarse thread joins work, never another pool worker. */
internal object NavigationWorkers {
	private val cores = Runtime.getRuntime().availableProcessors()
	val count = Integer.getInteger("neopathfinder.chunkWorkers", minOf(4, cores / 4)).coerceIn(0, 8)
	private val ids = AtomicInteger()
	private val pool by lazy {
		ThreadPoolExecutor(count, count, 10L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(128), { task ->
			Thread(task, "NeoPathfinder-navigation-${ids.incrementAndGet()}").apply {
				isDaemon = true
				priority = PLANNER_THREAD_PRIORITY
			}
		}).apply { allowCoreThreadTimeOut(true) }
	}

	// Background cache preparation must never fill the queue ahead of a route.
	fun idle(work: () -> Unit) {
		if (count > 0 && pool.queue.isEmpty() && pool.activeCount < count) submit(work)
	}

	fun <T> submit(work: () -> T): Future<T>? {
		if (count == 0) return null
		return try {
			pool.submit<T> { work() }
		} catch (_: RejectedExecutionException) {
			null
		}
	}

	fun cancel(tasks: Collection<Future<*>>) {
		for (task in tasks) if (!task.isDone) task.cancel(false)
		if (tasks.isNotEmpty()) pool.purge()
	}
}
