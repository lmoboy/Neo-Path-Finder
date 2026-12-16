package com.nekiplay.neopathfinder.pathing.session

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.ControlProgram
import com.nekiplay.neopathfinder.pathing.actions.control.yawTowards
import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanningState
import com.nekiplay.neopathfinder.pathing.coarse.CoarseRoutePlan
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput
import com.nekiplay.neopathfinder.pathing.search.AttemptAccumulator
import com.nekiplay.neopathfinder.pathing.search.Certifier
import com.nekiplay.neopathfinder.pathing.search.MotionPlanResult
import com.nekiplay.neopathfinder.pathing.search.PublishedPath
import com.nekiplay.neopathfinder.pathing.search.RolloutGate
import com.nekiplay.neopathfinder.pathing.search.RouteState
import com.nekiplay.neopathfinder.pathing.search.SearchProbe
import com.nekiplay.neopathfinder.pathing.search.Solution
import com.nekiplay.neopathfinder.pathing.search.ValueAnchor
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.center
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

// While the full graph settles, only consider a short walk on clear, level ground.
internal fun openingWalk(
	request: PlanningPreparation,
	view: SnapshotSimulationEnvironment,
	revision: Long,
	cancelled: () -> Boolean,
): PublishedPath? {
	val initial = request.initial
	if (cancelled() || !initial.onGround || initial.touchingWater || initial.velocity.horizontalDistance() > 0.01 ||
		request.routeOnly || request.waypoints.isNotEmpty() || request.alternatives.isNotEmpty()
	) return null
	val start = request.start
	val dx = request.finalGoal.x - start.x
	val dz = request.finalGoal.z - start.z
	if (hypot(dx.toDouble(), dz.toDouble()) < 12.0) return null
	val distance = maxOf(abs(dx), abs(dz)).toDouble()
	fun ahead(n: Int) = Stance(start.x + (n * dx / distance).roundToInt(), start.y, start.z + (n * dz / distance).roundToInt())
	for (n in 0..3) {
		val point = ahead(n)
		if (view.entityAt(point.x, point.y, point.z) || view.entityAt(point.x, point.y + 1, point.z) ||
			view.voxel(point.x, point.y - 1, point.z) != CoarseVoxel.FULL_BLOCK ||
			view.voxel(point.x, point.y, point.z) != CoarseVoxel.AIR ||
			view.voxel(point.x, point.y + 1, point.z) != CoarseVoxel.AIR
		) return null
	}
	val goal = ahead(2)
	val library = CoarsePlanningState.libraryFor(request.moveOptions)
	val nodes = listOf(start, ahead(1), goal)
	val edges = nodes.zipWithNext { from, to ->
		val template = library.templates.firstOrNull {
			it.movement == MovementId.WALK && it.dx == to.x - from.x && it.dy == 0 && it.dz == to.z - from.z
		} ?: return null
		template.edge(view, from)?.takeIf { it.flips.isEmpty() } ?: return null
	}
	val route = CoarseRoutePlan(
		revision, nodes, edges, edges.sumOf { it.lowerBoundTicks }, edges.flatMapTo(HashSet()) { it.readSet },
	)
	val state = RouteState(route, view)
	val config = request.seedConfig.copy(
		goalRadius = 0.2,
		stableStopFrames = maxOf(6, request.seedConfig.stableStopFrames),
		touchArrival = false,
	)
	val yaw = yawTowards(state.goalPoint, initial)
	if (abs(Rotation.wrap(yaw - initial.rotation.yaw)) > config.turning.degreesPerTick) return null
	val gate = RolloutGate(request.profile, view, config, state)
	val points = nodes.map { it.center(view) }
	val attempts = AttemptAccumulator(SearchProbe.NONE)
	val root = ValueAnchor(initial, start, 0, 0, 0, null, emptyList())
	val certifier = Certifier(initial, request.profile, view, cancelled, state, attempts)
	// Release forward and coast to a complete stop so a late successor can still start here.
	for (steps in 1..16) {
		if (cancelled()) return null
		val program = ControlProgram { frame, observed ->
			MovementSimulationInput(
				forward = if (frame < steps) 1.0 else 0.0,
				rotation = config.turning.yawTo(observed, yaw),
			)
		}
		val trial = gate.run(initial, points, program, minOf(config.maxFrames, steps + 18))
		val rollout = trial.rollout
		attempts.record(rollout, trial.stopFrame != null, state.goalPoint, trial.diagnostic)
		if (trial.failed || !rollout.completed) return null
		for (frame in rollout.frames) {
			val body = frame.state
			if (!body.onGround || body.touchingWater || body.horizontalCollision || frame.input.sneak) return null
		}
		if (trial.stopFrame == null || rollout.finalState.velocity.horizontalDistance() != 0.0) continue
		if (rollout.finalState.position.y != initial.position.y) return null
		val result = certifier.certify(Solution(root, rollout.frames)) as? MotionPlanResult.Success ?: return null
		return PublishedPath(
			route, result.plan, result.safeAnchorStance, result.safeAnchorFrame, result.attemptCount,
			System.currentTimeMillis() - request.startedMillis, request.finalGoal, partial = true, publicationSequence = 1,
		)
	}
	return null
}
