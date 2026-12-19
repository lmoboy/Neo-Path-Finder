package com.nekiplay.neopathfinder.pathing.world.streaming

import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import net.minecraft.world.level.chunk.LevelChunkSection

internal interface TerrainSource {
	val navigation: com.nekiplay.neopathfinder.pathing.world.store.NavigationCache? get() = null

	fun isReadable(chunkX: Int, chunkZ: Int): Boolean

	fun mayLoad(chunkX: Int, chunkZ: Int): Boolean

	fun derive(sectionKey: Long, table: BlockPhysicsTable): ImmutableSnapshotSection?

	fun physicsAt(x: Int, y: Int, z: Int, table: BlockPhysicsTable): SnapshotBlockPhysics?

	fun chunkFlags(chunkX: Int, chunkZ: Int, table: BlockPhysicsTable): Int

	fun readableFlags(table: BlockPhysicsTable): Int {
		var flags = 0
		forEachReadableChunk { chunkX, chunkZ -> flags = flags or chunkFlags(chunkX, chunkZ, table) }
		return flags
	}

	fun onBlockChanged(x: Int, y: Int, z: Int) {}

	fun forEachReadableChunk(action: (chunkX: Int, chunkZ: Int) -> Unit)

	fun attach(chunkX: Int, chunkZ: Int): Boolean

	fun detach(chunkX: Int, chunkZ: Int, sections: Array<LevelChunkSection>?): LongArray

	val playerChunkX: Int

	val playerChunkZ: Int

	val viewDistance: Int

	fun isOnClientThread(): Boolean

	fun trackObstacles(): LongArray = NO_CELLS

	fun admits(chunkX: Int, chunkZ: Int): Boolean = true

	fun admissions(admit: (chunkX: Int, chunkZ: Int) -> Unit) {}

	fun prewarm(stances: List<Stance>, marginX: Int, marginZ: Int) {}

	companion object {
		val NO_CELLS = LongArray(0)
	}
}
