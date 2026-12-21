package com.nekiplay.neopathfinder.pathing.coarse

import com.lambda.Lambda
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.Medium
import com.nekiplay.neopathfinder.pathing.world.canStandAt
import com.nekiplay.neopathfinder.pathing.world.streaming.PathingWorld
import java.util.PriorityQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A short-lived, optimistic graph for the first leg. Each job owns a 16x16
 * column band. No worker writes planner state or waits for its neighbours.
 * Missing bands, stale results and failed exact checks use normal routing.
 */
internal class ChunkCorridor private constructor(
	private val world: PathingWorld,
	private val start: Stance,
	private val goal: Stance,
	private val cancelled: () -> Boolean,
) : AutoCloseable {
	private val revision = world.revision
	private val journal = world.snapshot.journal?.version
	private val began = System.nanoTime()
	private val active = AtomicInteger()
	private val peak = AtomicInteger()
	private var used = false
	private val jobs = LinkedHashMap<Long, Future<Band?>>()
	@Volatile private var closed = false

	private fun stale() = closed || cancelled() || world.snapshot.journal?.version != journal ||
		System.nanoTime() - began > 500_000_000L

	// Each bit denotes one possible foot height. Water and climbing also
	// permit vertical links. Exact movement templates decide legality later.
	private class Band(val bottom: Int) {
		val surfaces = IntArray(256)
		val vertical = IntArray(256)
		fun contains(at: Stance, mask: IntArray): Boolean {
			val height = at.y - bottom
			return height in 0..31 && mask[(at.x and 15) + ((at.z and 15) shl 4)] and (1 shl height) != 0
		}
	}

	private fun scan(cx: Int, cy: Int, cz: Int): Band? {
		if (stale() || !world.readable(cx, cz)) return null
		val running = active.incrementAndGet()
		peak.accumulateAndGet(running) { a, b -> maxOf(a, b) }
		try {
			val view = world.terrainSnapshot.cursor()
			val band = Band(cy - 16)
			val heights = view.simulableStanceY
			for (y in maxOf(heights.first, band.bottom)..minOf(heights.last, band.bottom + 31)) {
				if (stale()) return null
				val bit = 1 shl (y - band.bottom)
				for (i in 0..255) {
					val x = (cx shl 4) + (i and 15)
					val z = (cz shl 4) + (i shr 4)
					val medium = view.medium(x, y, z)
					if (medium == Medium.WATER || medium == Medium.CLIMBABLE) {
						band.vertical[i] = band.vertical[i] or bit
					} else if (!view.canStandAt(x, y, z)) continue
					band.surfaces[i] = band.surfaces[i] or bit
				}
			}
			return band
		} finally {
			active.decrementAndGet()
		}
	}

	private fun schedule(distance: Int) {
		// Prefer the endpoints, then the centreline. Sample often enough to
		// include both orthogonal neighbours at diagonal chunk crossings.
		val centres = LinkedHashMap<Long, Int>()
		fun add(x: Int, y: Int, z: Int) { centres.putIfAbsent(PathingChunk.key(x, z), y) }
		add(start.x shr 4, start.y, start.z shr 4)
		add(goal.x shr 4, goal.y, goal.z shr 4)
		val samples = (distance + 3) / 4
		var lastX = start.x shr 4
		var lastZ = start.z shr 4
		for (i in 1..samples) {
			val t = i.toDouble() / samples
			val x = (start.x + (goal.x - start.x) * t).roundToInt() shr 4
			val z = (start.z + (goal.z - start.z) * t).roundToInt() shr 4
			val y = (start.y + (goal.y - start.y) * t).roundToInt()
			if (lastX != x && lastZ != z) {
				add(lastX, y, z)
				add(x, y, lastZ)
			}
			add(x, y, z)
			lastX = x
			lastZ = z
		}
		for ((key, y) in centres) {
			if (jobs.size >= 64 || stale()) break
			jobs[key] = NavigationWorkers.submit { scan(key.toInt(), y, (key ushr 32).toInt()) } ?: break
		}
	}

	fun route(from: Stance, target: Stance, moves: SimpleMoveLibrary, version: Long): CoarseRoutePlan? {
		if (from != start || target != goal || version != revision || stale()) return null
		val bands = HashMap<Long, Band>()
		try {
			for ((key, task) in jobs) if (task.isDone && !task.isCancelled) {
				bands[key] = task.get() ?: continue
			}
		} catch (failure: ExecutionException) {
			Lambda.LOG.warn("Chunk guidance unavailable", failure.cause)
			return null
		}
		val deadline = System.nanoTime() + 12_000_000L
		fun stop() = stale() || System.nanoTime() >= deadline
		val path = connect(bands, ::stop) ?: return null
		val obstacles = world.obstacleCells
		val route = restoreGuidance(world.snapshot, moves, path, goal, version, cancelled = ::stop) ?: return null
		if (stop() || world.revision != version || world.obstacleCells !== obstacles) return null
		used = true
		return route
	}

	// A bounded flood joins adjacent chunk borders at matching world heights.
	// Keep the first connected path only as a proposal for exact validation.
	private fun connect(bands: Map<Long, Band>, stop: () -> Boolean): List<Stance>? {
		fun band(at: Stance) = bands[PathingChunk.key(at.x shr 4, at.z shr 4)]
		if (band(start) == null || band(goal) == null) return null
		val parent = hashMapOf(start to start)
		// This ordering is only for proposing a path, not estimating its cost.
		val queue = PriorityQueue<Stance>(compareBy { at ->
			abs(goal.x - at.x) + abs(goal.z - at.z) + 2 * abs(goal.y - at.y)
		})
		queue.add(start)
		while (queue.isNotEmpty() && parent.size <= 12000) {
			if (stop()) return null
			val at = queue.remove()
			if (at == goal) return generateSequence(goal) { if (it == start) null else parent[it] }.toList().asReversed()
			val here = band(at) ?: continue
			for (direction in 0..4) {
				val dx = when (direction) { 0 -> 1; 1 -> -1; else -> 0 }
				val dz = when (direction) { 2 -> 1; 3 -> -1; else -> 0 }
				for (dy in -1..1) {
					if (direction == 4 && dy == 0) continue
					val next = at.offset(dx, dy, dz)
					val there = band(next) ?: continue
					if (!there.contains(next, there.surfaces)) continue
					if (direction == 4 && !here.contains(at, here.vertical) && !there.contains(next, there.vertical)) continue
					if (parent.putIfAbsent(next, at) == null) queue.add(next)
				}
			}
		}
		return null
	}

	override fun close() {
		closed = true
		val ready = jobs.values.count { it.isDone }
		NavigationWorkers.cancel(jobs.values)
		Lambda.LOG.info("Chunk corridor workers={} peak={} finished={}/{} used={} elapsedMs={}",
			NavigationWorkers.count, peak.get(), ready, jobs.size, used, (System.nanoTime() - began) / 1e6)
	}

	companion object {
		fun start(world: PathingWorld, from: Stance, goal: Stance, cancelled: () -> Boolean): ChunkCorridor? {
			val distance = maxOf(abs(from.x - goal.x), abs(from.z - goal.z))
			if (NavigationWorkers.count == 0 || distance !in 64..512) return null
			return ChunkCorridor(world, from, goal, cancelled).also { it.schedule(distance) }
		}
	}
}
