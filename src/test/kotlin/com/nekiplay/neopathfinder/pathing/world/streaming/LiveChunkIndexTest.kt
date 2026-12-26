package com.nekiplay.neopathfinder.pathing.world.streaming

import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import net.minecraft.world.level.chunk.LevelChunkSection
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class LiveChunkIndexTest {
	@Test
	fun teleportLeavesStoredNeighborsOutsideTheReadableView() {
		val sections = emptyArray<LevelChunkSection>()
		var centerZ = -8
		val index = LiveChunkIndex { x, z ->
			sections.takeIf { abs(x + 5) <= 11 && abs(z - centerZ) <= 11 }
		}
		// Saved step 433 is in (-9,3). Its 3x3 snapshot also needs row 4.
		for (x in -10..-8) for (z in 2..4) index.discover(x, z)
		assertEquals(6, index.admitted.size)
		assertSame(sections, index.sections(-9, 3))
		assertFalse(PathingChunk.key(-9, 4) in index.admitted)
		assertFalse(index.discover(-7, 6)) // goal chunk
		centerZ = -9
		assertNull(index.sections(-9, 3))
		assertFalse(PathingChunk.key(-9, 3) in index.admitted)
		centerZ = 6
		assertTrue(index.discover(-9, 3))
		assertSame(sections, index.sections(-9, 3))
	}
}
