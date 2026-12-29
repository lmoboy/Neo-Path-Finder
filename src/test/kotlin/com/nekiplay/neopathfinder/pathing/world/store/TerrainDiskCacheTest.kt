package com.nekiplay.neopathfinder.pathing.world.store

import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.Strategy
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

	@Test
	fun concurrentReadsAfterReopenShareOneSnapshotUntilReplacement() {
		open().use { it.store(-2, 4, arrayOfNulls(24)) }
		open().use { cache ->
			val readers = List(12) {
				java.util.concurrent.CompletableFuture.supplyAsync { cache.loadChunk(-2, 4) }
			}
			val first = requireNotNull(readers.first().get())
			for (reader in readers) assertSame(first, reader.get())
			cache.store(-2, 4, arrayOfNulls(24))
			cache.flush()
			assertNotSame(first, requireNotNull(cache.loadChunk(-2, 4)))
			cache.invalidate(-2, 4)
			assertNull(cache.loadChunk(-2, 4))
		}
	}

	@Test
	fun binarySnapshotPreservesGroundWaterAndAirAfterReopen() {
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		val section = PalettedContainer(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY))
		section.set(1, 0, 3, Blocks.STONE.defaultBlockState())
		section.set(1, 1, 3, Blocks.WATER.defaultBlockState())
		open().use { cache ->
			cache.store(-2, 4, Array(24) { if (it == 1) section.copy() else null }, waitForSlot = true)
			section.set(1, 1, 3, Blocks.AIR.defaultBlockState())
		}
		open().use { cache ->
			val saved = requireNotNull(cache.loadChunk(-2, 4)?.states?.get(1))
			assertSame(Blocks.STONE, saved.get(1, 0, 3).block)
			assertSame(Blocks.WATER, saved.get(1, 1, 3).block)
			assertTrue(saved.get(1, 2, 3).isAir)
		}
	}

	@Test
	fun rememberedCrossingsJoinAfterReopenAndExpireOnNeighborChanges() {
		val path = (12..22).map { Stance(it, 0, 0) }
		open().use {
			it.navigation.remember(path.take(5))
			it.navigation.remember(path.drop(4))
		}
		open().use {
			assertEquals(path, it.navigation.find(path.first(), path.last()))
			it.navigation.invalidate(setOf(PathingChunk(2, 0)))
			assertNull(it.navigation.find(path.first(), path.last()))
		}
		open().use { assertNull(it.navigation.find(path.first(), path.last())) }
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
