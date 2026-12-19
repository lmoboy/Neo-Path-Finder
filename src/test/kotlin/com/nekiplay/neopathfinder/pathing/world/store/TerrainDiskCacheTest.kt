package com.nekiplay.neopathfinder.pathing.world.store

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TerrainDiskCacheTest {
	@get:Rule val folder = TemporaryFolder()

	@Test
	fun recentSnapshotsAreSharedReplacedAndEvicted() {
		open().use { cache ->
			cache.store(0, 0, arrayOfNulls(24))
			cache.flush()
			val first = requireNotNull(cache.loadChunk(0, 0))
			assertSame(first, cache.loadChunk(0, 0))
			cache.store(0, 0, arrayOfNulls(24))
			cache.flush()
			val second = requireNotNull(cache.loadChunk(0, 0))
			assertNotSame(first, second)
			for (x in 1..256) cache.store(x, 0, arrayOfNulls(24))
			cache.flush()
			assertNotSame(second, requireNotNull(cache.loadChunk(0, 0)))
			cache.invalidate(256, 0)
			assertNull(cache.loadChunk(256, 0))
		}
	}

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

	@Test
	fun prunesOldRegionsDuringWrites() {
		TerrainDiskCache(folder.root.toPath(), -4, 24, 1, maxBytes = 20000).use {
			it.store(0, 0, arrayOfNulls(24))
			it.store(32, 0, arrayOfNulls(24))
			it.flush()
			assertFalse(it.hasChunk(0, 0))
			assertNotNull(it.loadChunk(32, 0))
		}
		assertEquals(1, folder.root.resolve("chunks").listFiles()!!.size)
	}

	@Test
	fun reusesSpaceAfterInvalidation() {
		open().use {
			it.store(0, 0, arrayOfNulls(24))
			it.flush()
			val region = folder.root.resolve("chunks/r.0.0.bin")
			val size = region.length()
			it.invalidate(0, 0)
			it.store(1, 0, arrayOfNulls(24))
			it.flush()
			assertEquals(size, region.length())
			assertNotNull(it.loadChunk(1, 0))
		}
	}
}
