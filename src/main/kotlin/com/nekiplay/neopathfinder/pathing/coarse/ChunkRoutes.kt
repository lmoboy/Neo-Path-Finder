package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.actions.MotionTemplate
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.Medium
import com.nekiplay.neopathfinder.pathing.world.canStandAt
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import java.util.PriorityQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs

/**
 * Bounded initial weighted search. Expand only chunk crossings and changes
 * of level. Keep the local edges for steering and dependency tracking.
 */
internal class ChunkRoutes(private val planner: CoarsePlanner) {
	private val goal = planner.goalStance
	private val steps = planner.moves.templates.filter {
		abs(it.dx) + abs(it.dz) <= 1 && abs(it.dy) <= 1 &&
			(it.movement in MovementId.AQUATIC || it.movement in GROUND)
	}.groupBy { direction(it.dx, it.dz) }

	private class Entry(
		val at: Stance, val parent: Entry?, val segment: List<CoarseEdge>,
		val cost: Double, val priority: Double,
	)

	private fun direction(dx: Int, dz: Int) = dx * 3 + dz

	private fun edge(at: Stance, step: MotionTemplate): CoarseEdge? {
		val to = at.offset(step.dx, step.dy, step.dz)
		if (!planner.view.isKnown(to.x, to.y, to.z) || planner.view.entityAt(to.x, to.y, to.z)) return null
		val e = step.edge(planner.view, at) ?: return null
		return e.takeIf { it.to == to && it.standingStart && it.flips.isEmpty() }
	}

	// Cross the next boundary, stop at a turn toward the goal, or expose
	// the last reachable cell before an obstacle as a new decision point.
	private fun segment(from: Stance, dx: Int, dz: Int, cancelled: () -> Boolean): List<CoarseEdge> {
		val group = steps[direction(dx, dz)] ?: return emptyList()
		val edges = ArrayList<CoarseEdge>(16)
		var at = from
		repeat(16) {
			if (cancelled()) return emptyList()
			val next = group.firstNotNullOfOrNull { step ->
				if (dx == 0 && dz == 0 && step.dy != goal.y.compareTo(at.y)) null else edge(at, step)
			} ?: return edges
			edges += next
			val to = next.to
			if (to.y != at.y || to.x shr 4 != at.x shr 4 || to.z shr 4 != at.z shr 4 ||
				dx != 0 && to.x == goal.x || dz != 0 && to.z == goal.z) return edges
			at = to
		}
		return edges
	}

	fun restore(nodes: List<Stance>, revision: Long, cancelled: () -> Boolean): CoarseRoutePlan? =
		restoreGuidance(planner.view, planner.moves, nodes, goal, revision, cancelled = cancelled)

	fun find(start: Stance, revision: Long, cancelled: () -> Boolean, weight: Double = 1.5): CoarseRoutePlan? {
		if (maxOf(abs(start.x - goal.x), abs(start.z - goal.z)) !in 24..1024) return null
		if (!planner.view.isKnown(goal.x, goal.y, goal.z)) return null
		val open = PriorityQueue<Entry>(compareBy { it.priority })
		val best = hashMapOf(start to 0.0)
		open.add(Entry(start, null, emptyList(), 0.0, 0.0))
		repeat(128) {
			val current = open.poll() ?: return null
			if (cancelled()) return null
			if (current.cost != best[current.at]) return@repeat
			if (current.at == goal) {
				val edges = generateSequence(current) { it.parent }.toList().asReversed().flatMap { it.segment }
				return CoarseRoutePlan(revision, listOf(start) + edges.map { it.to }, edges,
					current.cost, edges.flatMapTo(HashSet()) { it.readSet })
			}
			for ((dx, dz) in DIRECTIONS) {
				val edges = segment(current.at, dx, dz, cancelled)
				val at = edges.lastOrNull()?.to ?: continue
				val cost = current.cost + edges.sumOf { it.lowerBoundTicks }
				if (cost >= (best[at] ?: Double.POSITIVE_INFINITY)) continue
				best[at] = cost
				val estimate = planner.moves.heuristic(at, goal)
				open.add(Entry(at, current, edges, cost, cost + weight * estimate))
			}
		}
		return null
	}

	private companion object {
		val GROUND = setOf(MovementId.WALK, MovementId.STEP_UP, MovementId.WALK_OFF, MovementId.CLIMB)
		val DIRECTIONS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 0 to 0)
	}
}

// Keep several steps between the provisional stop and the first unknown
// section. A short approach is unlikely to expose additional chunks.
private const val PREFIX_MARGIN = 4
private const val MIN_PREFIX_STEPS = 24

internal fun restoreKnownPrefix(
	view: CoarseVoxelView, moves: SimpleMoveLibrary, nodes: List<Stance>, revision: Long, cancelled: () -> Boolean,
): CoarseRoutePlan? {
	val missing = nodes.indexOfFirst { !view.isKnown(it.x, it.y, it.z) }
	if (missing !in 1 until nodes.lastIndex) return null
	for (i in missing - PREFIX_MARGIN downTo MIN_PREFIX_STEPS) {
		if (cancelled()) return null
		val stop = nodes[i]
		if (view.medium(stop.x, stop.y, stop.z) != Medium.AIR || !view.canStandAt(stop.x, stop.y, stop.z)) continue
		// Parallel full-route validation can fail out of order. Always
		// validate every edge again, including earlier chunks.
		return restoreGuidance(view, moves, nodes.take(i + 1), stop, revision, parallel = true, cancelled = cancelled)
	}
	return null
}

internal data class RejectedTransition(val index: Int, val reason: String)

