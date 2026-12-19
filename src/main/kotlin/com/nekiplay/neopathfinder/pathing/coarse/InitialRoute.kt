package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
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
	class Step(val at: Stance, val via: CoarseEdge?, val parent: Step?, val cost: Double, val priority: Double)
	val queue = PriorityQueue<Step>(compareBy { it.priority })
	val best = hashMapOf(start to 0.0)
	val closed = HashSet<Stance>()
	val steps = moves.templates.filter {
		val span = maxOf(abs(it.dx), abs(it.dz))
		when (it.movement) {
			MovementId.WALK, MovementId.STEP_UP, MovementId.WALK_OFF -> true
			MovementId.DROP -> span <= 1 && it.dy >= -4
			else -> false
		}
	}
	queue.add(Step(start, null, null, 0.0, 0.0))
	while (queue.isNotEmpty() && closed.size < 12_000) {
		if (cancelled()) return null
		val step = queue.poll()
		if (!closed.add(step.at)) continue
		if (step.at == goal) {
			val edges = generateSequence(step) { it.parent }.mapNotNull { it.via }.toList().asReversed()
			return CoarseRoutePlan(revision, listOf(start) + edges.map { it.to }, edges,
				step.cost, edges.flatMapTo(HashSet()) { it.readSet })
		}
		for (template in steps) {
			val target = step.at.offset(template.dx, template.dy, template.dz)
			if (target in closed || !view.isKnown(target.x, target.y, target.z) ||
				view.entityAt(target.x, target.y, target.z) || !terrain.canStandAt(target.x, target.y, target.z)) continue
			val edge = template.edge(terrain, step.at) ?: continue
			val to = edge.to
			if (!edge.standingStart || edge.flips.isNotEmpty() || to != target) continue
			val cost = step.cost + edge.lowerBoundTicks
			if (cost >= (best[to] ?: Double.POSITIVE_INFINITY)) continue
			best[to] = cost
			// Bias toward horizontal progress. These estimates only order the queue.
			// The published costs come from the validated movement templates.
			val remaining = hypot((goal.x - to.x).toDouble(), (goal.z - to.z).toDouble())
			queue.add(Step(to, edge, step, cost, cost + 14.0 * remaining + 3.0 * abs(goal.y - to.y)))
		}
	}
	return null
}
