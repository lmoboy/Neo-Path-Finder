package com.nekiplay.neopathfinder.pathing.graph

import org.junit.Assert.*
import org.junit.Test

class EdgeListTest {
	@Test
	fun collisionsAndRemovalPreserveMinimumCosts() {
		val edges = EdgeList()
		for (key in -100L..100L) edges.append(key, 5.0)
		for (key in -100L..100L) {
			edges.addMin(key, 2.0)
			edges.addMin(key, 3.0)
		}
		assertEquals(201, edges.size)
		val copy = edges.copy()
		edges.clear()
		assertFalse(1L in edges)
		for (key in -100L..100L) {
			assertEquals(2.0, copy.costOf(key), 0.0)
			assertTrue(copy.remove(key))
			assertFalse(key in copy)
		}
		edges.add(Long.MIN_VALUE, 1.0)
		assertTrue(Long.MIN_VALUE in edges)
	}
}
