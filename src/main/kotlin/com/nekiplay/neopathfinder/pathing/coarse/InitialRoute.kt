package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.actions.MotionTemplate
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.canStandAt
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap
import net.minecraft.core.BlockPos
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot

private const val BLOCKED: Byte = 1
private const val STANDABLE: Byte = 2
private const val CLOSED: Byte = 3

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
	if (distance !in (if (local) 1..16 else 17..1024) || !view.isKnown(goal.x, goal.y, goal.z)) return null
	val limit = when {
		local -> 256
		distance < 48 -> 1_024
		else -> 12_000
	}
	// Tall climbs often leave the horizontal corridor to reach stairs or an upper ledge.
	val climb = !local && goal.y - start.y >= 16
	val terrain = view.cursor()
	class Step(val at: Stance, val via: CoarseEdge?, val parent: Step?, val score: Double)
	class Candidate(val at: Stance, val prefix: Step, val template: MotionTemplate?, val priority: Double)
	val queue = PriorityQueue<Candidate>(compareBy { it.priority })
	// Keep the boundary so detours can resume without repeating validated work.
	// Limit each band even if the frontier never empties along a blocked wall.
	val deferred = ArrayList<Candidate>()
	val corridor = if (climb) null else ForwardCorridor(start, goal)
	// Cache footing only. A failed incoming edge must leave the cell open
	// to other moves, even when the first move had the lowest cost.
	val cells = Long2ByteOpenHashMap()
	var closed = 0

	// Rank each lost block below the goal like a 20-block horizontal detour.
	// Keep this bias out of the verified movement costs.
	fun descent(from: Stance, to: Stance): Double =
		if (climb) 280.0 * (minOf(from.y, goal.y) - to.y).coerceAtLeast(0) else 0.0

	val steps = moves.templates.filter {
		val span = maxOf(abs(it.dx), abs(it.dz))
		when (it.movement) {
			MovementId.WALK, MovementId.STEP_UP, MovementId.WALK_OFF -> true
			MovementId.DROP -> span <= 1 && it.dy >= -4
			else -> false
		}
	}
	// A route over the goal may need a longer drop to reach the lower floor.
	val ledgeSteps = if (!climb) steps else steps + moves.templates.filter {
		it.movement == MovementId.DROP && it.dy >= -3 && maxOf(abs(it.dx), abs(it.dz)) in 2..3
	}
	queue.add(Candidate(start, Step(start, null, null, 0.0), null, 0.0))
	while (closed < limit) {
		if (cancelled()) return null
		if (corridor != null && !corridor.unrestricted && (queue.isEmpty() || closed >= corridor.limit)) {
			corridor.widen()
			for (candidate in deferred) queue.add(candidate)
			deferred.clear()
		}
		if (queue.isEmpty()) return null
		val candidate = queue.poll()
		val key = BlockPos.asLong(candidate.at.x, candidate.at.y, candidate.at.z)
		if (cells.get(key) == CLOSED) continue
		if (corridor != null && !corridor.contains(candidate.at)) {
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
			val verified = Step(edge.to, edge, parent, parent.score + edge.lowerBoundTicks + descent(parent.at, edge.to))
			val priority = candidate.priority + (edge.lowerBoundTicks - template.minimumTicks)
			if (priority > (queue.peek()?.priority ?: Double.POSITIVE_INFINITY)) {
				queue.add(Candidate(edge.to, verified, null, priority))
				continue
			}
			verified
		}
		cells.put(key, CLOSED)
		closed++
		if (step.at == goal) {
			val edges = generateSequence(step) { it.parent }.mapNotNull { it.via }.toList().asReversed()
			return CoarseRoutePlan(revision, listOf(start) + edges.map { it.to }, edges,
				edges.sumOf { it.lowerBoundTicks }, edges.flatMapTo(HashSet()) { it.readSet })
		}
		for (move in if (step.at.y > goal.y) ledgeSteps else steps) {
			val x = step.at.x + move.dx
			val y = step.at.y + move.dy
			val z = step.at.z + move.dz
			val targetKey = BlockPos.asLong(x, y, z)
			when (cells.get(targetKey)) {
				CLOSED, BLOCKED -> continue
				STANDABLE -> Unit
				else -> {
					if (!view.isKnown(x, y, z)) continue
					if (!terrain.canStandAt(x, y, z)) {
						cells.put(targetKey, BLOCKED)
						continue
					}
					cells.put(targetKey, STANDABLE)
				}
			}
			if (view.entityAt(x, y, z)) continue
			val target = Stance(x, y, z)
			val remaining = hypot((goal.x - target.x).toDouble(), (goal.z - target.z).toDouble())
			val height = goal.y - target.y
			val vertical = when {
				!climb -> 3.0 * abs(height)
				height > 0 -> 35.0 * height
				else -> -2.0 * height
			}
			val priority = step.score + move.minimumTicks + 14.0 * remaining + vertical + descent(step.at, target)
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
