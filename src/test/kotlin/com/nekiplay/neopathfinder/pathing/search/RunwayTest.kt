package com.nekiplay.neopathfinder.pathing.search

import org.junit.Assert.*
import org.junit.Test

class RunwayTest {
	@Test
	fun refillFollowsConfiguredRunway() {
		val config = SearchConfig.horizon()
		assertEquals(6, config.firstWalkFrames())
		assertTrue(config.needsRefill(20))
		assertFalse(config.needsRefill(21))
		assertTrue(config.needsRefill(-1))
		assertEquals(3, config.copy(horizonCommitFrames = 3).firstWalkFrames())
	}
}
