package com.nekiplay.neopathfinder.pathing.world.streaming

import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.physics.Vanilla
import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.snapshot.SectionDerivation
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.material.FluidState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.status.ChunkStatus
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal class MinecraftTerrainSource(
	private val world: ClientLevel,
	private val player: LocalPlayer,
	private val avoidMobs: Boolean = false,
	private val detachedCapacity: Int = DETACHED_CHUNKS,
	private val searchDistance: Int = Int.MAX_VALUE,
) : TerrainSource {
	private val chunkManager = world.chunkSource
	private val bottomSection = world.minSectionY
	private val sectionCount = world.sectionsCount
	private val worldHeight = world.height
	private val worldMinY = world.minY
	private val liveView = LiveBlockView()
	private val obstacles = EntityObstacles()
	private val occupied = LongOpenHashSet()

	@Volatile
	private var detached = Long2ObjectOpenHashMap<Array<LevelChunkSection>>()
	private val detachOrder = LongLinkedOpenHashSet()
	private val admitted: MutableSet<Long> = ConcurrentHashMap.newKeySet()
	private var admittedX = Int.MIN_VALUE
	private var admittedZ = Int.MIN_VALUE
	private var admittedRadius = Int.MIN_VALUE
	private var admissionAge = 0

	@Volatile
	private var playerChunkXCache = player.chunkPosition().x

	@Volatile
	private var playerChunkZCache = player.chunkPosition().z

	@Volatile
	private var viewDistanceCache = Minecraft.getInstance().options.effectiveRenderDistance

	/** Immutable copied chunk sections used by planner threads instead of reading live chunks. */
	@Volatile
	private var snapshots: Map<Long, ChunkSnapshot> = emptyMap()

	init {
		// Anything already streamed in is readable, whether it sits inside [searchDistance] or not.
		forEachLiveChunk { chunkX, chunkZ -> admitted.add(PathingChunk.key(chunkX, chunkZ)) }
	}

	/** Must only be called on the client thread. */
	private fun liveSections(chunkX: Int, chunkZ: Int): Array<LevelChunkSection>? {
		check(isOnClientThread()) { "Live chunk sections may only be read on the client thread" }
		val key = PathingChunk.key(chunkX, chunkZ)
		if (key in admitted) chunkManager.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false)?.sections?.let { return it }
		return detached[key]
	}

	override fun isReadable(chunkX: Int, chunkZ: Int): Boolean {
		val key = PathingChunk.key(chunkX, chunkZ)
		return key in admitted || detached.containsKey(key)
	}

	/**
	 * Chunks the planner may *wait* for. Waiting is what costs seconds, so it stays bounded by
	 * [searchDistance]; terrain that is already loaded is admitted across the whole view distance
	 * by [admissions], because reading it costs nothing extra.
	 */
	override fun mayLoad(chunkX: Int, chunkZ: Int): Boolean {
		val radius = minOf(searchDistance, viewDistanceCache)
		val dx = maxOf(0, abs(chunkX - playerChunkXCache) - Vanilla.CHUNK_FILTER_EDGE_MARGIN).toLong()
		val dz = maxOf(0, abs(chunkZ - playerChunkZCache) - Vanilla.CHUNK_FILTER_EDGE_MARGIN).toLong()
		return dx * dx + dz * dz < radius.toLong() * radius
	}

	override fun admits(chunkX: Int, chunkZ: Int): Boolean = PathingChunk.key(chunkX, chunkZ) in admitted || mayLoad(chunkX, chunkZ)

	/**
	 * Admits chunks that are already loaded. Two details matter here: the horizon is the view
	 * distance, not [searchDistance], and the scan repeats on a timer. Chunks finish streaming in
	 * while the player stands still, and a goal that only becomes readable after a moment of waiting
	 * must be admitted without waiting for the player to cross a chunk border — otherwise a held
	 * plan never sees the terrain it is waiting for and only a fresh `/path` (which rebuilds this
	 * source) can find it.
	 */
	override fun admissions(admit: (chunkX: Int, chunkZ: Int) -> Unit) {
		val radius = Minecraft.getInstance().options.effectiveRenderDistance
		viewDistanceCache = radius
		val centerX = player.chunkPosition().x
		val centerZ = player.chunkPosition().z
		playerChunkXCache = centerX
		playerChunkZCache = centerZ
		val moved = centerX != admittedX || centerZ != admittedZ || radius != admittedRadius
		admissionAge++
		if (!moved && admissionAge < ADMISSION_RESCAN_TICKS) return
		admissionAge = 0
		admittedX = centerX
		admittedZ = centerZ
		admittedRadius = radius
		val reach = radius + Vanilla.CHUNK_FILTER_EDGE_MARGIN
		for (chunkX in centerX - reach..centerX + reach) for (chunkZ in centerZ - reach..centerZ + reach) {
			if (PathingChunk.key(chunkX, chunkZ) in admitted) continue
			if (chunkManager.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false) != null) admit(chunkX, chunkZ)
		}
	}

	override fun derive(sectionKey: Long, table: BlockPhysicsTable): ImmutableSnapshotSection? {
		val chunkX = SectionPos.x(sectionKey)
		val chunkZ = SectionPos.z(sectionKey)
		if (!isReadable(chunkX, chunkZ)) return null
		val wanted = ArrayList<Long>(9)
		for (dx in -1..1) for (dz in -1..1) {
			val x = chunkX + dx
			val z = chunkZ + dz
			if (isReadable(x, z)) wanted += PathingChunk.key(x, z)
		}
		val copied = ensureSnapshots(wanted) ?: return null
		val own = copied[PathingChunk.key(chunkX, chunkZ)] ?: return null
		val sectionY = SectionPos.y(sectionKey)
		val container = own.container(sectionY) ?: return VOID
		return SectionDerivation.derive(container, table, chunkX shl 4, sectionY shl 4, chunkZ shl 4, SnapshotWorld(copied))
	}

	override fun physicsAt(x: Int, y: Int, z: Int, table: BlockPhysicsTable): SnapshotBlockPhysics? {
		if (!isOnClientThread()) return null
		if (!isReadable(x shr 4, z shr 4)) return null
		val pos = BlockPos(x, y, z)
		return table.physics(liveView.getBlockState(pos), liveView, pos)
	}

	override fun chunkFlags(chunkX: Int, chunkZ: Int, table: BlockPhysicsTable): Int {
		if (isOnClientThread()) return liveChunkFlags(chunkX, chunkZ, table)
		if (!isReadable(chunkX, chunkZ)) return 0
		val key = PathingChunk.key(chunkX, chunkZ)
		val copied = ensureSnapshots(listOf(key)) ?: return 0
		return copied[key]?.paletteFlags(table) ?: 0
	}

	override fun readableFlags(table: BlockPhysicsTable): Int {
		if (isOnClientThread()) return readableFlagsOnClient(table)
		val minecraft = Minecraft.getInstance()
		val future = CompletableFuture<Int>()
		try {
			minecraft.execute {
				try {
					future.complete(readableFlagsOnClient(table))
				} catch (_: Throwable) {
					future.complete(0)
				}
			}
		} catch (_: Throwable) {
			return 0
		}
		return try {
			future.get(SNAPSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
		} catch (_: Exception) {
			0
		}
	}

	private fun liveChunkFlags(chunkX: Int, chunkZ: Int, table: BlockPhysicsTable): Int {
		val sections = liveSections(chunkX, chunkZ) ?: return 0
		var flags = 0
		try {
			for (section in sections) {
				val palette = section.states.data.palette()
				if (palette.size > PALETTE_SCAN_LIMIT) return BlockPhysicsTable.ALL
				for (id in 0 until palette.size) flags = flags or table.entry(palette.valueFor(id)).flags
			}
		} catch (_: RuntimeException) {
			return BlockPhysicsTable.ALL
		}
		return flags
	}

	private fun readableFlagsOnClient(table: BlockPhysicsTable): Int {
		check(isOnClientThread()) { "Chunk flags may only be read on the client thread" }
		var flags = 0
		for (key in admitted) {
			flags = flags or liveChunkFlags(key.toInt(), (key ushr 32).toInt(), table)
			if (flags == BlockPhysicsTable.ALL) return flags
		}
		val detachedNow = detached
		val keys = detachedNow.keys.iterator()
		while (keys.hasNext()) {
			val key = keys.nextLong()
			flags = flags or liveChunkFlags(key.toInt(), (key ushr 32).toInt(), table)
			if (flags == BlockPhysicsTable.ALL) return flags
		}
		return flags
	}

	override fun onBlockChanged(x: Int, y: Int, z: Int) {
		if (!isOnClientThread()) return
		invalidateSnapshots(x shr 4, z shr 4, 1)
	}

	override fun forEachReadableChunk(action: (chunkX: Int, chunkZ: Int) -> Unit) {
		for (key in admitted) action(key.toInt(), (key ushr 32).toInt())
		val detachedNow = detached
		val keys = detachedNow.keys.iterator()
		while (keys.hasNext()) {
			val key = keys.nextLong()
			action(key.toInt(), (key ushr 32).toInt())
		}
	}

	private fun forEachLiveChunk(action: (chunkX: Int, chunkZ: Int) -> Unit) {
		check(isOnClientThread()) { "Live chunk storage may only be read on the client thread" }
		val live = chunkManager.storage.chunks
		for (index in 0 until live.length()) live.get(index)?.pos?.let { action(it.x, it.z) }
	}

	override fun attach(chunkX: Int, chunkZ: Int): Boolean {
		val key = PathingChunk.key(chunkX, chunkZ)
		if (!admitted.add(key)) return true
		invalidateSnapshots(chunkX, chunkZ, 0)
		if (!detachOrder.remove(key)) return false
		detached = detached.clone().apply { remove(key) }
		return true
	}

	override fun detach(chunkX: Int, chunkZ: Int, sections: Array<LevelChunkSection>?): LongArray {
		val key = PathingChunk.key(chunkX, chunkZ)
		if (!admitted.remove(key)) return LongArray(0)
		invalidateSnapshots(chunkX, chunkZ, 0)
		if (sections == null) return longArrayOf(key)
		val next = detached.clone()
		next.put(key, sections)
		detachOrder.addAndMoveToLast(key)
		val evicted = LongArrayList()
		while (detachOrder.size > detachedCapacity) {
			val oldest = detachOrder.removeFirstLong()
			next.remove(oldest)
			evicted.add(oldest)
		}
		detached = next
		return evicted.toLongArray()
	}

	override val playerChunkX: Int get() = playerChunkXCache

	override val playerChunkZ: Int get() = playerChunkZCache

	override val viewDistance: Int get() = viewDistanceCache

	override fun isOnClientThread(): Boolean = Minecraft.getInstance().isSameThread

	override fun trackObstacles(): LongArray {
		if (!avoidMobs) return obstacles.cells
		occupied.clear()
		val clearance = player.boundingBox.inflate(PLAYER_CLEARANCE)
		for (entity in world.getEntities(player, player.boundingBox.inflate(TRACKING_RADIUS), ::pushes)) {
			val box = entity.boundingBox
			for (x in Mth.floor(box.minX) until Mth.ceil(box.maxX)) {
				for (y in Mth.floor(box.minY) until Mth.ceil(box.maxY)) {
					for (z in Mth.floor(box.minZ) until Mth.ceil(box.maxZ)) {
						if (clearance.intersects(x.toDouble(), y.toDouble(), z.toDouble(), x + 1.0, y + 1.0, z + 1.0)) continue
						occupied.add(BlockPos.asLong(x, y, z))
					}
				}
			}
		}
		obstacles.update(occupied)
		return obstacles.cells
	}

	private fun pushes(entity: Entity): Boolean =
		entity.isAlive && entity.isPushable && !entity.isInWater() && !entity.isSpectator && supported(entity) &&
				!entity.isPassengerOfSameVehicle(player)

	private fun supported(entity: Entity): Boolean {
		val below = BlockPos.containing(entity.x, entity.y - SUPPORT_PROBE, entity.z)
		return !world.getBlockState(below).getCollisionShape(world, below).isEmpty
	}

	private inner class ChunkSnapshot(val states: Array<PalettedContainer<BlockState>?>) {
		fun container(sectionY: Int): PalettedContainer<BlockState>? {
			val index = sectionY - bottomSection
			return if (index in states.indices) states[index] else null
		}

		fun stateAt(x: Int, y: Int, z: Int): BlockState? {
			val index = (y shr 4) - bottomSection
			if (index !in states.indices) return null
			val container = states[index] ?: return Blocks.AIR.defaultBlockState()
			return container.get(x and 15, y and 15, z and 15)
		}

		fun paletteFlags(table: BlockPhysicsTable): Int {
			var flags = 0
			for (container in states) {
				if (container == null) continue
				val palette = container.data.palette()
				if (palette.size > PALETTE_SCAN_LIMIT) return BlockPhysicsTable.ALL
				for (id in 0 until palette.size) flags = flags or table.entry(palette.valueFor(id)).flags
			}
			return flags
		}
	}

	private inner class SnapshotWorld(private val chunks: Map<Long, ChunkSnapshot>) : BlockGetter {
		override fun getBlockState(pos: BlockPos): BlockState {
			val snapshot = chunks[PathingChunk.key(pos.x shr 4, pos.z shr 4)] ?: return Blocks.AIR.defaultBlockState()
			return snapshot.stateAt(pos.x, pos.y, pos.z) ?: Blocks.VOID_AIR.defaultBlockState()
		}

		override fun getFluidState(pos: BlockPos): FluidState = getBlockState(pos).fluidState

		override fun getBlockEntity(pos: BlockPos): BlockEntity? = null

		override fun getHeight(): Int = worldHeight

		override fun getMinY(): Int = worldMinY
	}

	private fun buildSnapshot(chunkX: Int, chunkZ: Int): ChunkSnapshot? {
		check(isOnClientThread()) { "Chunk snapshots may only be copied on the client thread" }
		val sections = liveSections(chunkX, chunkZ) ?: return null
		return try {
			val states = arrayOfNulls<PalettedContainer<BlockState>>(sectionCount)
			for (index in 0 until minOf(sectionCount, sections.size)) {
				states[index] = sections[index].states.copy()
			}
			ChunkSnapshot(states)
		} catch (_: RuntimeException) {
			null
		}
	}

	private fun ensureSnapshots(keys: List<Long>): Map<Long, ChunkSnapshot>? {
		repeat(SNAPSHOT_ATTEMPTS) {
			val cache = snapshots
			val missing = ArrayList<Long>()
			for (key in keys) if (cache[key] == null) missing += key
			if (missing.isEmpty()) {
				val result = HashMap<Long, ChunkSnapshot>(keys.size)
				for (key in keys) result[key] = cache[key] ?: return null
				return result
			}
			if (isOnClientThread()) {
				buildIntoCache(missing)
			} else {
				val minecraft = Minecraft.getInstance()
				val future = CompletableFuture<Boolean>()
				try {
					minecraft.execute {
						try {
							future.complete(buildIntoCache(missing))
						} catch (_: Throwable) {
							future.complete(false)
						}
					}
				} catch (_: Throwable) {
					return null
				}
				val completed = try {
					future.get(SNAPSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
				} catch (_: Exception) {
					false
				}
				if (!completed) return null
			}
		}
		return null
	}

	private fun buildIntoCache(keys: Collection<Long>): Boolean {
		check(isOnClientThread()) { "Chunk snapshots may only be copied on the client thread" }
		val cache = snapshots
		val next = LinkedHashMap<Long, ChunkSnapshot>(cache)
		var changed = false
		for (key in keys) {
			if (next.containsKey(key)) continue
			val snapshot = buildSnapshot(key.toInt(), (key ushr 32).toInt())
			if (snapshot != null) {
				next[key] = snapshot
				changed = true
			}
		}
		if (changed) {
			while (next.size > MAX_SNAPSHOTS) {
				val eldest = next.keys.iterator().next()
				next.remove(eldest)
			}
			snapshots = next
		}
		return true
	}

	private fun invalidateSnapshots(chunkX: Int, chunkZ: Int, radius: Int) {
		check(isOnClientThread()) { "Chunk snapshots may only be invalidated on the client thread" }
		val cache = snapshots
		if (cache.isEmpty()) return
		var next: LinkedHashMap<Long, ChunkSnapshot>? = null
		for (dx in -radius..radius) for (dz in -radius..radius) {
			val key = PathingChunk.key(chunkX + dx, chunkZ + dz)
			if (key !in cache) continue
			if (next == null) next = LinkedHashMap(cache)
			next.remove(key)
		}
		next?.let { snapshots = it }
	}

	private inner class LiveBlockView : BlockGetter {
		override fun getBlockState(pos: BlockPos): BlockState {
			val sections = liveSections(pos.x shr 4, pos.z shr 4) ?: return Blocks.AIR.defaultBlockState()
			val section = sections.getOrNull((pos.y shr 4) - bottomSection) ?: return Blocks.VOID_AIR.defaultBlockState()
			return section.getBlockState(pos.x and 15, pos.y and 15, pos.z and 15)
		}

		override fun getFluidState(pos: BlockPos): FluidState = getBlockState(pos).fluidState

		override fun getBlockEntity(pos: BlockPos): BlockEntity? = try {
			chunkManager.getChunk(pos.x shr 4, pos.z shr 4, ChunkStatus.FULL, false)?.blockEntities?.get(pos)
		} catch (_: RuntimeException) {
			null
		}

		override fun getHeight(): Int = worldHeight

		override fun getMinY(): Int = worldMinY
	}

	companion object {
		const val DETACHED_CHUNKS = 1024
		private const val PALETTE_SCAN_LIMIT = 256
		private const val ADMISSION_RESCAN_TICKS = 10
		private const val TRACKING_RADIUS = 24.0
		private const val PLAYER_CLEARANCE = 0.3
		private const val SUPPORT_PROBE = 0.2
		private const val MAX_SNAPSHOTS = 256
		private const val SNAPSHOT_ATTEMPTS = 3
		private const val SNAPSHOT_TIMEOUT_MS = 2_000L
		private val VOID = ImmutableSnapshotSection.uniform(SnapshotBlockPhysics.AIR)
	}
}
