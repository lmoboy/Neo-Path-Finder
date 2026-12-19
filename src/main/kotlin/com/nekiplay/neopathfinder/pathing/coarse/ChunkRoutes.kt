package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.actions.MotionTemplate
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import java.util.PriorityQueue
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
		restoreGuidance(planner.view, planner.moves, nodes, goal, revision, cancelled)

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

/** Recheck each learned transition with the current terrain and allowed moves. */
internal fun restoreGuidance(
	view: CoarseVoxelView, moves: SimpleMoveLibrary, nodes: List<Stance>, goal: Stance,
	revision: Long, cancelled: () -> Boolean,
): CoarseRoutePlan? {
	if (nodes.size !in 2..1025 || nodes.last() != goal || cancelled()) return null
	val terrain = view.cursor()
	val offsets = moves.templates.groupBy { Stance(it.dx, it.dy, it.dz) }
	val edges = ArrayList<CoarseEdge>(nodes.size - 1)
	for (i in 1 until nodes.size) {
		val at = nodes[i - 1]
		val to = nodes[i]
		if (cancelled() || !view.isKnown(at.x, at.y, at.z) ||
			!view.isKnown(to.x, to.y, to.z) || view.entityAt(to.x, to.y, to.z)) return null
		val group = offsets[Stance(to.x - at.x, to.y - at.y, to.z - at.z)] ?: return null
		edges += group.firstNotNullOfOrNull { step ->
			step.directEdge(terrain, at)?.takeIf { it.to == to && it.standingStart && it.flips.isEmpty() }
		} ?: return null
	}
	return CoarseRoutePlan(revision, nodes, edges, edges.sumOf { it.lowerBoundTicks }, edges.flatMapTo(HashSet()) { it.readSet })
}
