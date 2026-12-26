package com.nekiplay.neopathfinder.pathing.physics

import com.nekiplay.neopathfinder.pathing.actions.InputTape
import com.nekiplay.neopathfinder.pathing.launch.BallisticProfile
import com.nekiplay.neopathfinder.pathing.rollout.FramePrefixes
import com.nekiplay.neopathfinder.pathing.rollout.TrajectoryRolloutEngine
import com.nekiplay.neopathfinder.pathing.actions.families.jump.feasibleDelays
import com.lambda.interaction.managers.rotating.Rotation
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.junit.Assert.*
import org.junit.Test

class MovementSimulatorTest {
	private val profile = PlayerPhysicsProfile(0.1, 0.3, 0.08, 0.42, 0.6, 0.0, false, 0.6, 1.8)
	private val start = MovementSimulationState.synthetic(profile, Vec3.ZERO, Rotation.ZERO)
	private val jump = MovementSimulationInput(jump = true)

	private object Floor : SimulationEnvironment {
		override fun slipperiness(pos: BlockPos) = 0.6
		override fun velocityMultiplier(pos: BlockPos) = 1.0
		override fun jumpVelocityMultiplier(pos: BlockPos) = 1.0
		override fun isFenceLike(pos: BlockPos) = false
		override fun isSpaceEmpty(box: AABB) = box.minY >= 0
		override fun findSupportingBlockPos(box: AABB, entityPos: Vec3) =
			if (box.minY <= 0) BlockPos(0, -1, 0) else null
		override fun adjustMovementForCollisions(movement: Vec3, boundingBox: AABB, onGround: Boolean, stepHeight: Double) =
			Vec3(movement.x, maxOf(movement.y, -boundingBox.minY), movement.z)
	}

	private fun pad(restitution: Double) = object : SimulationEnvironment by Floor {
		override fun bounceFactor(pos: BlockPos) = restitution
		override fun dampensSteppingSpeed(pos: BlockPos) = restitution == 1.0
	}

	@Test
	fun lobbySlimeLandingMatchesTheRecordedSixteenBlockDrop() {
		val initial = MovementSimulationState.synthetic(profile, Vec3(0.0, 16.0, 0.0), Rotation.ZERO, onGround = false)
		val simulator = MovementSimulator(profile, pad(1.0), initial)
		val input = MovementSimulationInput()
		val landing = generateSequence { simulator.tickMovement(input) }.take(30).first { it.onGround }
		assertEquals(1.3033443454849887, landing.velocity.y, 1e-12)
		val arc = requireNotNull(BallisticProfile.VANILLA.bounce(entrySpeed = 0.0, drop = 16.0, rise = -15.0))
		assertEquals(landing.velocity.y, arc.heights[arc.contacts.single() + 1] + 16.0, 1e-12)
	}

	@Test
	fun standingGravityAndSneakingSuppressRebounds() {
		val resting = -0.0784000015258789
		for (factor in listOf(1.0, Vanilla.BED_BOUNCE_FACTOR.toDouble())) {
			val simulator = MovementSimulator(profile, pad(factor), start.copy(velocity = Vec3(0.0, resting, 0.0)))
			repeat(8) {
				val landed = simulator.tickMovement(MovementSimulationInput())
				assertTrue(landed.onGround)
				assertEquals(resting, landed.velocity.y, 1e-12)
			}
			val falling = start.copy(velocity = Vec3(0.0, -0.5, 0.0), onGround = false)
			val sneak = MovementSimulator(profile, pad(factor), falling).tickMovement(MovementSimulationInput(sneak = true))
			assertEquals(resting, sneak.velocity.y, 1e-12)
			val normal = MovementSimulator(profile, pad(factor), falling).tickMovement(MovementSimulationInput())
			assertEquals((0.5 * factor - profile.gravity) * Vanilla.VERTICAL_DRAG, normal.velocity.y, 1e-12)
		}
	}

