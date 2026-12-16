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

	@Test
	fun invalidationSurvivesPendingWritesAndSaturation() {
		open().use {
			it.store(0, 0, arrayOfNulls(24))
			it.invalidate(0, 0)
			it.flush()
			assertFalse(it.hasChunk(0, 0))
			it.store(1, 0, arrayOfNulls(24))
		}
		TerrainDiskCache(folder.root.toPath(), -4, 24, 1, java.util.concurrent.Semaphore(0)).use {
			it.store(1, 0, arrayOfNulls(24))
		}
		open().use {
			assertFalse(it.hasChunk(0, 0))
			assertFalse(it.hasChunk(1, 0))
		}
	}

	@Test
	fun closeDrainsWritesAndRejectsLateUpdates() {
		val cache = open()
		cache.store(0, 0, arrayOfNulls(24))
		cache.close()
		cache.invalidate(0, 0)
		cache.store(1, 0, arrayOfNulls(24))
		cache.close()
		assertNull(cache.loadChunk(0, 0))
		open().use {
			assertNotNull(it.loadChunk(0, 0))
			assertFalse(it.hasChunk(1, 0))
		}
	}
}
