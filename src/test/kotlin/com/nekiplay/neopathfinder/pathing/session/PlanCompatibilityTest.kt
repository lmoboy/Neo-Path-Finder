package com.nekiplay.neopathfinder.pathing.session

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.search.SearchConfig
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import net.minecraft.world.phys.Vec3
import org.junit.Assert.*
import org.junit.Test

class PlanCompatibilityTest {
	@Test
	fun reuseRequiresMatchingPhysicsAndGoals() {
		val profile = PlayerPhysicsProfile(0.1, 0.3, 0.08, 0.42, 0.6, 0.0, false, 0.6, 1.8)
		val state = MovementSimulationState.synthetic(profile, Vec3.ZERO, Rotation.ZERO)
		val request = PlanningPreparation(
			Stance(0, 0, 5), emptyList(), SimulationSnapshotBounds(-10, -5, -10, 10, 5, 10),
			SimpleMoveOptions(), MotionConstraints(), state, profile, Stance(0, 0, 0), SearchConfig(),
			100, 1, 1, null, false, false, false, 10, 0L,
		)
		assertTrue(compatiblePlan(request, request.copy(startedMillis = 100L)))
		val slower = request.copy(profile = profile.copy(movementSpeed = 0.075))
		val raised = request.copy(profile = profile.copy(stepHeight = 1.2))
		assertTrue(request.compatibleGraph(raised))
		assertFalse(compatiblePlan(request, raised))
		assertTrue(request.compatibleGraph(slower))
		assertFalse(request.compatibleGraph(slower.copy(moveOptions = request.moveOptions.copy(allowSwimming = false))))
		assertFalse(compatiblePlan(request, slower))
		assertFalse(request.compatibleGraph(slower.copy(profile = slower.profile.copy(gravity = 0.06))))
		assertFalse(request.compatibleGraph(request.copy(alternatives = listOf(request.start))))
		for (changed in listOf(
			state.copy(jumpingCooldown = 3), state.copy(air = 1), state.copy(waterHeight = 0.5),
			state.copy(horizontalCollision = true), state.copy(doubleTapSprintTicks = 2),
		)) assertFalse(compatiblePlan(request, request.copy(initial = changed)))
		assertFalse(compatiblePlan(request, request.copy(alternatives = listOf(request.start))))
		assertFalse(compatiblePlan(request, request.copy(routeOnly = true)))
	}
}
