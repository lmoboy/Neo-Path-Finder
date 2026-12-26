package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.actions.MotionTemplate
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.canStandAt
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot

/** A bounded forward search for immediate guidance while the reverse field is incomplete. */
internal fun CoarsePlanner.initialRoute(start: Stance, revision: Long, cancelled: () -> Boolean): CoarseRoutePlan? {
	return forwardRoute(view, moves, start, goalStance, revision, cancelled = cancelled)
}

// Uses an independent cursor and queue. No access to mutable D* state.
internal fun forwardRoute(
	view: CoarseVoxelView, moves: SimpleMoveLibrary, start: Stance, goal: Stance, revision: Long,
	local: Boolean = false, cancelled: () -> Boolean,
): CoarseRoutePlan? {
	val distance = maxOf(abs(start.x - goal.x), abs(start.z - goal.z))
	if (distance !in (if (local) 1..16 else 48..1024) || !view.isKnown(goal.x, goal.y, goal.z)) return null
	val limit = if (local) 256 else 12_000
	val terrain = view.cursor()
	class Step(val at: Stance, val via: CoarseEdge?, val parent: Step?, val cost: Double)
	class Candidate(val at: Stance, val prefix: Step, val template: MotionTemplate?, val priority: Double)
	val queue = PriorityQueue<Candidate>(compareBy { it.priority })
	// Keep the boundary so detours can resume without repeating validated work.
	// Limit each band even if the frontier never empties along a blocked wall.
	val deferred = ArrayList<Candidate>()
	val corridor = ForwardCorridor(start, goal)
	val closed = HashSet<Stance>()
	val steps = moves.templates.filter {
		val span = maxOf(abs(it.dx), abs(it.dz))
		when (it.movement) {
			MovementId.WALK, MovementId.STEP_UP, MovementId.WALK_OFF -> true
			MovementId.DROP -> span <= 1 && it.dy >= -4
			else -> false
		}
	}
	queue.add(Candidate(start, Step(start, null, null, 0.0), null, 0.0))
	while (closed.size < limit) {
		if (cancelled()) return null
		if (!corridor.unrestricted && (queue.isEmpty() || closed.size >= corridor.limit)) {
			corridor.widen()
			for (candidate in deferred) queue.add(candidate)
			deferred.clear()
		}
		if (queue.isEmpty()) return null
		val candidate = queue.poll()
		if (candidate.at in closed) continue
		if (!corridor.contains(candidate.at)) {
			deferred.add(candidate)
			continue
		}
		// A failed probe must not suppress a different incoming move to this stance.
		// Only validated steps can be expanded, closed or published.
		val template = candidate.template
		val parent = candidate.prefix
		val step = if (template == null) parent else {
			val edge = template.edge(terrain, parent.at) ?: continue
			if (!edge.standingStart || edge.flips.isNotEmpty() || edge.to != candidate.at) continue
			val verified = Step(edge.to, edge, parent, parent.cost + edge.lowerBoundTicks)
			val priority = candidate.priority + (edge.lowerBoundTicks - template.minimumTicks)
			if (priority > (queue.peek()?.priority ?: Double.POSITIVE_INFINITY)) {
				queue.add(Candidate(edge.to, verified, null, priority))
				continue
			}
			verified
		}
		closed.add(step.at)
		if (step.at == goal) {
			val edges = generateSequence(step) { it.parent }.mapNotNull { it.via }.toList().asReversed()
			return CoarseRoutePlan(revision, listOf(start) + edges.map { it.to }, edges,
				step.cost, edges.flatMapTo(HashSet()) { it.readSet })
		}
		for (move in steps) {
			val target = step.at.offset(move.dx, move.dy, move.dz)
			if (target in closed || !view.isKnown(target.x, target.y, target.z) ||
				view.entityAt(target.x, target.y, target.z) || !terrain.canStandAt(target.x, target.y, target.z)) continue
			val remaining = hypot((goal.x - target.x).toDouble(), (goal.z - target.z).toDouble())
			val priority = step.cost + move.minimumTicks + 14.0 * remaining + 3.0 * abs(goal.y - target.y)
			queue.add(Candidate(target, step, move, priority))
		}
	}
	return null
}

// Distance to the horizontal start–goal segment. Do not restrict height.
// The final pass and the separate D* Lite repair can search outside all bands.
internal class ForwardCorridor(private val start: Stance, goal: Stance) {
	private val dx = (goal.x - start.x).toDouble()
	private val dz = (goal.z - start.z).toDouble()
	private val lengthSquared = dx * dx + dz * dz
	private var radius = 8
	val unrestricted get() = radius > 32
	val limit get() = radius * 64

	fun widen() {
		radius *= 2
	}

	fun contains(at: Stance): Boolean {
		if (unrestricted) return true
		val x = at.x - start.x
		val z = at.z - start.z
		val t = if (lengthSquared == 0.0) 0.0 else ((x * dx + z * dz) / lengthSquared).coerceIn(0.0, 1.0)
		val offsetX = x - dx * t
		val offsetZ = z - dz * t
		return offsetX * offsetX + offsetZ * offsetZ <= radius * radius
	}
}
