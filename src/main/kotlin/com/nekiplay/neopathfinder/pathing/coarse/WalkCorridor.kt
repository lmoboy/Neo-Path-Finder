package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.CollisionClass
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
import kotlin.math.abs

/** First guidance only. The regular repair pass still computes the full value field. */
internal fun CoarsePlanner.flatCell(s: Stance): Boolean {
	for (y in s.y - 1..s.y + 1) {
		if (!view.isKnown(s.x, y, s.z) || view.entityAt(s.x, y, s.z)) return false
		val floor = y < s.y
		if (view.voxel(s.x, y, s.z) != (if (floor) CoarseVoxel.FULL_BLOCK else CoarseVoxel.AIR)) return false
		if (view.collisionClass(s.x, y, s.z) != (if (floor) CollisionClass.FULL else CollisionClass.EMPTY)) return false
	}
	return true
}

internal fun CoarsePlanner.straightWalk(start: Stance, revision: Long, cancelled: () -> Boolean): CoarseRoutePlan? {
	val dx = goalStance.x - start.x
	val dz = goalStance.z - start.z
	val length = maxOf(abs(dx), abs(dz))
	if (length !in 12..1024 || start.y != goalStance.y || dx != 0 && dz != 0 && abs(dx) != abs(dz)) return null
	val nodes = List(length + 1) { start.offset(dx.compareTo(0) * it, 0, dz.compareTo(0) * it) }
	return walkCorridor(nodes, revision, cancelled)
}

internal fun CoarsePlanner.walkCorridor(nodes: List<Stance>, revision: Long, cancelled: () -> Boolean): CoarseRoutePlan? {
	val steps = moves.templates.filter { it.movement == MovementId.WALK && it.dy == 0 }
	val edges = ArrayList<CoarseEdge>(nodes.size - 1)
	for ((i, node) in nodes.withIndex()) {
		if (cancelled() || !flatCell(node)) return null
		if (i == 0) continue
		val prev = nodes[i - 1]
		val step = steps.firstOrNull { it.dx == node.x - prev.x && it.dz == node.z - prev.z } ?: return null
		val edge = step.edge(view, prev) ?: return null
		if (edge.flips.isNotEmpty() || edge.to != node) return null
		edges += edge
	}
	return CoarseRoutePlan(revision, nodes, edges, edges.sumOf { it.lowerBoundTicks }, edges.flatMapTo(HashSet()) { it.readSet })
}

// A provisional route labels only its own nodes. A correction can leave the
// player between them. The follower can guide one edge into a labelled node.
internal fun FieldLabels.canWalkOntoRoute(start: Stance, view: CoarseVoxelView, moves: SimpleMoveLibrary): Boolean {
	if (!view.isKnown(start.x, start.y, start.z)) return false
	val terrain = view.cursor()
	for (step in moves.templates) {
		if (step.movement != MovementId.WALK || step.dy != 0) continue
		val to = start.offset(step.dx, 0, step.dz)
		if (!maps(to) || !view.isKnown(to.x, to.y, to.z)) continue
		if (view.entityAt(to.x, to.y, to.z) || view.entityAt(to.x, to.y + 1, to.z)) continue
		val edge = step.directEdge(terrain, start) ?: continue
		if (edge.to == to && edge.standingStart && edge.flips.isEmpty()) return true
	}
	return false
}

internal fun CoarseRoutePlan.walkLabels(): FieldLabels {
	val costs = Long2DoubleOpenHashMap(nodes.size * 2)
	costs.defaultReturnValue(Double.POSITIVE_INFINITY)
	var remaining = 0.0
	for (i in nodes.indices.reversed()) {
		for (speed in SpeedClass.entries) costs.put(PackedStance.pack(nodes[i], speed), remaining)
		if (i > 0) remaining += edges[i - 1].lowerBoundTicks
	}
	return FieldLabels(costs, nodes)
}
