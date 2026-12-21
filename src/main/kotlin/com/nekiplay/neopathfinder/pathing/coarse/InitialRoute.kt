package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.actions.MotionTemplate
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.canStandAt
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot

/** A bounded forward search for immediate guidance while the reverse field is incomplete. */
internal fun CoarsePlanner.initialRoute(start: Stance, revision: Long, cancelled: () -> Boolean): CoarseRoutePlan? {
	val goal = goalStance
	val terrain = view.cursor()
	if (maxOf(abs(start.x - goal.x), abs(start.z - goal.z)) !in 48..1024 ||
		!view.isKnown(goal.x, goal.y, goal.z)) return null
	class Step(val at: Stance, val via: CoarseEdge?, val parent: Step?, val cost: Double)
	class Candidate(val at: Stance, val prefix: Step, val template: MotionTemplate?, val priority: Double)
	val queue = PriorityQueue<Candidate>(compareBy { it.priority })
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
	while (queue.isNotEmpty() && closed.size < 12_000) {
		if (cancelled()) return null
		val candidate = queue.poll()
		if (candidate.at in closed) continue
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
