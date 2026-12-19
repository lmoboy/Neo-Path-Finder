package com.nekiplay.neopathfinder.pathing.rollout

import com.nekiplay.neopathfinder.pathing.actions.ControlProgram
import com.nekiplay.neopathfinder.pathing.core.PathingSection
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulator
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.physics.RefusedUseException
import com.nekiplay.neopathfinder.pathing.physics.SimulationEnvironment
import com.nekiplay.neopathfinder.pathing.physics.SimulationEnvironmentException
import com.nekiplay.neopathfinder.pathing.physics.SnapshotSectionUnavailableException
import com.nekiplay.neopathfinder.pathing.world.edit.DoorRules
import com.nekiplay.neopathfinder.pathing.world.snapshot.CellEdit
import com.nekiplay.neopathfinder.pathing.world.snapshot.EditableEnvironment

data class SimulatedTrajectoryFrame(
	val index: Int,
	val input: MovementSimulationInput,
	val state: MovementSimulationState,
)

data class FrameEdit(val frame: Int, val cell: CellEdit)

sealed interface TrajectoryRolloutTermination {
	data object Completed : TrajectoryRolloutTermination

	data class Blocked(val frame: Int, val section: PathingSection) : TrajectoryRolloutTermination

	data class Rejected(
		val frame: Int,
		val failure: SimulationEnvironmentException,
	) : TrajectoryRolloutTermination
}

data class TrajectoryRollout(
	val initialState: MovementSimulationState,
	val frames: List<SimulatedTrajectoryFrame>,
	val termination: TrajectoryRolloutTermination,
	val edits: List<FrameEdit> = emptyList(),
	val reusedFrames: Int = 0,
) {
	fun editsBefore(frameCount: Int): List<CellEdit> = edits.filter { it.frame < frameCount }.map { it.cell }

	val finalState: MovementSimulationState get() = frames.lastOrNull()?.state ?: initialState
	val completed: Boolean get() = termination === TrajectoryRolloutTermination.Completed
}

object TrajectoryRolloutEngine {
	fun rollout(
		initialState: MovementSimulationState,
		profile: PlayerPhysicsProfile,
		environment: SimulationEnvironment,
		program: ControlProgram,
		frameCount: Int,
		siblings: List<List<SimulatedTrajectoryFrame>> = emptyList(),
		observer: ((SimulatedTrajectoryFrame) -> Boolean)? = null,
	): TrajectoryRollout {
		val index = if (siblings.isEmpty()) null else FramePrefixes(0).also { siblings.forEach(it::record) }
		return rollout(initialState, profile, environment, program, frameCount, index, observer)
	}

	internal fun rollout(
		initialState: MovementSimulationState,
		profile: PlayerPhysicsProfile,
		environment: SimulationEnvironment,
		program: ControlProgram,
		frameCount: Int,
		prefixes: FramePrefixes?,
		observer: ((SimulatedTrajectoryFrame) -> Boolean)? = null,
	): TrajectoryRollout {
		require(frameCount >= 0) { "frameCount must be non-negative" }

		var simulator: MovementSimulator? = null
		var reusedFrames = 0
		var shared = prefixes?.root
		val frames = ArrayList<SimulatedTrajectoryFrame>(minOf(8, frameCount))
		var current = initialState
		var world = environment
		var edits: MutableList<FrameEdit>? = null

		for (frame in 0 until frameCount) {
			var input = program.input(frame, current)
			input.use?.let { use ->
				val editable = world as? EditableEnvironment
				val applied = editable?.let { DoorRules.edits(it, current, profile, use) }
					?: return TrajectoryRollout(initialState, frames, TrajectoryRolloutTermination.Rejected(frame, RefusedUseException(use)), edits.orEmpty(), reusedFrames)
				if (applied.isNotEmpty()) {
					world = editable.edited(applied)
					val changes = edits ?: ArrayList<FrameEdit>().also { edits = it }
					applied.mapTo(changes) { FrameEdit(frame, it) }
					if (simulator != null) simulator = MovementSimulator(profile, world, current)
				}
			}
			shared = shared?.get(input)
			val cached = shared?.frame
			if (cached != null) {
				current = cached.state
				reusedFrames++
				frames += cached
				if (observer?.invoke(cached) == true) break
				continue
			}
			val next = try {
				val active = simulator ?: MovementSimulator(profile, world, current).also { simulator = it }
				active.tickMovement(input).let { moved ->
					if (!active.burningFeet && !active.burnsNextTick(input)) return@let moved
					val retry = MovementSimulator(profile, world, current).also { simulator = it }
					input = input.copy(sneak = true)
					retry.tickMovement(input)
				}
			} catch (failure: SimulationEnvironmentException) {
				return TrajectoryRollout(
					initialState = initialState,
					frames = frames,
					termination = when (failure) {
						is SnapshotSectionUnavailableException -> TrajectoryRolloutTermination.Blocked(
							frame, PathingSection(failure.sectionX, failure.sectionY, failure.sectionZ),
						)
						else -> TrajectoryRolloutTermination.Rejected(frame, failure)
					},
					edits = edits.orEmpty(),
					reusedFrames = reusedFrames,
				)
			}
			current = next
			val simulated = SimulatedTrajectoryFrame(index = frame, input = input, state = next)
			frames += simulated
			if (observer?.invoke(simulated) == true) break
		}

		return TrajectoryRollout(
			initialState = initialState,
			frames = frames,
			termination = TrajectoryRolloutTermination.Completed,
			reusedFrames = reusedFrames,
			edits = edits.orEmpty(),
		)
	}
}
