package com.nekiplay.neopathfinder.pathing.session

import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.coarse.SimpleMoveLibrary
import com.nekiplay.neopathfinder.pathing.coarse.CoarseRoutePlan
import com.nekiplay.neopathfinder.pathing.coarse.ValueField
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.search.ExecutionFeedback
import com.nekiplay.neopathfinder.pathing.search.LegSource
import com.nekiplay.neopathfinder.pathing.search.MotionPlanResult
import com.nekiplay.neopathfinder.pathing.search.PublishedPath
import com.nekiplay.neopathfinder.pathing.search.SearchClock
import com.nekiplay.neopathfinder.pathing.search.SearchConfig
import com.nekiplay.neopathfinder.pathing.search.SearchLoop
import com.nekiplay.neopathfinder.pathing.search.SearchProbe
import com.nekiplay.neopathfinder.pathing.search.SearchStats
import com.nekiplay.neopathfinder.pathing.search.SystemSearchClock
import com.nekiplay.neopathfinder.pathing.search.WorldLink
import com.nekiplay.neopathfinder.pathing.world.snapshot.CellEdit
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment

internal fun walkHorizon(
	route: CoarseRoutePlan,
	moves: SimpleMoveLibrary,
	initial: MovementSimulationState,
	profile: PlayerPhysicsProfile,
	snapshot: SnapshotSimulationEnvironment,
	seedConfig: MotionConstraints,
	execution: ExecutionFeedback = ExecutionFeedback.DETACHED,
	publish: (PublishedPath, Boolean) -> Unit,
	started: Long,
	searchConfig: SearchConfig = SearchConfig.horizon(),
	world: WorldLink? = null,
	clock: SearchClock = SystemSearchClock(),
	cancelled: () -> Boolean = { false },
	finalGoal: Stance = route.goal,
	field: ValueField,
	probe: SearchProbe = SearchProbe.NONE,
	onConcluded: ((SearchStats) -> Unit)? = null,
	parallelism: Int = 1,
	legs: LegSource? = null,
	rootEdits: List<CellEdit> = emptyList(),
): PathPlanResult {
	var published = 0
	var lastTape: List<MovementSimulationInput>? = null

	fun stamp(seed: MotionPlanResult.Success, partial: Boolean, sequence: Int): PublishedPath {
		val planMillis = System.currentTimeMillis() - started
		val finalGoal = legs?.finalGoal ?: finalGoal
		return PublishedPath(
			route = seed.sourceRoute,
			plan = seed.plan,
			safeAnchorStance = seed.safeAnchorStance,
			safeAnchorFrame = seed.safeAnchorFrame,
			attempts = seed.attemptCount,
			planMillis = planMillis,
			finalGoal = finalGoal,
			partial = partial || seed.sourceRoute.goal != finalGoal,
			publicationSequence = sequence,
			legTouches = seed.legTouches,
		)
	}

	val result = SearchLoop(
		route, moves.catalog, field, initial, profile, snapshot, seedConfig, searchConfig,
		onPublish = { step, arrives ->
			if (!cancelled()) {
				publish(stamp(step, partial = !arrives, sequence = published + 1), published > 0)
				published++
				lastTape = step.plan.tape.asList()
			}
		},
		execution = execution,
		clock = clock,
		cancelled = cancelled,
		world = world,
		finalGoal = finalGoal,
		probe = probe,
		onConcluded = onConcluded,
		parallelism = parallelism,
		legs = legs,
		rootEdits = rootEdits,
	).run()

	return when (result) {
		MotionPlanResult.Cancelled -> PathPlanResult.Cancelled
		is MotionPlanResult.Success ->
			PathPlanResult.Planned(stamp(result, partial = false, sequence = if (result.plan.tape.asList() == lastTape) published else published + 1))

		else -> PathPlanResult.Failed("the search dead-ended (${describeRefusal(result)})")
	}
}

private fun describeRefusal(result: MotionPlanResult): String = when (result) {
	is MotionPlanResult.NoSafeStop -> buildString {
		append(result.attemptCount).append(" attempts")
		append(", deepest route index ").append(result.exhaustion.deepestRouteIndex)
		result.remainingStart?.let { append(", stalled at ").append(it) }
		result.nearest?.let { nearest ->
			append(
				", nearest miss %.2f blocks after %d frames"
					.format(nearest.finalGoalError, nearest.simulatedFrames),
			)
			nearest.diagnostic?.let { append(" (").append(it).append(")") }
		}
		append("; ").append(result.exhaustion)
	}
	is MotionPlanResult.UnstableReplay -> "unstable replay: ${result.reason}"
	is MotionPlanResult.UnsupportedRoute -> "unsupported movements ${result.movements}"
	else -> result::class.simpleName ?: "unknown"
}
