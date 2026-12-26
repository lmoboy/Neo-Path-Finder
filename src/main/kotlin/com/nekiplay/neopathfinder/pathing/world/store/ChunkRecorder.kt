package com.nekiplay.neopathfinder.pathing.world.store

import com.lambda.Lambda.LOG
import com.lambda.util.CommunicationUtils
import com.lambda.util.FolderRegistry
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.world.streaming.WorldSpawnInfo
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus

/** Client thread only. Keep live chunks here until copied, never on the file writer. */
object ChunkRecorder {
	private var level: ClientLevel? = null
	private var cache: TerrainDiskCache? = null
	private val notice by lazy { LegacyCacheNotice(FolderRegistry.cache.resolve("terrain-cache")) }
	private var checkLegacy = false
	private val dirty = LinkedHashMap<Long, LevelChunk>()
	// A server can unload chunks before sending the first position. Bound those
	// references if it never sends a matching spawn chunk.
	private val earlyUnloads = LinkedHashSet<Long>()
	private const val MAX_EARLY_UNLOADS = 64

	@JvmStatic
	fun loaded(world: ClientLevel, chunk: LevelChunk) {
		if (world !== Minecraft.getInstance().level) return
		if (world !== level) {
			finishWorld()
			level = world
		}
		val key = PathingChunk.key(chunk.pos.x, chunk.pos.z)
		earlyUnloads.remove(key)
		dirty[key] = chunk
		if (cache == null) tryOpen()
	}

	internal fun tryOpen() {
		val world = level ?: return
		val lobby = WorldSpawnInfo.spawn
		if (lobby != null && lobby.folder == null) {
			lobby.resolve { pos ->
				val chunk = dirty[PathingChunk.key(pos.x, pos.z)] ?: return@resolve null
				terrainFingerprint(chunk.sections.map { if (it.hasOnlyAir()) null else it.states })
			}
			if (lobby.folder == null) return
			LOG.info("Selected terrain cache for {}", lobby.folder)
		}
		cache = TerrainDiskCache.forWorld(world)
		if (cache != null) {
			earlyUnloads.clear()
			checkLegacy = lobby != null
		}
	}

	@JvmStatic
	fun changed(world: ClientLevel, pos: BlockPos) {
		if (level != null && world !== level) return
		val x = pos.x shr 4
		val z = pos.z shr 4
		val key = PathingChunk.key(x, z)
		if (key in dirty) return
		val chunk = world.chunkSource.getChunk(x, z, ChunkStatus.FULL, false) ?: return
		loaded(world, chunk)
	}

	@JvmStatic
	fun unloaded(world: ClientLevel, chunk: LevelChunk) {
		if (world !== level) return
		val key = PathingChunk.key(chunk.pos.x, chunk.pos.z)
		if (dirty[key] !== chunk) return
		if (cache == null) {
			earlyUnloads.add(key)
			if (earlyUnloads.size > MAX_EARLY_UNLOADS) dirty.remove(earlyUnloads.removeFirst())
			return
		}
		dirty.remove(key)
		capture(chunk)
	}

	@JvmStatic
	fun tick() {
		if (cache == null && dirty.isNotEmpty()) tryOpen()
		if (checkLegacy && Minecraft.getInstance().player?.level() === level) {
			cache?.let { notice.check(it.directory.parent, CommunicationUtils::chat) }
			checkLegacy = false
		}
		if (dirty.isEmpty()) return
		val deadline = System.nanoTime() + 2_000_000L
		val iterator = dirty.values.iterator()
		while (iterator.hasNext() && cache?.canStore == true) {
			capture(iterator.next())
			iterator.remove()
			if (System.nanoTime() >= deadline) break
		}
	}

	@JvmStatic
	fun finishWorld() {
		dirty.values.forEach(::capture)
		dirty.clear()
		earlyUnloads.clear()
		level = null
		cache = null
		checkLegacy = false
	}

	private fun capture(chunk: LevelChunk) {
		val target = cache ?: return
		val pos = chunk.pos
		try {
			val sections = chunk.sections
			val states = Array(sections.size) { i ->
				val section = sections[i]
				if (section.hasOnlyAir()) null else section.states.copy()
			}
			// Tick processing yields under backpressure. Unloads and disconnects
			// must hand off their last snapshot before the level is released.
			target.store(pos.x, pos.z, states, waitForSlot = true)
		} catch (error: RuntimeException) {
			target.invalidate(pos.x, pos.z)
			LOG.warn("Could not copy terrain at $pos", error)
		}
	}
}
