package com.nekiplay.neopathfinder.pathing.session

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.search.SearchConfig
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import org.junit.Assert.*
import org.junit.Test

class OpeningWalkTest {
	private val profile = PlayerPhysicsProfile(0.1, 0.3, 0.08, 0.42, 0.6, 0.0, false, 0.6, 1.8)
	private val start = MovementSimulationState.synthetic(profile, Vec3(0.5, 0.0, 0.5), Rotation.ZERO, Vec3(0.0, -0.0784, 0.0))
	private val bounds = SimulationSnapshotBounds(-32, -32, -32, 32, 32, 32)
	private val request = PlanningPreparation(
		Stance(0, 0, 24), emptyList(), bounds, SimpleMoveOptions(), MotionConstraints(),
		start, profile, Stance(0, 0, 0), SearchConfig(), 100, 1, 1, null, false, false, false, 32, 0L,
	)
	private val ground = buildMap {
		for (x in -5..5) for (z in -5..8) put(BlockPos(x, -1, z), SnapshotBlockPhysics.FULL_CUBE)
	}

	@Test
	fun opensWithGroundedStopAndPreservesDestination() {
		val view = SnapshotSimulationEnvironment.synthetic(bounds, ground)
		val path = requireNotNull(openingWalk(request, view, 7L) { false })
		assertTrue(path.partial)
		assertEquals(request.finalGoal, path.finalGoal)
		assertEquals(7L, path.plan.snapshotRevision)
		assertTrue(path.plan.frames.all { it.state.onGround })
		assertEquals(2.5, path.plan.frames.last().state.position.z, 0.21)
		assertEquals(0.0, path.plan.frames.last().state.velocity.horizontalDistance(), 0.0)
		assertTrue(path.plan.frameDependencies.all { it.isNotEmpty() })
	}

	@Test
	fun skipsUnsafeAndInapplicableStarts() {
		val view = SnapshotSimulationEnvironment.synthetic(bounds, ground)
		val gap = SnapshotSimulationEnvironment.synthetic(bounds, ground - BlockPos(0, -1, 1))
		val wall = SnapshotSimulationEnvironment.synthetic(bounds, ground + (BlockPos(0, 1, 2) to SnapshotBlockPhysics.FULL_CUBE))
		assertNull(openingWalk(request, gap, 1) { false })
		assertNull(openingWalk(request, wall, 1) { false })
		assertNull(openingWalk(request, view, 1) { true })
		assertNull(openingWalk(request.copy(initial = start.copy(touchingWater = true)), view, 1) { false })
		assertNull(openingWalk(request.copy(initial = start.copy(onGround = false)), view, 1) { false })
		assertNull(openingWalk(request.copy(routeOnly = true), view, 1) { false })
		assertNull(openingWalk(request.copy(finalGoal = Stance(0, 0, -20)), view, 1) { false })
		assertNull(openingWalk(request.copy(waypoints = listOf(Stance(5, 0, 0))), view, 1) { false })
		assertNull(openingWalk(request.copy(finalGoal = Stance(0, 0, 2)), view, 1) { false })
	}
}
