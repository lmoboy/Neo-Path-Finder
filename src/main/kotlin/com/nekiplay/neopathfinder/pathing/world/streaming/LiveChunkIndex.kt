package com.nekiplay.neopathfinder.pathing.world.streaming

import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import net.minecraft.world.level.chunk.LevelChunkSection
import java.util.concurrent.ConcurrentHashMap

/** Only the client thread looks up live sections. Workers consult the admitted keys. */
internal class LiveChunkIndex(private val lookup: (Int, Int) -> Array<LevelChunkSection>?) {
	val admitted: MutableSet<Long> = ConcurrentHashMap.newKeySet()

	fun discover(x: Int, z: Int): Boolean {
		// Moving the view center leaves old chunks in the storage array. Only
		// chunks still returned by getChunk can take precedence over disk.
		if (lookup(x, z) == null) return false
		admitted.add(PathingChunk.key(x, z))
		return true
	}

	fun sections(x: Int, z: Int): Array<LevelChunkSection>? {
		val key = PathingChunk.key(x, z)
		if (key !in admitted) return null
		val sections = lookup(x, z)
		// A second teleport can move the view between admission and copying.
		// Let the next snapshot pass read from disk until the next live load.
		if (sections == null) admitted.remove(key)
		return sections
	}
}