/** Only the first failed span gets a bounded detour. Revalidate the entire
 * resulting route, including both joins, before offering it to the follower. */
internal fun restoreOrRepair(
	view: CoarseVoxelView, moves: SimpleMoveLibrary, nodes: List<Stance>, goal: Stance, revision: Long,
	report: (String) -> Unit, cancelled: () -> Boolean,
): CoarseRoutePlan? {
	// Directed crossings can send nearby endpoints around an entire building.
	// Keep the saved detour available if the local search cannot cross a wall.
	if (nodes.size >= 64 && nodes.last() == goal && nodes.first().y == goal.y) {
		val local = forwardRoute(view, moves, nodes.first(), goal, revision, local = true, cancelled = cancelled)
		if (local != null && local.nodes.size < nodes.size && !cancelled()) {
			report("shortened saved route from ${nodes.size} to ${local.nodes.size} nodes")
			return local
		}
	}
	val first = AtomicReference<RejectedTransition>()
	val route = restoreGuidance(view, moves, nodes, goal, revision, parallel = true,
		rejected = { first.compareAndSet(null, it) }, cancelled = cancelled)
	if (route != null || cancelled()) return route
	val failure = first.get() ?: return null
	val i = failure.index
	report("edge=$i from=${nodes[i - 1]} to=${nodes[i]} reason=${failure.reason}")
	if (failure.reason == "unknown terrain" || i >= nodes.lastIndex) return null
	val left = maxOf(0, i - 2)
	val right = minOf(nodes.lastIndex, i + 3)
	val detour = forwardRoute(view, moves, nodes[left], nodes[right], revision, local = true, cancelled = cancelled)
		?: return null
	val repaired = nodes.take(left) + detour.nodes + nodes.drop(right + 1)
	if (repaired == nodes || repaired.size > 1025) return null
	val checked = restoreGuidance(view, moves, repaired, goal, revision, parallel = true, cancelled = cancelled)
	if (checked != null) report("repaired span=$left..$right steps=${detour.edges.size}")
	return checked
}

/** Recheck each learned transition with the current terrain and allowed moves. */
internal fun restoreGuidance(
	view: CoarseVoxelView, moves: SimpleMoveLibrary, nodes: List<Stance>, goal: Stance,
	revision: Long, parallel: Boolean = false, rejected: ((RejectedTransition) -> Unit)? = null,
	cancelled: () -> Boolean,
): CoarseRoutePlan? {
	if (nodes.size !in 2..1025 || nodes.last() != goal || cancelled()) return null
	val offsets = moves.byOffset
	val edges = arrayOfNulls<CoarseEdge>(nodes.size - 1)
	val stopped = AtomicBoolean()

	fun reject(index: Int, reason: String): Boolean {
		rejected?.invoke(RejectedTransition(index, reason))
		return false
	}

	fun validate(indices: Iterable<Int>): Boolean {
		val terrain = view.cursor()
		for (i in indices) {
			if (stopped.get() || cancelled()) return false
			val at = nodes[i - 1]
			val to = nodes[i]
			if (!view.isKnown(at.x, at.y, at.z) || !view.isKnown(to.x, to.y, to.z)) return reject(i, "unknown terrain")
			if (view.entityAt(to.x, to.y, to.z)) return reject(i, "occupied")
			val group = offsets[Stance(to.x - at.x, to.y - at.y, to.z - at.z)] ?: return reject(i, "unsupported offset")
			var best: CoarseEdge? = null
			for (step in group) {
				val limit = best?.lowerBoundTicks ?: Double.POSITIVE_INFINITY
				if (step.minimumTicks >= limit) continue
				// Drops and jumps may need an offset launch to reproduce the learned edge.
				val edge = when (step.movement) {
					MovementId.DROP, MovementId.JUMP -> step.edge(terrain, at)
					else -> step.directEdge(terrain, at)
				} ?: continue
				if (edge.to == to && edge.standingStart && edge.flips.isEmpty() && edge.lowerBoundTicks < limit) best = edge
			}
			edges[i - 1] = best ?: return reject(i, "no valid move")
		}
		return true
	}

	// Only live snapshot views supply independent, worker-safe cursors. Keep
	// remembered overlays and short routes on the calling thread.
	val indices = 1 until nodes.size
	if (parallel && nodes.size >= 64 && NavigationWorkers.count > 0) {
		val chunks = indices.groupBy {
			val at = nodes[it - 1]
			PathingChunk.key(at.x shr 4, at.z shr 4)
		}
		val tasks = ArrayList<Future<Boolean>>()
		try {
			for (group in chunks.values) {
				if (cancelled() || stopped.get()) return null
				val task = NavigationWorkers.submit {
					validate(group).also { if (!it) stopped.set(true) }
				}
				if (task == null) {
					if (!validate(group)) return null
				} else tasks.add(task)
			}
			for (task in tasks) {
				while (!task.isDone) {
					if (stopped.get() || cancelled()) return null
					LockSupport.parkNanos(100_000L)
				}
				if (!task.get()) return null
			}
		} catch (failure: ExecutionException) {
			com.lambda.Lambda.LOG.warn("Could not validate cached chunk transitions", failure.cause)
			return null
		} finally {
			stopped.set(true)
			NavigationWorkers.cancel(tasks)
		}
	} else if (!validate(indices)) return null
	if (cancelled()) return null
	val ordered = edges.requireNoNulls().asList()
	return CoarseRoutePlan(revision, nodes, ordered, ordered.sumOf { it.lowerBoundTicks }, ordered.flatMapTo(HashSet()) { it.readSet })
}
