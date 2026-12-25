package com.nekiplay.neopathfinder.pathing.world.store

import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.core.Stance
import java.util.PriorityQueue
import kotlin.math.abs

internal fun Stance.chunk() = PathingChunk(x shr 4, z shr 4)

/**
 * Directed runs end at chunk entrances. Index their interiors so a query or
 * another run can join midway. All returned steps still need live validation.
 */
internal class PortalGraph(runs: Collection<List<Stance>>) {
	private data class Offset(val nodes: List<Stance>, val index: Int)
	private class Visit(val at: Stance, val parent: Visit?, val steps: List<Stance>, val cost: Int, val priority: Int)

	private val outgoing = HashMap<Stance, MutableList<Offset>>()
	private val arrivals = HashSet<Stance>()
	private val forward = HashMap<PathingChunk, MutableSet<PathingChunk>>()
	private val reverse = HashMap<PathingChunk, MutableSet<PathingChunk>>()

	init {
		for (run in runs) {
			for (i in 0 until run.lastIndex) {
				outgoing.getOrPut(run[i]) { ArrayList(1) }.add(Offset(run, i))
				arrivals.add(run[i + 1])
				val from = run[i].chunk()
				val to = run[i + 1].chunk()
				if (from == to) continue
				forward.getOrPut(from) { HashSet() }.add(to)
				reverse.getOrPut(to) { HashSet() }.add(from)
			}
		}
	}

	// Directed ALT on the relaxed chunk graph. Any crossing costs at least
	// one transition. Distances are hints for this index only, never physics costs.
	private class Landmark(val from: Map<PathingChunk, Int>, val to: Map<PathingChunk, Int>) {
		fun bound(at: PathingChunk, goal: PathingChunk): Int {
			val a = from[at]
			val b = from[goal]
			val c = to[at]
			val d = to[goal]
			return maxOf(if (a != null && b != null) b - a else 0, if (c != null && d != null) c - d else 0)
		}
	}

	private val landmarks by lazy {
		val chunks = forward.keys + reverse.keys
		listOfNotNull(chunks.minByOrNull { it.x }, chunks.maxByOrNull { it.x },
			chunks.minByOrNull { it.z }, chunks.maxByOrNull { it.z }).distinct().map {
			Landmark(distances(it, forward), distances(it, reverse))
		}
	}

	private fun distances(start: PathingChunk, links: Map<PathingChunk, Set<PathingChunk>>): Map<PathingChunk, Int> {
		val distances = hashMapOf(start to 0)
		val queue = ArrayDeque<PathingChunk>()
		queue.add(start)
		while (queue.isNotEmpty()) {
			val at = queue.removeFirst()
			val next = distances.getValue(at) + 1
			for (to in links[at].orEmpty()) if (distances.putIfAbsent(to, next) == null) queue.add(to)
		}
		return distances
	}

	fun find(start: Stance, goal: Stance, approach: Boolean, cancelled: () -> Boolean): List<Stance>? {
		if (start == goal || outgoing.isEmpty() || cancelled()) return null
		val sources = endpoints(start, outgoing.keys, approach)
		if (sources.isEmpty()) return null
		val targets = endpoints(goal, arrivals, approach)
		if (targets.isEmpty()) return null
		val chunks = targets.mapTo(HashSet()) { it.chunk() }
		val queue = PriorityQueue<Visit>(compareBy<Visit> { it.priority }.thenByDescending { it.cost })
		val best = HashMap<Stance, Int>()
		fun offer(at: Stance, parent: Visit?, steps: List<Stance>) {
			val cost = (parent?.cost ?: 0) + steps.size
			if (cost >= (best[at] ?: MAX_NODES)) return
			best[at] = cost
			val chunk = at.chunk()
			val bound = if (at == goal) 0 else chunks.minOf { target ->
				landmarks.maxOfOrNull { it.bound(chunk, target) }?.coerceAtLeast(0) ?: 0
			}
			queue.add(Visit(at, parent, steps, cost, cost + bound))
		}
		for (at in sources) offer(at, null, connector(start, at))
		while (queue.isNotEmpty() && best.size <= MAX_VISITS) {
			if (cancelled()) return null
			val visit = queue.remove()
			if (visit.cost != best[visit.at]) continue
			if (visit.at == goal) {
				val chain = generateSequence(visit) { it.parent }.toList().asReversed()
				return listOf(start) + chain.flatMap { it.steps }
			}
			if (visit.at in targets) offer(goal, visit, connector(visit.at, goal))
			for ((nodes, index) in outgoing[visit.at].orEmpty()) {
				var end = index + 1
				while (end < nodes.lastIndex && nodes[end] !in targets && outgoing[nodes[end]]?.size == 1) end++
				offer(nodes[end], visit, nodes.subList(index + 1, end + 1))
			}
		}
		return null
	}

	private fun endpoints(at: Stance, known: Set<Stance>, approach: Boolean): Set<Stance> {
		if (at in known) return setOf(at)
		if (!approach) return emptySet()
		return buildSet {
			for (dx in -2..2) for (dz in -2..2) {
				val candidate = at.offset(dx, 0, dz)
				if (candidate in known) add(candidate)
			}
		}
	}

	private fun connector(from: Stance, to: Stance): List<Stance> {
		val dx = to.x - from.x
		val dz = to.z - from.z
		return List(maxOf(abs(dx), abs(dz))) { i ->
			from.offset(dx.coerceIn(-i - 1, i + 1), 0, dz.coerceIn(-i - 1, i + 1))
		}
	}

	companion object {
		const val MAX_NODES = 1025
		const val MAX_RUN_EDGES = 16
		private const val MAX_VISITS = 4096
	}
}
