package com.nekiplay.neopathfinder.pathing.world.streaming

import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import com.nekiplay.neopathfinder.pathing.world.snapshot.HazardRules
import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.SectionPos
import net.minecraft.world.level.chunk.LevelChunkSection
import org.junit.Assert.*
import org.junit.Test

internal open class FlatSource : TerrainSource {
	val obstacles = EntityObstacles()
	override fun trackObstacles() = obstacles.cells
	override fun isReadable(chunkX: Int, chunkZ: Int) = true
	override fun mayLoad(chunkX: Int, chunkZ: Int) = false
	override fun derive(sectionKey: Long, table: BlockPhysicsTable): ImmutableSnapshotSection? =
		ImmutableSnapshotSection.uniform(if (SectionPos.y(sectionKey) < 0) SnapshotBlockPhysics.FULL_CUBE else SnapshotBlockPhysics.AIR)
	override fun physicsAt(x: Int, y: Int, z: Int, table: BlockPhysicsTable) = null
	override fun chunkFlags(chunkX: Int, chunkZ: Int, table: BlockPhysicsTable) = 0
	override fun forEachReadableChunk(action: (Int, Int) -> Unit) {}
	override fun attach(chunkX: Int, chunkZ: Int) = false
	override fun detach(chunkX: Int, chunkZ: Int, sections: Array<LevelChunkSection>?) = longArrayOf()
	override val playerChunkX = 0
	override val playerChunkZ = 0
	override val viewDistance = 8
	override fun isOnClientThread() = true
	fun world() = PathingWorld(SimulationSnapshotBounds(-32, -16, -32, 127, 31, 31), this, HazardRules.AVOID_ALL)
}

class StartupTerrainTest {
	@Test
	fun replayProbeOnlyReadsMaterializedTerrain() {
		val world = FlatSource().world()
		try {
			val pos = net.minecraft.core.BlockPos(0, 0, 0)
			assertNull(world.terrainSnapshot.peekBlock(pos))
			assertEquals(0, world.sectionsDerived)
			assertEquals(SnapshotBlockPhysics.AIR, world.snapshot.readBlock(0, 0, 0))
			assertEquals(SnapshotBlockPhysics.AIR, world.terrainSnapshot.peekBlock(pos))
			assertEquals(1, world.sectionsDerived)
		} finally {
			world.close()
		}
	}

	@Test
	fun firstEmptyTickDoesNotCancelRouteValidation() {
		val source = FlatSource()
		val world = source.world()
		val initial = world.obstacleCells
		world.advance()
		assertSame(initial, world.obstacleCells)
		source.obstacles.update(LongOpenHashSet(longArrayOf(123L)))
		world.advance()
		assertNotSame(initial, world.obstacleCells)
		source.obstacles.update(LongOpenHashSet())
		world.advance()
		assertTrue(world.obstacleCells.isEmpty())
		assertNotSame(initial, world.obstacleCells)
	}

	@Test
	fun transientSnapshotFailureDoesNotHideReadableTerrain() {
		val source = object : FlatSource() {
			var calls = 0
			override fun derive(sectionKey: Long, table: BlockPhysicsTable): ImmutableSnapshotSection? {
				if (++calls == 1) return null
				return super.derive(sectionKey, table)
			}
		}
		val world = source.world()
		assertNotNull(world.snapshot.section(SectionPos.asLong(0, 0, 0)))
		assertTrue(world.snapshot.isKnown(0, 0, 0))
		assertEquals(2, source.calls)
	}
}
