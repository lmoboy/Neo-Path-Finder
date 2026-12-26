package com.nekiplay.neopathfinder.pathing.world.streaming

import com.nekiplay.neopathfinder.pathing.api.PathingService
import com.nekiplay.neopathfinder.pathing.world.store.ChunkRecorder
import com.nekiplay.neopathfinder.pathing.world.store.LobbySpawn
import com.nekiplay.neopathfinder.pathing.world.store.TerrainCacheLayout
import com.nekiplay.neopathfinder.pathing.world.store.TerrainDiskCache
import com.nekiplay.neopathfinder.pathing.world.store.TerrainStores
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo

/** Scope all multiplayer terrain to one server placement, including same-dimension respawns. */
object WorldSpawnInfo {
	private var level: ClientLevel? = null
	private var worldFolder: String? = null
	internal var spawn: LobbySpawn? = null
		private set

	@JvmStatic
	fun reset() {
		level = null
		worldFolder = null
		spawn = null
	}

	@JvmStatic
	fun record(info: CommonPlayerSpawnInfo) {
		ChunkRecorder.finishWorld()
		if (spawn != null) {
			PathingService.clear()
			TerrainStores.close()
			TerrainDiskCache.closeAll()
		}
		reset()
		val client = Minecraft.getInstance()
		if (client.singleplayerServer != null) return
		level = client.level
		worldFolder = TerrainCacheLayout.worldFolder(true, info.seed(), info.isFlat(), info.seaLevel())
		spawn = LobbySpawn()
	}

	@JvmStatic
	fun positioned() {
		val pending = spawn ?: return
		if (pending.position != null) return
		val player = Minecraft.getInstance().player ?: return
		if (player.level() !== level) return
		val pos = player.chunkPosition()
		pending.positioned(pos.x, pos.z)
		ChunkRecorder.tryOpen()
	}

	internal fun worldFolder(world: ClientLevel): String? = worldFolder.takeIf { level === world }
}
