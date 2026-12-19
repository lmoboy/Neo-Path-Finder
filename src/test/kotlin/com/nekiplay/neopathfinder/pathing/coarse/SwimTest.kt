package com.nekiplay.neopathfinder.pathing.coarse

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.physics.WaterPhysics
import com.nekiplay.neopathfinder.pathing.session.PlanningPreparation
import com.nekiplay.neopathfinder.pathing.session.swimCrossing
import com.nekiplay.neopathfinder.pathing.session.swimExit
import com.nekiplay.neopathfinder.pathing.search.SearchConfig
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes
import org.junit.Assert.assertTrue
import org.junit.Test

class SwimTest {
	@Test
	fun crossWithoutSprinting() = crossSubmergedTunnel(false)

	@Test
	fun crossWithSprinting() = crossSubmergedTunnel(true)

	private fun crossSubmergedTunnel(sprint: Boolean) {
		val library = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val water = SnapshotBlockPhysics(Shapes.empty(), coarseVoxel = CoarseVoxel.WATER, water = WaterPhysics(1f, Vec3.ZERO))
		val bounds = SimulationSnapshotBounds(-32, -64, -32, 48, 0, 64)
		val view = SnapshotSimulationEnvironment.synthetic(
			bounds,
			buildMap {
				for (x in 6..8) for (z in 0..28) for (y in -64..-61) {
					val depth = when (z) {
						11 -> 1
						12 -> 2
						13, 17, 18 -> 3
						in 14..16 -> if (y == -61) 0 else 3
						else -> 0
					}
					put(BlockPos(x, y, z), if (y >= -60 - depth) water else SnapshotBlockPhysics.FULL_CUBE)
				}
				for (x in 6..8) for (z in 14..16) for (y in -59..-55) put(BlockPos(x, y, z), SnapshotBlockPhysics.FULL_CUBE)
			},
		)
		val planner = CoarsePlanner(view, library, Stance(7, -60, 9), Stance(7, -60, 22))
		assertTrue(planner.repair().converged)
		planner.expandSearchField()
		val route = requireNotNull(planner.routePlan(1))
		val profile = PlayerPhysicsProfile(0.1, 0.3, 0.08, 0.42, 0.6, 0.0, false, 0.6, 1.8)
		val initial = MovementSimulationState.synthetic(profile, Vec3(7.5, -60.0, 9.5), Rotation.ZERO)
		val request = PlanningPreparation(
			finalGoal = Stance(7, -60, 28), waypoints = emptyList(), bounds = bounds,
			moveOptions = SimpleMoveOptions(), seedConfig = MotionConstraints(sprintModes = listOf(sprint)), initial = initial,
			profile = profile, start = route.nodes.first(), searchConfig = SearchConfig.horizon(),
			coarseExpansionBudget = 4000, plannerThreads = 1, improverThreads = 1, dumpDirectory = null,
			dumpAllPlans = false, liveImprover = false, useBaritoneCache = false, searchDistance = 8,
			startedMillis = System.currentTimeMillis(),
		)
		val exit = requireNotNull(route.swimExit())
		val crossing = requireNotNull(swimCrossing(request, view, library, exit, 1, emptyList()) { false })
		assertTrue(crossing.partial && crossing.finalGoal == request.finalGoal)
		val frames = crossing.plan.frames
		for (z in 14..16) {
			assertTrue("Missed submerged cell $z", frames.any { it.state.eyeInWater && it.state.position.z.toInt() == z })
		}
		assertTrue(frames.last().state.onGround && frames.last().state.position.z >= exit.z)
	}
}