	@Test
	fun profileShortRollouts() {
		if (System.getenv("NEOPATH_PROFILE_RUNS") == null) return
		val bean = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
		if (!bean.isThreadAllocatedMemoryEnabled) return
		val input = InputTape(List(40) { MovementSimulationInput(forward = 1.0) })
		val prefix = FramePrefixes(1)
		prefix.record(TrajectoryRolloutEngine.rollout(start, profile, Floor, input, 8).frames)
		fun run() = TrajectoryRolloutEngine.rollout(start, profile, Floor, input, 40, prefix) { it.index == 5 }
		repeat(5000) { run() }
		val gc = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()
		val before = gc.sumOf { it.collectionTime }
		val bytes = bean.currentThreadAllocatedBytes
		var frames = 0
		repeat(50000) { frames += run().frames.size }
		val allocated = bean.currentThreadAllocatedBytes - bytes
		println("shortRolloutBytesPerFrame=${allocated.toDouble() / frames} gcMs=${gc.sumOf { it.collectionTime } - before}")
		assertEquals(300000, frames)
	}

	@Test
	fun indexedFramesStopAtTheFirstDifferentInput() {
		val forward = MovementSimulationInput(forward = 1.0)
		val index = FramePrefixes(1)
		fun run(inputs: List<MovementSimulationInput>, useIndex: Boolean) =
			TrajectoryRolloutEngine.rollout(start, profile, Floor, InputTape(inputs), inputs.size, if (useIndex) index else null)
		val walk = List(8) { forward }
		index.record(run(walk, false).frames)
		val turn = walk.toMutableList().apply { set(3, jump) }
		val partial = run(turn, true)
		assertEquals(3, partial.reusedFrames)
		assertEquals(run(turn, false).frames, partial.frames)
		index.record(partial.frames)
		assertEquals(8, run(turn, true).reusedFrames)
		assertEquals(run(walk, false).frames, run(walk, true).frames)
	}

	@Test
	fun onlyImpossibleImmediateGroundLaunchesAreRemoved() {
		val waiting = start.copy(jumpingCooldown = 2, velocity = Vec3(0.0, -0.0784, 0.0))
		assertEquals(listOf(1), feasibleDelays(waiting, listOf(0)))
		assertEquals(listOf(3), feasibleDelays(waiting, listOf(0, 3)))
		for (state in listOf(waiting.copy(touchingWater = true), waiting.copy(onGround = false), waiting.copy(jumpingCooldown = 1))) {
			assertEquals(listOf(0), feasibleDelays(state, listOf(0)))
		}
		val simulator = MovementSimulator(profile, Floor, waiting)
		simulator.tickMovement(MovementSimulationInput())
		assertTrue(simulator.tickMovement(jump).position.y > 0.0)
	}

	@Test
	fun cooldownBlocksImmediateJump() {
		val ready = MovementSimulator(profile, Floor, start)
		val waiting = MovementSimulator(profile, Floor, start.copy(jumpingCooldown = 3))
		assertEquals(0.42, ready.tickMovement(jump).position.y, 1e-6)
		assertEquals(0.0, waiting.tickMovement(jump).position.y, 1e-6)
	}

	@Test
	fun replayFromApexMatchesOriginalLanding() {
		val simulator = MovementSimulator(profile, Floor, start)
		val frames = List(16) { simulator.tickMovement(if (it == 0) jump else MovementSimulationInput()) }
		val apex = frames.indices.maxBy { frames[it].position.y }
		assertEquals(1.2522, frames[apex].position.y, 0.001)
		val replay = MovementSimulator(profile, Floor, frames[apex])
		for (expected in frames.drop(apex + 1)) assertEquals(expected, replay.tickMovement(MovementSimulationInput()))
		assertTrue(frames.last().onGround)
		assertEquals(0.0, frames.last().position.y, 1e-6)
	}
}
