package com.nekiplay.neopathfinder.pathing.world.store

import com.lambda.util.FolderRegistry
import com.nekiplay.neopathfinder.pathing.coarse.NavigationWorkers
import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.SECTION_CELL_COUNT
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import com.nekiplay.neopathfinder.pathing.world.snapshot.HazardRules
import com.nekiplay.neopathfinder.pathing.world.streaming.WorldSpawnInfo
import io.netty.buffer.Unpooled
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import com.lambda.Lambda.LOG
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.Strategy
import net.minecraft.world.level.storage.LevelResource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Persistent chunk-section cache stored per server, world and dimension.
 *
 * Chunks are written by a background thread from immutable copies of live
 * chunk sections. Planner threads can read cached chunks without touching the
 * client thread or live world storage.
 */
internal class TerrainDiskCache(
	val directory: Path,
	private val minSectionY: Int,
	private val sectionCount: Int,
	private val dataVersion: Int = DATA_VERSION,
	private val slots: Semaphore = WRITE_SLOTS,
	private val maxBytes: Long = MAX_SCOPE_BYTES,
) : AutoCloseable {
	data class DiskChunk(val states: Array<PalettedContainer<BlockState>?>, val flags: Int) {
		// Prepared data belongs to this exact immutable snapshot, never to a coordinate.
		@Volatile private var prepared: Array<ImmutableSnapshotSection?>? = null

		fun section(index: Int, table: BlockPhysicsTable): ImmutableSnapshotSection? =
			if (table === FLAG_TABLE) prepared?.getOrNull(index) else null

		fun prepare(obsolete: () -> Boolean) {
			val result = arrayOfNulls<ImmutableSnapshotSection>(states.size)
			var remaining = 4
			for (i in states.indices.reversed()) {
				if (obsolete()) return
				val data = states[i]?.data ?: continue
				val palette = data.palette()
				if (palette.size !in 2..256) continue
				// Water, doors and position-dependent shapes need a fresh neighbourhood.
				val physics = (0 until palette.size).mapNotNull { FLAG_TABLE.entry(palette.valueFor(it)).physics }
				if (physics.size != palette.size) continue
				val ids = IntArray(SECTION_CELL_COUNT)
				data.storage().unpack(ids)
				result[i] = ImmutableSnapshotSection.indexed(physics.toTypedArray(), ids)
				if (--remaining == 0) break
			}
			if (remaining < 4 && !obsolete()) prepared = result
		}
	}

	val navigation = NavigationCache(directory.resolve("navigation.bin"))

	private val chunksDirectory: Path = directory.resolve("chunks")
	// Each published snapshot has a unique token. Disk reads may finish after a replacement.
	private val available = ConcurrentHashMap<Long, Any>()
	@Volatile private var closed = false
	private val regions = ConcurrentHashMap<Long, Region>()
	// Shared across planner instances. Published section copies are read-only.
	private val recent = java.util.Collections.synchronizedMap(
		object : LinkedHashMap<Long, DiskChunk>(256, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, DiskChunk>) = size > 256
		}
	)
	private val pending = ConcurrentHashMap<Long, Any>()

	@Volatile
	private var aggregateFlags = 0


	fun hasChunk(chunkX: Int, chunkZ: Int): Boolean = available.containsKey(PathingChunk.key(chunkX, chunkZ))

	val flags: Int get() = aggregateFlags

	fun forEachChunk(action: (chunkX: Int, chunkZ: Int) -> Unit) {
		val iterator = available.keys.iterator()
		while (iterator.hasNext()) {
			val key = iterator.next()
			action(key.toInt(), (key ushr 32).toInt())
		}
	}

	val canStore: Boolean get() = slots.availablePermits() > 0

	@Synchronized
	fun store(chunkX: Int, chunkZ: Int, states: Array<PalettedContainer<BlockState>?>, waitForSlot: Boolean = false) {
		if (closed || states.size != sectionCount) return
		if (waitForSlot) slots.acquireUninterruptibly() else if (!slots.tryAcquire()) {
			LOG.warn("Terrain writer full. Invalidating chunk {}, {}", chunkX, chunkZ)
			invalidate(chunkX, chunkZ)
			return
		}
		val copy = states.copyOf()
		val key = PathingChunk.key(chunkX, chunkZ)
		val ticket = Any()
		pending[key] = ticket
		available.remove(key)
		recent.remove(key)
		enqueue(slots, { pending.remove(key, ticket) }) {
			if (pending[key] !== ticket) return@enqueue
			val encoded = encode(chunkX, chunkZ, copy)
			val region = region(chunkX shr REGION_SHIFT, chunkZ shr REGION_SHIFT, create = true) ?: return@enqueue
			if (!region.write(chunkX, chunkZ, encoded.payload, encoded.flags)) return@enqueue
			val snapshot = DiskChunk(copy, encoded.flags)
			pending.computeIfPresent(key) { _, latest ->
				if (latest === ticket) {
					recent[key] = snapshot
					available[key] = ticket
				}
				latest
			}
			if (!closed && recent[key] === snapshot) NavigationWorkers.idle {
				try {
					snapshot.prepare { closed || available[key] !== ticket || pending[key]?.let { it !== ticket } == true }
				} catch (failure: RuntimeException) {
					LOG.debug("Skipping optional terrain preparation at {}, {}", chunkX, chunkZ, failure)
				}
			}
			aggregateFlags = aggregateFlags or encoded.flags
			prune()
		}
	}

	fun loadChunk(chunkX: Int, chunkZ: Int): DiskChunk? {
		val key = PathingChunk.key(chunkX, chunkZ)
		if (closed) return null
		val version = available[key] ?: return null
		recent[key]?.let { return it }
		// Concurrent readers of this version share one decode. Writers never wait on disk reads here.
		synchronized(version) {
			if (closed || available[key] !== version) return null
			recent[key]?.let { return it }
			val snapshot = try {
				region(chunkX shr REGION_SHIFT, chunkZ shr REGION_SHIFT, create = false)
					?.read(chunkX, chunkZ)?.let { decode(chunkX, chunkZ, it) }
			} catch (error: Exception) {
				LOG.warn("Terrain cache operation failed in $directory", error)
				null
			}
			if (snapshot == null) {
				available.remove(key, version)
				return null
			}
			val active = available.computeIfPresent(key) { _, current ->
				if (current === version && !closed) recent[key] = snapshot
				current
			}
			return snapshot.takeIf { active === version && !closed }
		}
	}

	@Synchronized
	fun invalidate(chunkX: Int, chunkZ: Int) {
		if (closed) return
		val key = PathingChunk.key(chunkX, chunkZ)
		pending.remove(key)
		available.remove(key)
		recent.remove(key)
		enqueue {
			// A queued store may have published this key after the immediate removal.
			available.remove(key)
			region(chunkX shr REGION_SHIFT, chunkZ shr REGION_SHIFT, create = false)?.delete(chunkX, chunkZ)
		}
	}

	fun flush() {
		if (Thread.currentThread() === writerThread) return
		WRITER.submit {
			navigation.save()
			for (region in regions.values) region.force()
		}.get()
	}

	private var closing: java.util.concurrent.Future<*>? = null

	@Synchronized
	private fun closeAsync(): java.util.concurrent.Future<*> {
		closing?.let { return it }
		closed = true
		return WRITER.submit {
			navigation.save()
			for (region in regions.values) region.close()
			regions.clear()
			available.clear()
			recent.clear()
			shared.remove(directory.toString(), this)
		}.also { closing = it }
	}

	override fun close() {
		closeAsync().get()
	}

	private fun enqueue(permit: Semaphore? = null, cleanup: () -> Unit = {}, task: () -> Unit) {
		WRITER.execute {
			try {
				task()
			} catch (error: Exception) {
				LOG.warn("Terrain update failed in $directory", error)
			} finally {
				cleanup()
				permit?.release()
			}
		}
	}

	private fun region(regionX: Int, regionZ: Int, create: Boolean): Region? {
		val key = PathingChunk.key(regionX, regionZ)
		regions[key]?.let { return it }
		val path = regionPath(regionX, regionZ)
		if (!create && !Files.isRegularFile(path)) return null
		val created = Region(regionX, regionZ, path)
		val existing = regions.putIfAbsent(key, created)
		if (existing != null) return existing
		return created
	}

	private fun regionPath(regionX: Int, regionZ: Int): Path =
		chunksDirectory.resolve("r.$regionX.$regionZ.bin")

	// Only the writer changes the budget after the initial directory scan.
	private var totalBytes = 0L
	private val sizes = LinkedHashMap<Path, Long>()

	init {
		scanDirectory()
	}

	private fun account(path: Path, size: Long) {
		totalBytes += size - (sizes.remove(path) ?: 0L)
		sizes[path] = size
	}

	private fun prune() {
		if (totalBytes <= maxBytes) return
		val oldest = sizes.entries.iterator()
		while (oldest.hasNext() && totalBytes > maxBytes * 3 / 4) {
			val (path, size) = oldest.next()
			val match = REGION_FILE.matchEntire(path.fileName.toString()) ?: continue
			val x = match.groupValues[1].toIntOrNull() ?: continue
			val z = match.groupValues[2].toIntOrNull() ?: continue
			val key = PathingChunk.key(x, z)
			val region = region(x, z, create = true) ?: continue
			try {
				region.evict()
			} catch (error: IOException) {
				LOG.warn("Cannot prune $path", error)
				continue
			}
			regions.remove(key, region)
			for (dx in 0..REGION_MASK) for (dz in 0..REGION_MASK) {
				val chunk = PathingChunk.key((x shl REGION_SHIFT) + dx, (z shl REGION_SHIFT) + dz)
				available.remove(chunk)
				recent.remove(chunk)
			}
			totalBytes -= size
			oldest.remove()
		}
	}

	private fun scanDirectory() {
		if (!Files.isDirectory(chunksDirectory)) return
		val files = try {
			Files.list(chunksDirectory).use { stream ->
				stream.filter { REGION_FILE.matches(it.fileName.toString()) }.toList()
			}
		} catch (error: IOException) {
			LOG.warn("Cannot scan $chunksDirectory", error)
			return
		}
		if (files.isEmpty()) return
		for (file in files.sortedBy { Files.getLastModifiedTime(it).toMillis() }) {
			account(file, Files.size(file))
		}
		prune()
		for (file in files) {
			if (!Files.isRegularFile(file)) continue
			val index = readIndex(file) ?: continue
			val regionX = index.regionX
			val regionZ = index.regionZ
			for (slot in 0 until REGION_CHUNKS) {
				if (index.offsets[slot] == 0 || index.lengths[slot] <= 0) continue
				val chunkX = (regionX shl REGION_SHIFT) + (slot ushr REGION_SHIFT)
				val chunkZ = (regionZ shl REGION_SHIFT) + (slot and REGION_MASK)
				available[PathingChunk.key(chunkX, chunkZ)] = Any()
				aggregateFlags = aggregateFlags or (index.flags[slot] and PHYSICS_FLAGS)
			}
		}
	}

	private class RegionIndex(
		val regionX: Int,
		val regionZ: Int,
		val offsets: IntArray,
		val lengths: IntArray,
		val flags: IntArray,
	)

	private fun readIndex(path: Path): RegionIndex? = try {
		FileChannel.open(path, StandardOpenOption.READ).use { channel ->
			if (channel.size() < DATA_OFFSET) return null
			val buffer = ByteBuffer.allocate(DATA_OFFSET).order(ByteOrder.LITTLE_ENDIAN)
			readFully(channel, buffer, 0L)
			val magic = buffer.int
			val version = buffer.int
			val dataVersion = buffer.int
			val minY = buffer.int
			val sections = buffer.int
			val regionX = buffer.int
			val regionZ = buffer.int
			if (magic != MAGIC || version != FORMAT_VERSION || dataVersion != this.dataVersion ||
				minY != minSectionY || sections != sectionCount
			) return null
			val expectedName = REGION_FILE.matchEntire(path.fileName.toString()) ?: return null
			if (expectedName.groupValues[1].toIntOrNull() != regionX || expectedName.groupValues[2].toIntOrNull() != regionZ) return null
			buffer.position(HEADER_BYTES)
			val offsets = IntArray(REGION_CHUNKS)
			val lengths = IntArray(REGION_CHUNKS)
			val flags = IntArray(REGION_CHUNKS)
			for (slot in 0 until REGION_CHUNKS) {
				offsets[slot] = buffer.int
				lengths[slot] = buffer.int
				flags[slot] = buffer.int
			}
			RegionIndex(regionX, regionZ, offsets, lengths, flags)
		}
	} catch (error: Exception) {
		LOG.warn("Terrain cache operation failed in $directory", error)
		null
	}

	private inner class Region(private val regionX: Int, private val regionZ: Int, private val path: Path) {
		private var channel: FileChannel? = null

		@Synchronized
		fun close() {
			try {
				channel?.close()
			} catch (error: IOException) {
				LOG.warn("Cannot close $path", error)
			}
			channel = null
		}

		private var writable = false
		private var loaded = false
		private val offsets = IntArray(REGION_CHUNKS)
		private val lengths = IntArray(REGION_CHUNKS)
		private val chunkFlags = IntArray(REGION_CHUNKS)
		private var end = DATA_OFFSET
		private var unused = 0

		@Synchronized
		fun evict() {
			close()
			Files.deleteIfExists(path)
		}

		// Reuse gaps left by replaced or deleted chunks without moving live data.
		private fun allocate(size: Int): Int {
			if (unused < size) return end
			var cursor = DATA_OFFSET
			for (slot in offsets.indices.filter { offsets[it] != 0 }.sortedBy { offsets[it] }) {
				if (offsets[slot] - cursor >= size) return cursor
				cursor = offsets[slot] + lengths[slot]
			}
			return cursor
		}

		@Synchronized
		fun read(chunkX: Int, chunkZ: Int): ByteArray? {
			if (closed || !ensure(write = false)) return null
			val slot = slot(chunkX, chunkZ)
			val offset = offsets[slot]
			val length = lengths[slot]
			if (offset == 0 || length <= 0) return null
			val buffer = ByteBuffer.allocate(length)
			val current = channel ?: return null
			readFully(current, buffer, offset.toLong())
			return buffer.array()
		}

		@Synchronized
		fun write(chunkX: Int, chunkZ: Int, payload: ByteArray, flags: Int): Boolean {
			if (!ensure(write = true)) return false
			val current = channel ?: return false
			val slot = slot(chunkX, chunkZ)
			if (payload.size <= 0) return false
			val normalized = flags and PHYSICS_FLAGS
			val existingOffset = offsets[slot]
			val existingLength = lengths[slot]
			if (existingOffset != 0 && existingLength == payload.size) {
				val existing = ByteBuffer.allocate(existingLength)
				readFully(current, existing, existingOffset.toLong())
				if (Arrays.equals(existing.array(), payload)) {
					if (chunkFlags[slot] != normalized) {
						chunkFlags[slot] = normalized
						writeIndexEntry(current, slot)
					}
					return true
				}
			}
			val offset = allocate(payload.size)
			writeFully(current, ByteBuffer.wrap(payload), offset.toLong())
			offsets[slot] = offset
			lengths[slot] = payload.size
			chunkFlags[slot] = normalized
			val nextEnd = maxOf(end, offset + payload.size)
			unused += nextEnd - end + existingLength - payload.size
			end = nextEnd
			account(path, end.toLong())
			writeIndexEntry(current, slot)
			return true
		}

		@Synchronized
		fun delete(chunkX: Int, chunkZ: Int) {
			if (!Files.isRegularFile(path)) return
			if (!ensure(write = true)) return
			val current = channel ?: return
			val slot = slot(chunkX, chunkZ)
			if (offsets[slot] == 0 && lengths[slot] == 0) return
			unused += lengths[slot]
			offsets[slot] = 0
			lengths[slot] = 0
			chunkFlags[slot] = 0
			writeIndexEntry(current, slot)
		}

		@Synchronized
		fun force() {
			try {
				channel?.force(false)
			} catch (error: Exception) {
				LOG.warn("Terrain cache operation failed in $directory", error)
			}
		}

		private fun ensure(write: Boolean): Boolean {
			val current = channel
			if (loaded && current != null && current.isOpen && (!write || writable)) return true
			if (!write && !Files.isRegularFile(path)) return false
			val index = if (!write || (Files.isRegularFile(path) && Files.size(path) >= DATA_OFFSET)) readIndex(path) else null
			try {
				current?.close()
			} catch (error: Exception) {
				LOG.warn("Terrain cache operation failed in $directory", error)
			}
			channel = if (write) {
				Files.createDirectories(chunksDirectory)
				FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
			} else {
				FileChannel.open(path, StandardOpenOption.READ)
			}
			writable = write
			if (index != null) {
				index.offsets.copyInto(offsets)
				index.lengths.copyInto(lengths)
				index.flags.copyInto(chunkFlags)
				end = maxOf(DATA_OFFSET.toLong(), Files.size(path)).toInt()
				unused = end - DATA_OFFSET - lengths.sum()
				loaded = true
				return true
			}
			if (!write) {
				loaded = false
				return false
			}
			offsets.fill(0)
			lengths.fill(0)
			chunkFlags.fill(0)
			end = DATA_OFFSET
			unused = 0
			val header = ByteBuffer.allocate(DATA_OFFSET).order(ByteOrder.LITTLE_ENDIAN)
			header.putInt(MAGIC)
			header.putInt(FORMAT_VERSION)
			header.putInt(dataVersion)
			header.putInt(minSectionY)
			header.putInt(sectionCount)
			header.putInt(regionX)
			header.putInt(regionZ)
			header.putInt(0)
			header.position(0)
			writeFully(channel!!, header, 0L)
			channel?.truncate(DATA_OFFSET.toLong())
			loaded = true
			return true
		}

		private fun writeIndexEntry(current: FileChannel, slot: Int) {
			val buffer = ByteBuffer.allocate(INDEX_ENTRY_BYTES).order(ByteOrder.LITTLE_ENDIAN)
			buffer.putInt(offsets[slot])
			buffer.putInt(lengths[slot])
			buffer.putInt(chunkFlags[slot])
			buffer.flip()
			writeFully(current, buffer, (HEADER_BYTES + slot * INDEX_ENTRY_BYTES).toLong())
		}

		private fun slot(chunkX: Int, chunkZ: Int): Int =
			((chunkX and REGION_MASK) shl REGION_SHIFT) or (chunkZ and REGION_MASK)
	}

	private class EncodedChunk(val payload: ByteArray, val flags: Int)

	private fun encode(chunkX: Int, chunkZ: Int, states: Array<PalettedContainer<BlockState>?>): EncodedChunk {
		val raw = FriendlyByteBuf(Unpooled.buffer(256))
		var flags = 0
		val present = states.count { it != null }
		try {
			raw.writeInt(chunkX)
			raw.writeInt(chunkZ)
			raw.writeVarInt(present)
			for (index in states.indices) {
				val container = states[index] ?: continue
				raw.writeVarInt(index)
				val palette = container.data.palette()
				if (palette.size > PALETTE_SCAN_LIMIT) {
					flags = BlockPhysicsTable.ALL
				} else if (flags != BlockPhysicsTable.ALL) {
					for (id in 0 until palette.size) flags = flags or FLAG_TABLE.entry(palette.valueFor(id)).flags
				}
				val section = FriendlyByteBuf(Unpooled.buffer(256))
				container.write(section)
				val size = section.readableBytes()
				val bytes = ByteArray(size)
				section.readBytes(bytes)
				section.release()
				raw.writeByteArray(bytes)
			}
			val rawBytes = ByteArray(raw.readableBytes())
			raw.readBytes(rawBytes)
			val payload = compress(rawBytes)
			return EncodedChunk(payload, flags)
		} finally {
			raw.release()
		}
	}

	private fun decode(chunkX: Int, chunkZ: Int, payload: ByteArray): DiskChunk {
		val bytes = decompress(payload)
		val buffer = FriendlyByteBuf(Unpooled.wrappedBuffer(bytes))
		try {
			val storedX = buffer.readInt()
			val storedZ = buffer.readInt()
			if (storedX != chunkX || storedZ != chunkZ) throw IOException("chunk coordinate mismatch")
			val present = buffer.readVarInt()
			if (present !in 0..sectionCount) throw IOException("invalid section count")
			val states = arrayOfNulls<PalettedContainer<BlockState>>(sectionCount)
			repeat(present) {
				val index = buffer.readVarInt()
				if (index !in 0 until sectionCount) throw IOException("invalid section index")
				val sectionBytes = buffer.readByteArray(MAX_SECTION_BYTES)
				val section = FriendlyByteBuf(Unpooled.wrappedBuffer(sectionBytes))
				try {
					val container = PalettedContainer(Blocks.AIR.defaultBlockState(), STRATEGY)
					container.read(section)
					if (section.readableBytes() != 0) throw IOException("trailing section data")
					states[index] = container
				} finally {
					section.release()
				}
			}
			if (buffer.readableBytes() != 0) throw IOException("trailing chunk data")
			var flags = 0
			for (container in states) {
				if (container == null) continue
				val palette = container.data.palette()
				if (palette.size > PALETTE_SCAN_LIMIT) {
					flags = BlockPhysicsTable.ALL
					break
				}
				for (id in 0 until palette.size) flags = flags or FLAG_TABLE.entry(palette.valueFor(id)).flags
			}
			return DiskChunk(states, flags)
		} finally {
			buffer.release()
		}
	}

	companion object {
		private const val MAGIC = 0x4E504343
		private const val FORMAT_VERSION = 1
		private const val REGION_SHIFT = 5
		private const val REGION_MASK = (1 shl REGION_SHIFT) - 1
		private const val REGION_CHUNKS = 1 shl (REGION_SHIFT * 2)
		private const val HEADER_BYTES = 32
		private const val INDEX_ENTRY_BYTES = 12
		private const val DATA_OFFSET = HEADER_BYTES + REGION_CHUNKS * INDEX_ENTRY_BYTES
		private const val PHYSICS_FLAGS = BlockPhysicsTable.BOUNCY or BlockPhysicsTable.WATER or BlockPhysicsTable.BUBBLES or
				BlockPhysicsTable.HOT or BlockPhysicsTable.HONEY or BlockPhysicsTable.SOFT
		private const val PALETTE_SCAN_LIMIT = 256
		private const val MAX_SECTION_BYTES = 1 shl 20
		private const val MAX_SCOPE_BYTES = 512L * 1024 * 1024
		private val REGION_FILE = Regex("""r\.(-?\d+)\.(-?\d+)\.bin""")

		private val STRATEGY by lazy { Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY) }
		private val FLAG_TABLE by lazy { BlockPhysicsTable.of(HazardRules.AVOID_ALL) }

		private val shared = ConcurrentHashMap<String, TerrainDiskCache>()

		private val DATA_VERSION by lazy { SharedConstants.getCurrentVersion().dataVersion().version() }

		@Volatile
		private var writerThread: Thread? = null

		// Limit retained snapshots while keeping invalidations and flush barriers in FIFO order.
		private val WRITE_SLOTS = Semaphore(4096)
		private val WRITER = Executors.newSingleThreadExecutor { task ->
			Thread(task, "NeoPathfinder-TerrainCache").apply {
				isDaemon = true
				priority = Thread.MIN_PRIORITY
				writerThread = this
			}
		}

		@JvmStatic
		fun shutdown() {
			closeAll()
			WRITER.submit {}.get()
		}

		@JvmStatic
		fun closeAll() {
			for (cache in shared.values.toList()) cache.closeAsync()
		}

		fun forWorld(world: ClientLevel): TerrainDiskCache? {
			val directory = directoryOf(world) ?: return null
			val key = directory.toString()
			shared[key]?.let { if (!it.closed) return it else it.close() }
			val created = try {
				TerrainDiskCache(directory, world.minSectionY, world.sectionsCount)
			} catch (error: Exception) {
				LOG.warn("Terrain cache operation failed in $directory", error)
				return null
			}
			return shared.putIfAbsent(key, created) ?: created
		}

		internal fun directoryOf(world: ClientLevel): Path? {
			val client = Minecraft.getInstance()
			val dimension = world.dimension().identifier()
			val dimensionFolder = TerrainCacheLayout.dimensionFolder(dimension.namespace, dimension.path, world.minY, world.height)
			val root = FolderRegistry.cache
				.resolve("terrain-cache")
				.resolve("v$FORMAT_VERSION")
				.resolve("dv$DATA_VERSION")
			val singleplayer = client.singleplayerServer
			if (singleplayer != null) {
				val save = runCatching { singleplayer.getWorldPath(LevelResource.ROOT).normalize() }.getOrNull() ?: return null
				val name = save.fileName?.toString() ?: "world"
				val seed = runCatching { singleplayer.overworld().seed }.getOrDefault(0L)
				return root.resolve("singleplayer").resolve(TerrainCacheLayout.singleplayerFolder(name, seed)).resolve(dimensionFolder)
			}
			val server = client.currentServer ?: return null
			val metadata = WorldSpawnInfo.worldFolder(world) ?: return null
			val kind = if (server.isRealm()) "realms" else "servers"
			val dimensionDirectory = root.resolve(kind)
				.resolve(TerrainCacheLayout.serverFolder(server.ip, server.name))
				.resolve(metadata)
				.resolve(dimensionFolder)
			return WorldSpawnInfo.spawn?.directory(dimensionDirectory)
		}

		private fun compress(bytes: ByteArray): ByteArray {
			if (bytes.size < 128) return byteArrayOf(0) + bytes
			val compressed = ByteArrayOutputStream(bytes.size / 2 + 32).use { output ->
				GZIPOutputStream(output).use { gzip -> gzip.write(bytes) }
				output.toByteArray()
			}
			return if (compressed.size + 16 < bytes.size) byteArrayOf(1) + compressed else byteArrayOf(0) + bytes
		}

		private fun decompress(payload: ByteArray): ByteArray {
			if (payload.isEmpty()) throw IOException("empty chunk payload")
			return when (payload[0].toInt()) {
				0 -> payload.copyOfRange(1, payload.size)
				1 -> GZIPInputStream(ByteArrayInputStream(payload, 1, payload.size - 1)).use { it.readBytes() }
				else -> throw IOException("unknown chunk compression")
			}
		}

		private fun readFully(channel: FileChannel, buffer: ByteBuffer, position: Long) {
			var offset = position
			while (buffer.hasRemaining()) {
				val read = channel.read(buffer, offset)
				if (read <= 0) throw IOException("unexpected end of cache file")
				offset += read
			}
			buffer.flip()
		}

		private fun writeFully(channel: FileChannel, buffer: ByteBuffer, position: Long) {
			var offset = position
			while (buffer.hasRemaining()) {
				val written = channel.write(buffer, offset)
				if (written <= 0) throw IOException("could not write cache file")
				offset += written
			}
		}
	}
}
