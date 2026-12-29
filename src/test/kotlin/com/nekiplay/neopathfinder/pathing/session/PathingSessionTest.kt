package com.nekiplay.neopathfinder.pathing.session

import com.lambda.config.automation.AutomationConfig
import com.lambda.config.blocks.RotationConfig
import com.lambda.config.blocks.RotationMode
import com.lambda.config.blocks.SmoothRotationConfig
import com.lambda.interaction.managers.rotating.RotationManager
import com.lambda.interaction.managers.rotating.travelYaw
import com.nekiplay.neopathfinder.pathing.core.ArrivalMode
import com.nekiplay.neopathfinder.pathing.core.Stance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PathingSessionTest {
	@Test
	fun followCameraTracksTravelAcrossYawWrapAndIgnoresDriftAndTeleports() {
		assertEquals(-90f, travelYaw(0f, 0.3, 0.0, 180.0), 0.001f)
		assertEquals(40f, travelYaw(0f, -0.3, 0.0, 40.0), 0.001f)
		assertEquals(181f, travelYaw(179f, 0.017455, -1.0, 40.0), 0.01f)
		assertEquals(32f, travelYaw(32f, 0.001, 0.0, 40.0), 0f)
		assertEquals(32f, travelYaw(32f, 8.0, 0.0, 40.0), 0f)
		val config = SmoothRotationConfig(40.0, 80.0, 2.5, RotationMode.Follow)
		val request = pathingRotationRequest(config, 75.0)
		assertEquals(RotationMode.Follow, request.rotationConfig.rotationMode)
		assertEquals(75.0, request.yaw!!, 0.0)
	}

	@Test
	fun liveRefinementYieldsWhenThePartialTapeCannotContinue() {
		val session = PlanningSession()
		session.adopt(428, 7)
		assertTrue(session.canRefineLive(8))
		session.refuse(8)
		assertFalse(session.canRefineLive(8))
		assertTrue(session.canRefineLive(9))
		session.hold(451)
		assertEquals(451, session.cursorFrame())
		assertFalse(session.canRefineLive(9))

		// An accepted extension clears the hold. A later rejected edit can roll back to it.
		session.adopt(451, 9)
		session.refuse(10)
		assertTrue(session.canRefineLive(9))
	}

	@Test
	fun rotationRequestCarriesPathingConfigAndMode() {
		val lock = SmoothRotationConfig(40.0, 80.0, 2.5, RotationMode.Lock)
		val yawOnly = pathingRotationRequest(lock, 45.0)
		assertTrue(yawOnly.exact)
		assertSame(lock, yawOnly.rotationConfig)
		assertEquals(RotationMode.Lock, yawOnly.rotationConfig.rotationMode)
		assertEquals(45.0, yawOnly.yaw!!, 0.0)
		assertNull(yawOnly.pitch)

		val full = pathingRotationRequest(RotationConfig.Human, -30.0, 12.5)
		assertEquals(-30.0, full.yaw!!, 0.0)
		assertEquals(12.5, full.pitch!!, 0.0)
		assertSame(RotationConfig.Human, full.rotationConfig)
	}

	@Test
	fun walkThroughCollapsesWaypointsIntoSingleLeg() {
		val a = Stance(1, 64, 1)
		val b = Stance(2, 64, 1)
		val c = Stance(3, 64, 1)
		val groups = groupWaypoints(listOf(a, b, c), ArrivalMode.WALK_THROUGH)
		assertEquals(1, groups.size)
		assertEquals(listOf(a, b), groups[0].through)
		assertEquals(c, groups[0].goal)
		assertEquals(3, groups[0].size)
	}

	@Test
	fun standStillCreatesOneLegPerWaypoint() {
		val a = Stance(1, 64, 1)
		val b = Stance(2, 64, 1)
		val groups = groupWaypoints(listOf(a, b), ArrivalMode.STAND_STILL)
		assertEquals(2, groups.size)
		assertEquals(WaypointGroup(emptyList(), a), groups[0])
		assertEquals(WaypointGroup(emptyList(), b), groups[1])
		assertEquals(1, groups[0].size)
	}

	@Test
	fun groupingHandlesEmptyAndSingleWaypoint() {
		assertTrue(groupWaypoints(emptyList(), ArrivalMode.WALK_THROUGH).isEmpty())
		assertTrue(groupWaypoints(emptyList(), ArrivalMode.STAND_STILL).isEmpty())
		val one = Stance(5, 70, 5)
		for (mode in ArrivalMode.values()) {
			val groups = groupWaypoints(listOf(one), mode)
			assertEquals(1, groups.size)
			assertEquals(one, groups[0].goal)
			assertTrue(groups[0].through.isEmpty())
			assertEquals(1, groups[0].size)
		}
	}

	@Test
	fun sessionReleaseClearsPendingRotationRequest() {
		val request = PathingRequest(AutomationConfig.DEFAULT, Stance(0, 64, 0))
		val session = PathingSession(request, null, WaypointRoute())

		RotationManager.submit(pathingRotationRequest(RotationConfig.Human, 30.0))
		assertTrue(RotationManager.isRotating())

		session.release()

		assertFalse(RotationManager.isRotating())
		assertFalse(session.active)
	}
}
