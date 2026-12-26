package com.nekiplay.neopathfinder.pathing.session

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.InputTape
import com.nekiplay.neopathfinder.pathing.execution.ExecutionDeviation
import com.nekiplay.neopathfinder.pathing.execution.ExecutionInputResult
import com.nekiplay.neopathfinder.pathing.execution.ExecutionObservationResult
import com.nekiplay.neopathfinder.pathing.execution.TrajectoryExecutionCursor
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.rollout.SimulatedTrajectoryFrame
import com.nekiplay.neopathfinder.pathing.rollout.TrajectoryRolloutEngine
import com.nekiplay.neopathfinder.pathing.search.TrajectoryPlan
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import org.junit.Assert.*
import org.junit.Test

class StepHeightReplayTest {
	private val raised = PlayerPhysicsProfile.VANILLA.copy(stepHeight = 1.2f.toDouble())
	private val lowered = raised.copy(stepHeight = 0.6f.toDouble())

	private fun terrain(height: (Int) -> Int) = SnapshotSimulationEnvironment.synthetic(
		SimulationSnapshotBounds(-10, -20, -10, 10, 10, 40),
		buildMap {
			for (z in -2..32) for (x in -2..2) put(BlockPos(x, height(z) - 1, z), SnapshotBlockPhysics.FULL_CUBE)
		},
	)

	private fun walk(world: SnapshotSimulationEnvironment, x: Double = 0.5): TrajectoryPlan {
		val start = MovementSimulationState.synthetic(raised, Vec3(x, 0.0, 0.5), Rotation.ZERO, Vec3(0.0, -0.0784, 0.0))
		val tape = InputTape(List(100) { MovementSimulationInput(forward = if (it < 70) 1.0 else 0.0) })
		val result = TrajectoryRolloutEngine.rollout(start, raised, world, tape, tape.frameCount)
		assertTrue(result.completed)
		return TrajectoryPlan(0L, raised, start, List(tape.frameCount) { emptySet() }, tape, result.frames, emptyList())
	}

	@Test
	fun onlyAirborneRoundingCanCrossAColumnBoundary() {
		val plan = walk(terrain { -(it / 3) }, x = -0.0003)
		fun observe(index: Int, dx: Double): ExecutionObservationResult {
			val cursor = TrajectoryExecutionCursor(plan, index)
			val before = if (index == 0) plan.initialState else plan.frames[index - 1].state
			assertTrue(cursor.nextInput(before) is ExecutionInputResult.Apply)
			val state = plan.frames[index].state
			return cursor.observeAfterTick(state.copy(
				position = state.position.add(dx, 0.0, 0.0),
				boundingBox = state.boundingBox.move(dx, 0.0, 0.0),
				velocityAffectingPos = state.velocityAffectingPos.east(),
			))
		}
		val fall = plan.frames.first { !it.state.onGround && it.state.supportingBlockPos == null }.index
		assertEquals(ExecutionObservationResult.Accepted, observe(fall, 0.0004))
		assertTrue(observe(fall, 0.0) is ExecutionObservationResult.Rejected)
		assertTrue(observe(fall, 0.001) is ExecutionObservationResult.Rejected)
		assertTrue(observe(0, 0.0004) is ExecutionObservationResult.Rejected)
	}

