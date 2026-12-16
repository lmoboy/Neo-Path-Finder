package com.nekiplay.neopathfinder.pathing.world.store

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TerrainDiskCacheTest {
	@get:Rule val folder = TemporaryFolder()

	private fun open() = TerrainDiskCache(folder.root.toPath(), -4, 24, 1)

	@Test
	fun reopenPreservesOtherChunksWhenUpdatingRegion() {
		open().use { it.store(-1, 32, arrayOfNulls(24)) }
		open().use {
			assertTrue(it.hasChunk(-1, 32))
			assertEquals(24, it.loadChunk(-1, 32)?.states?.size)
			it.store(-2, 33, arrayOfNulls(24))
		}
		open().use {
			assertNotNull(it.loadChunk(-1, 32))
			assertNotNull(it.loadChunk(-2, 33))
		}
	}
}
