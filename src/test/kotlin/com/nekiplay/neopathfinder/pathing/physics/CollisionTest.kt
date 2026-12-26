package com.nekiplay.neopathfinder.pathing.physics

import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes
import org.junit.Assert.*
import org.junit.Test

class CollisionTest {
	private val fence = SnapshotBlockPhysics(Shapes.box(0.25, 0.0, 0.25, 0.75, 1.5, 0.75))

	@Test
	fun overhangMaskCoversEveryCubeAndFollowsImmutableEdits() {
		val empty = ImmutableSnapshotSection.uniform(SnapshotBlockPhysics.AIR)
		for (y in 3..15 step 4) for (z in -13..-1 step 4) for (x in -16..-4 step 4) {
			val section = empty.with(x, y, z, fence)
			assertTrue(section.mayOverhang(x, y, z, x, y, z))
			assertTrue(section.mayOverhang(-16, 0, -16, -1, 15, -1))
			val other = x xor 4
			assertFalse(section.mayOverhang(other, y, z, other, y, z))
			val removed = section.with(x, y, z, SnapshotBlockPhysics.AIR)
			assertFalse(removed.mayOverhang(-16, 0, -16, -1, 15, -1))
			assertTrue(section.mayOverhang(x, y, z, x, y, z))
		}
	}

	@Test
	fun collisionMarginsKeepOverhangsAcrossSectionsAndReportMissingTerrain() {
		val bounds = SimulationSnapshotBounds(-32, -32, -32, 31, 31, 31)
		val support = BlockPos(-1, -1, -1)
		val box = AABB(-0.8, 0.4, -0.8, -0.2, 0.6, -0.2)
		val sections = ImmutableSnapshotSection.sectionsOf(mapOf(support to fence))
		val view = SnapshotSimulationEnvironment(bounds, sections, SnapshotBlockPhysics.AIR)
		assertFalse(view.isSpaceEmpty(box))
		assertEquals(support, view.findSupportingBlockPos(box, box.center))
		val missing = SnapshotSimulationEnvironment(bounds, sections, null)
		assertThrows(SnapshotSectionUnavailableException::class.java) { missing.isSpaceEmpty(box) }
	}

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
