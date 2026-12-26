package com.nekiplay.neopathfinder.pathing.world.store

import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.core.Stance
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.Strategy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LobbySpawnTest {
	@get:Rule val folder = TemporaryFolder()

	@Test
	fun onlyFirstPlayerPlacementAndItsChunkCanSelectTheFolder() {
		val dimension = folder.root.toPath()
		val spawn = LobbySpawn()
		spawn.resolve { error("No placement yet") }
		assertNull(spawn.directory(dimension))
		spawn.positioned(-2, 4)
		spawn.positioned(2, 4)
		val chunks = mutableMapOf(PathingChunk(2, 4) to "neighbor")
		spawn.resolve(chunks::get)
		assertNull(spawn.directory(dimension))
		chunks[PathingChunk(-2, 4)] = "abc"
		spawn.resolve(chunks::get)
		spawn.positioned(9, -1)
		spawn.resolve { error("Already bound") }
		assertEquals(dimension.resolve("spawn-x-2-z4-abc"), spawn.directory(dimension))
	}

	@Test
	fun queuedSpawnChunkCanArriveBeforePosition() {
		val chunks = mapOf(PathingChunk(-1, -3) to "queued")
		val spawn = LobbySpawn()
		spawn.resolve(chunks::get)
		assertNull(spawn.folder)
		spawn.positioned(-1, -3)
		spawn.resolve(chunks::get)
		assertEquals("spawn-x-1-z-3-queued", spawn.folder)
	}

	@Test
	fun blockOrderAndHeightMatterButPaletteOrderAndPowerDoNot() {
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		val strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)
		val a = PalettedContainer(Blocks.AIR.defaultBlockState(), strategy)
		val b = a.copy()
		val lamp = Blocks.REDSTONE_LAMP.defaultBlockState()
		val stone = Blocks.STONE.defaultBlockState()
		a.set(1, 0, 3, stone)
		a.set(1, 1, 3, lamp)
		b.set(1, 1, 3, lamp.setValue(BlockStateProperties.LIT, true))
		b.set(1, 0, 3, stone)
		val first = terrainFingerprint(listOf(a, null))
		assertEquals(first, terrainFingerprint(listOf(b, null)))
		assertNotEquals(first, terrainFingerprint(listOf(null, a)))
		b.set(1, 1, 3, stone)
		b.set(1, 0, 3, lamp)
		assertNotEquals(first, terrainFingerprint(listOf(b, null)))
	}

	@Test
	fun oldChunksAndRoutesStayOutOfNewLobbiesAndRejoiningRestoresTheRightCache() {
		val dimension = folder.root.toPath()
		fun lobby(x: Int, fingerprint: String) = requireNotNull(LobbySpawn().apply {
			positioned(x, 7)
			resolve { fingerprint }
		}.directory(dimension))
		val path = listOf(Stance(0, 3, 0), Stance(0, 3, 1))
		fun save(cache: TerrainDiskCache, x: Int) = cache.use {
			it.store(x, -1, arrayOfNulls(24))
			it.navigation.remember(path)
		}
		save(TerrainDiskCache(dimension, -4, 24, 1), 1)
		val first = lobby(-4, "a")
		TerrainDiskCache(first, -4, 24, 1).use {
			assertFalse(it.hasChunk(1, -1))
			assertNull(it.navigation.find(path.first(), path.last()))
			it.store(2, -1, arrayOfNulls(24))
			it.navigation.remember(path)
		}
		for (other in listOf(lobby(0, "a"), lobby(-4, "b"))) {
			TerrainDiskCache(other, -4, 24, 1).use {
				assertFalse(it.hasChunk(2, -1))
				assertNull(it.navigation.find(path.first(), path.last()))
			}
		}
		TerrainDiskCache(lobby(-4, "a"), -4, 24, 1).use {
			assertNotNull(it.loadChunk(2, -1))
			assertEquals(path, it.navigation.find(path.first(), path.last()))
		}
	}
}
