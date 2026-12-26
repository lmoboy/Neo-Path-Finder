package com.nekiplay.neopathfinder.pathing.world.store

import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.world.SECTION_CELL_COUNT
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.PalettedContainer
import java.nio.ByteBuffer
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Client-thread state for one login or respawn. Chunk packets can precede player placement. */
internal class LobbySpawn {
	var position: PathingChunk? = null
		private set
	var folder: String? = null
		private set

	fun directory(dimension: Path): Path? = folder?.let(dimension::resolve)

	fun positioned(x: Int, z: Int) {
		if (position == null) position = PathingChunk(x, z)
	}

	fun resolve(fingerprint: (PathingChunk) -> String?) {
		if (folder != null) return
		val spawn = position ?: return
		val terrain = fingerprint(spawn) ?: return
		folder = "spawn-x${spawn.x}-z${spawn.z}-$terrain"
	}
}

// Hash block types in cell order, independent of palette order and transient
// state properties such as redstone power. Biomes, light and entities are excluded.
internal fun terrainFingerprint(sections: List<PalettedContainer<BlockState>?>): String {
	val digest = MessageDigest.getInstance("SHA-256")
	val cells = IntArray(SECTION_CELL_COUNT)
	val bytes = ByteBuffer.allocate(SECTION_CELL_COUNT * Int.SIZE_BYTES)
	for ((index, section) in sections.withIndex()) {
		val data = section?.data ?: continue
		val palette = data.palette()
		data.storage().unpack(cells)
		val types = IntArray(palette.size) { -1 }
		var empty = true
		bytes.clear()
		for (id in cells) {
			var type = types[id]
			if (type == -1) {
				val state = palette.valueFor(id)
				type = if (state.isAir) 0 else BuiltInRegistries.BLOCK.getId(state.block) + 1
				types[id] = type
			}
			if (type != 0) empty = false
			bytes.putInt(type)
		}
		if (empty) continue
		digest.update(index.toByte())
		digest.update(bytes.array())
	}
	return HexFormat.of().formatHex(digest.digest(), 0, 12)
}
