package com.nekiplay.neopathfinder.pathing.physics

import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes
import org.junit.Assert.*
import org.junit.Test

class CollisionTest {
	@Test
	fun floorMarginDoesNotHideOutOfBoundsQueries() {
		val bounds = SimulationSnapshotBounds(-16, -64, -16, 16, 0, 16)
		val view = SnapshotSimulationEnvironment.synthetic(bounds, emptyMap())
		val box = AABB(0.2, -63.9, 0.2, 0.8, -63.1, 0.8)
		assertTrue(view.isSpaceEmpty(box))
		assertThrows(SimulationSnapshotOutOfBoundsException::class.java) {
			view.isSpaceEmpty(box.move(0.0, -1.0, 0.0))
		}
	}

	private val player = AABB(0.2, 0.0, 0.2, 0.8, 1.8, 0.8)
	private val move = Vec3(0.3, -0.08, 0.1)

	@Test
	fun floorClipsOnlyTheVerticalComponent() {
		fun adjust(fill: (BlockCollisions) -> Unit) =
			VanillaBlockCollisionResolver.adjust(move, player, true, 0.0) { _, blocks -> fill(blocks) }
		assertEquals(move, adjust {})
		assertEquals(Vec3(0.3, 0.0, 0.1), adjust { it.add(0, -1, 0, Shapes.block()) })
		for (shape in listOf(Shapes.block(), Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0))) {
			val clipped = adjust {
				it.add(0, -1, 0, Shapes.block())
				it.add(1, 0, 0, shape)
			}
			assertEquals(0.2, clipped.x, 1e-8)
			assertEquals(0.0, clipped.y, 1e-8)
		}
		val edge = adjust { it.add(1, -1, 0, Shapes.block()) }
		assertEquals(0.2, edge.x, 1e-8)
		assertEquals(move.y, edge.y, 0.0)
	}
}
