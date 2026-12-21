package com.nekiplay.neopathfinder.pathing.search

import com.nekiplay.neopathfinder.pathing.actions.ControlProgram
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.control.Toggling
import com.nekiplay.neopathfinder.pathing.core.HorizontalPoint
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.physics.besideHoney
import com.nekiplay.neopathfinder.pathing.physics.landingRule
import com.nekiplay.neopathfinder.pathing.rollout.RolloutEvaluator
import com.nekiplay.neopathfinder.pathing.rollout.RolloutVerdict
import com.nekiplay.neopathfinder.pathing.rollout.TrajectoryDiagnostic
import com.nekiplay.neopathfinder.pathing.rollout.TrajectoryRollout
import com.nekiplay.neopathfinder.pathing.rollout.TrajectoryRolloutEngine
import com.nekiplay.neopathfinder.pathing.world.climbableAt
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment

internal class GatedRollout(
	val rollout: TrajectoryRollout,
	val stopFrame: Int?,
	val failed: Boolean,
	val diagnostic: TrajectoryDiagnostic?,
)

internal class RolloutGate(
	val profile: PlayerPhysicsProfile,
	private val environment: SnapshotSimulationEnvironment,
	private val config: MotionConstraints,
	private val route: RouteState,
) {
	fun run(
		from: MovementSimulationState,
		points: List<HorizontalPoint>,
		program: ControlProgram,
		frameCount: Int,
		descentAllowance: Double = 0.0,
		world: SnapshotSimulationEnvironment = environment,
		allowDeferredStop: Boolean = true,
	): GatedRollout {
		val evaluator = RolloutEvaluator(
			from, points, route.goalPoint, config,
			descentAllowance = descentAllowance,
			climbing = { world.climbableAt(it) },
			sliding = { world.besideHoney(it) },
			landingRule = { world.landingRule(it) },
			lava = { world.lavaWithin(it) },
		)
		var stopFrame: Int? = null
		var failure: TrajectoryDiagnostic? = null
		var deferred = -1
		val rollout = TrajectoryRolloutEngine.rollout(
			initialState = from,
			profile = profile,
			environment = world,
			program = program,
			frameCount = frameCount,
		) { frame ->
			when (val verdict = evaluator.observe(frame.index, frame.state)) {
				is RolloutVerdict.Stopped -> {
					if ((program as? Toggling)?.defersStop(verdict.frame) == true) {
						deferred = frame.index
						false
					} else {
						stopFrame = verdict.frame; true
					}
				}
				is RolloutVerdict.Failed -> {
					failure = verdict.diagnostic; true
				}
				is RolloutVerdict.Continue -> false
			}
		}
		// A shortened comparison horizon must not count an unfinished door action as a stop.
		if (allowDeferredStop && stopFrame == null && failure == null && deferred >= 0 && deferred == rollout.frames.lastIndex) stopFrame = deferred
		val diagnostic = if (stopFrame != null) null else failure ?: evaluator.terminalDiagnostic(rollout)
		return GatedRollout(rollout, stopFrame, failure != null, diagnostic)
	}
}
