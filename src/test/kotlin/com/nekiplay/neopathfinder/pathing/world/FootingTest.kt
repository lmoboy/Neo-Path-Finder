package com.nekiplay.neopathfinder.pathing.world

import com.nekiplay.neopathfinder.pathing.core.Stance
import net.minecraft.world.phys.shapes.Shapes
import org.junit.Assert.assertEquals
import org.junit.Test

class FootingTest {
	@Test
	fun partialFloorAndOverhangKeepDistinctSupportAndClearanceBoundaries() {
		for (origin in listOf(0, -23, 29_999_900)) {
			val view = object : CoarseVoxelView {
				override fun voxel(x: Int, y: Int, z: Int) = CoarseVoxel.AIR
				override fun collisionShape(x: Int, y: Int, z: Int) = when {
					x != origin || z != -origin -> Shapes.empty()
					y == -1 -> Shapes.box(0.125, 0.0, 0.25, 0.75, 0.5, 0.875)
					y == 1 -> Shapes.box(0.625, 0.0, 0.875, 1.0, 1.0, 1.0)
					else -> Shapes.empty()
				}
			}
			val holds = Footing.holds(view, Stance(origin, 0, -origin))
			for (x in -5..21) for (z in -5..21) {
				// Feet need 0.02 blocks of support. Any overlap with the overhang blocks the head.
				val supported = x in -2..16 && z in 0..18
				val obstructed = x >= 6 && z >= 10
				val expected = if (supported && !obstructed) -0.5 else null
				assertEquals("origin=$origin x=$x z=$z", expected, holds.at(origin + x / 16.0, -origin + z / 16.0))
			}
		}
	}
}
