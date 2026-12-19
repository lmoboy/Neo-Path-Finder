package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.actions.MotionTemplate
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.Medium
import com.nekiplay.neopathfinder.pathing.world.canStandAt
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot

/** Work backwards from an elevated goal. Probe expensive jump arcs only when their origin is selected. */
internal fun approachRoute(
	view: CoarseVoxelView, moves: SimpleMoveLibrary, start: Stance, goal: Stance,
	revision: Long, cancelled: () -> Boolean,
): CoarseRoutePlan? {
	val terrain = view.cursor()
	if (!view.isKnown(goal.x, goal.y, goal.z)) return null
	class Link(val edge: CoarseEdge, val next: Link?)
	class Candidate(val at: Stance, val template: MotionTemplate?, val next: Link?, val cost: Double, val priority: Double)
	val queue = PriorityQueue<Candidate>(compareBy { it.priority })
	val settled = HashSet<Stance>()
	val footing = HashMap<Stance, Boolean>()
	val ground = moves.templates.filter {
		when (it.movement) {
			MovementId.WALK, MovementId.STEP_UP, MovementId.WALK_OFF, MovementId.EXIT_WATER -> true
			MovementId.JUMP -> it.dy in 0..1 && minOf(abs(it.dx), abs(it.dz)) <= 2
			else -> false
		}
	}
	val water = moves.templates.filter { it.movement in MovementId.AQUATIC && it.movement != MovementId.EXIT_WATER }
	queue.add(Candidate(goal, null, null, 0.0, 0.0))
	while (queue.isNotEmpty() && settled.size < 512) {
		if (cancelled()) return null
		val candidate = queue.poll()
		val at = candidate.at
		if (at in settled) continue
		var path = candidate.next
		var cost = candidate.cost
		if (candidate.template != null) {
			val edge = candidate.template.directEdge(terrain, at) ?: continue
			if (!edge.standingStart || edge.flips.isNotEmpty()) continue
			path = Link(edge, path)
			cost += edge.lowerBoundTicks
		}
		if (at == start) {
			val edges = generateSequence(path) { it.next }.map { it.edge }.toList()
			return CoarseRoutePlan(revision, listOf(start) + edges.map { it.to }, edges,
				cost, edges.flatMapTo(HashSet()) { it.readSet })
		}
		settled.add(at)
		val wet = terrain.medium(at.x, at.y, at.z) == Medium.WATER
		for (template in if (wet) water else ground) {
			// Limit longer jumps to forward progress. Full repair handles retreating launches.
			if (template.movement == MovementId.JUMP &&
				(at.x - start.x) * template.dx + (at.z - start.z) * template.dz <= 0) continue
			val from = at.offset(-template.dx, -template.dy, -template.dz)
			if (from in settled) continue
			val fromWater = template.movement in MovementId.AQUATIC && template.movement != MovementId.ENTER_WATER
			val usable = if (fromWater) {
				view.isKnown(from.x, from.y, from.z) && !view.entityAt(from.x, from.y, from.z) &&
					terrain.medium(from.x, from.y, from.z) == Medium.WATER
			} else footing.getOrPut(from) {
				view.isKnown(from.x, from.y, from.z) && !view.entityAt(from.x, from.y, from.z) &&
					terrain.canStandAt(from.x, from.y, from.z)
			}
			if (!usable) continue
			val distance = hypot((start.x - from.x).toDouble(), (start.z - from.z).toDouble())
			val priority = cost + template.lowerBoundTicks + 9.0 * distance + 2.0 * abs(from.y - start.y)
			queue.add(Candidate(from, template, path, cost, priority))
		}
	}
	return null
}
