package com.nekiplay.neopathfinder.pathing.world.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerrainDiskCacheLayoutTest {
	@Test
	fun serverFoldersSeparateAddressesAndSanitizeInput() {
		val hypixel = TerrainCacheLayout.serverFolder("hypixel.net", "Hypixel")
		val other = TerrainCacheLayout.serverFolder("other.example", "Other")
		assertNotEquals(hypixel, other)
		assertEquals(hypixel, TerrainCacheLayout.serverFolder("hypixel.net", "Ignored display name"))
		assertEquals(hypixel, TerrainCacheLayout.serverFolder("HYPIXEL.NET", null))
		assertNotEquals(hypixel, TerrainCacheLayout.serverFolder("hypixel.net:25565", null))
		assertTrue(hypixel.startsWith("hypixel.net-"))
	}

	@Test
	fun worldFoldersSeparateSeedsFlatAndSeaLevel() {
		val normal = TerrainCacheLayout.worldFolder(known = true, seed = 1234L, flat = false, seaLevel = 63)
		assertNotEquals(normal, TerrainCacheLayout.worldFolder(known = true, seed = 1235L, flat = false, seaLevel = 63))
		assertNotEquals(normal, TerrainCacheLayout.worldFolder(known = true, seed = 1234L, flat = true, seaLevel = 63))
		assertNotEquals(normal, TerrainCacheLayout.worldFolder(known = true, seed = 1234L, flat = false, seaLevel = 62))
		assertEquals("unknown", TerrainCacheLayout.worldFolder(known = false, seed = 1234L, flat = false, seaLevel = 63))
	}

	@Test
	fun dimensionFoldersSeparateDimensionsAndHeights() {
		val overworld = TerrainCacheLayout.dimensionFolder("minecraft", "overworld", -64, 384)
		assertNotEquals(overworld, TerrainCacheLayout.dimensionFolder("minecraft", "the_nether", -64, 256))
		assertNotEquals(overworld, TerrainCacheLayout.dimensionFolder("minecraft", "overworld", 0, 256))
		assertTrue(overworld.contains("minecraft_overworld_y-64_h384"))
	}

	@Test
	fun singleplayerFoldersIncludeSaveNameAndSeed() {
		assertNotEquals(
			TerrainCacheLayout.singleplayerFolder("New World (1)", 10L),
			TerrainCacheLayout.singleplayerFolder("New World (1)", 11L),
		)
		assertTrue(TerrainCacheLayout.singleplayerFolder("New World (1)", 10L).startsWith("new_world__1-a"))
	}
}
