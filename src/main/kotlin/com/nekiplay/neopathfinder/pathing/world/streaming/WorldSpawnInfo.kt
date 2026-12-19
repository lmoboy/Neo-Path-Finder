package com.nekiplay.neopathfinder.pathing.world.streaming

import com.nekiplay.neopathfinder.pathing.world.store.ChunkRecorder
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo

/**
 * Captures the spawn information from the last login or respawn packet.
 *
 * Servers such as proxy networks reuse the same connection for multiple
 * worlds. Keeping the seed, flat flag, and sea level lets the terrain cache
 * separate those worlds when the server reports different values.
 */
object WorldSpawnInfo {
	@Volatile
	var known: Boolean = false
		private set

	@Volatile
	var seed: Long = 0L
		private set

	@Volatile
	var seaLevel: Int = 0
		private set

	@Volatile
	var flat: Boolean = false
		private set

	@JvmStatic
	fun reset() {
		known = false
		seed = 0L
		seaLevel = 0
		flat = false
	}

	@JvmStatic
	fun record(info: CommonPlayerSpawnInfo) {
		ChunkRecorder.finishWorld()
		seed = info.seed()
		seaLevel = info.seaLevel()
		flat = info.isFlat()
		known = true
	}
}