	@Test
	fun frame302CrossesAnAirColumnWithoutRestartingTheTape() {
		val rotation = Rotation(174.676, 0.0)
		val expected = MovementSimulationState.synthetic(raised, Vec3(-73.0009, 160.1537, -30.9062), rotation,
			Vec3(0.2722, -0.0471, -0.3464), onGround = false, isSprinting = true)
		val live = MovementSimulationState.synthetic(raised, Vec3(-72.9985, 160.1537, -30.9055), rotation,
			Vec3(0.2723, -0.0471, -0.3464), onGround = false, isSprinting = true)
		val idle = MovementSimulationState.synthetic(raised, Vec3(-72.5, 160.0, -31.5), rotation)
		val tape = InputTape(List(320) { MovementSimulationInput(forward = if (it == 302) 1.0 else 0.0) })
		val frames = List(tape.frameCount) { SimulatedTrajectoryFrame(it, tape[it], if (it == 302) expected else idle) }
		val plan = TrajectoryPlan(0L, raised, idle, List(tape.frameCount) { emptySet() }, tape, frames, emptyList())
		val bounds = SimulationSnapshotBounds(-96, 144, -48, -49, 175, -17)
		val air = SnapshotSimulationEnvironment.synthetic(bounds, emptyMap())
		fun observe(world: SnapshotSimulationEnvironment?, state: MovementSimulationState): ExecutionObservationResult {
			val cursor = TrajectoryExecutionCursor(plan, 302, world)
			assertTrue(cursor.nextInput(idle) is ExecutionInputResult.Apply)
			val result = cursor.observeAfterTick(state)
			if (result == ExecutionObservationResult.Accepted) assertTrue(cursor.nextInput(state) is ExecutionInputResult.Apply)
			return result
		}
		assertEquals(ExecutionObservationResult.Accepted, observe(air, live))
		assertTrue(observe(null, live) is ExecutionObservationResult.Rejected)
		for (y in 159..160) {
			val solid = SnapshotSimulationEnvironment.synthetic(bounds, mapOf(BlockPos(-73, y, -31) to SnapshotBlockPhysics.FULL_CUBE))
			assertTrue(observe(solid, live) is ExecutionObservationResult.Rejected)
		}
		assertTrue(observe(air, live.copy(touchingWater = true)) is ExecutionObservationResult.Rejected)
		assertTrue(observe(air, live.copy(position = live.position.add(0.01, 0.0, 0.0),
			boundingBox = live.boundingBox.move(0.01, 0.0, 0.0))) is ExecutionObservationResult.Rejected)
	}

	@Test
	fun repeatedDropsAcceptLowerStepHeightThroughLanding() {
		val world = terrain { -(it / 3) }
		val plan = walk(world)
		val cursor = TrajectoryExecutionCursor(plan)
		var prev = plan.initialState
		var landings = 0
		for ((frame, _, state) in plan.frames) {
			if (!prev.onGround && state.onGround) landings++
			assertTrue("frame $frame", plan.acceptsProfile(lowered, world, frame, afterInput = false))
			assertTrue(cursor.nextInput(prev) is ExecutionInputResult.Apply)
			val live = if (state.onGround) raised else lowered
			assertTrue(plan.acceptsProfile(live, world, frame, afterInput = true))
			assertFalse(cursor.observeAfterTick(state) is ExecutionObservationResult.Rejected)
			prev = state
		}
		assertTrue(landings >= 4)
		assertEquals(plan.tape.frameCount, cursor.nextFrame)
	}

	@Test
	fun stepUpRequiresHeightOnlyWhenItIsUsed() {
		val world = terrain { if (it >= 3) 1 else 0 }
		val plan = walk(world)
		val climb = plan.frames.first { it.state.position.y > 0.0 }.index
		assertTrue(plan.acceptsProfile(lowered, world, climb - 1, afterInput = false))
		assertFalse(plan.acceptsProfile(lowered, world, climb, afterInput = false))
		assertTrue(plan.acceptsProfile(lowered, world, climb, afterInput = true))
	}

	@Test
	fun missingTerrainOtherProfileChangesAndActualDriftStillReject() {
		val world = terrain { -(it / 3) }
		val plan = walk(world)
		assertFalse(plan.acceptsProfile(lowered, null, 0, afterInput = false))
		val slower = lowered.copy(movementSpeed = 0.08)
		assertFalse(plan.acceptsProfile(slower, world, 0, afterInput = false))
		assertFalse(plan.acceptsProfile(slower, world, 0, afterInput = true))
		val fall = plan.frames.first { !it.state.onGround }
		val cursor = TrajectoryExecutionCursor(plan, fall.index)
		assertTrue(cursor.nextInput(plan.frames[fall.index - 1].state) is ExecutionInputResult.Apply)
		val shifted = fall.state.copy(position = fall.state.position.add(0.0, 0.25, 0.0))
		val rejection = cursor.observeAfterTick(shifted) as ExecutionObservationResult.Rejected
		assertTrue(rejection.deviation is ExecutionDeviation.Position)
	}
}
