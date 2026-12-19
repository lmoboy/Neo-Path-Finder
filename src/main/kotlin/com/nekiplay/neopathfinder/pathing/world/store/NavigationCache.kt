package com.nekiplay.neopathfinder.pathing.world.store

import com.lambda.Lambda.LOG
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.core.Stance
import net.minecraft.core.BlockPos
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Learned walks and boundary crossings. These are hints, never authoritative terrain. */
internal class NavigationCache(private val file: Path) {
	private val routes = LinkedHashMap<Pair<Stance, Stance>, List<Stance>>()
	private var dirty = false
	private var links: Map<Stance, Set<Stance>>? = null

	init {
		if (Files.isRegularFile(file)) try {
			DataInputStream(Files.newInputStream(file).buffered()).use { input ->
				if (input.readInt() != VERSION) throw IOException("Unknown navigation version")
				val count = input.readUnsignedShort()
				if (count > LIMIT) throw IOException("Invalid route count")
				repeat(count) {
					val length = input.readUnsignedShort()
					if (length !in 2..MAX_NODES) throw IOException("Invalid route length")
					val nodes = List(length) {
						val pos = input.readLong()
						Stance(BlockPos.getX(pos), BlockPos.getY(pos), BlockPos.getZ(pos))
					}
					routes[nodes.first() to nodes.last()] = nodes
				}
			}
		} catch (error: IOException) {
			routes.clear()
			LOG.warn("Ignoring unreadable navigation cache {}", file, error)
		}
	}

	@Synchronized
	fun remember(nodes: List<Stance>) {
		if (nodes.size !in 2..MAX_NODES) return
		val key = nodes.first() to nodes.last()
		if (routes[key] == nodes) return
		links = null
		routes.remove(key)
		routes[key] = nodes.toList()
		if (routes.size > LIMIT) routes.remove(routes.keys.first())
		dirty = true
	}

	@Synchronized
	fun find(start: Stance, goal: Stance): List<Stance>? {
		routes[start to goal]?.let { return it }
		for ((key, path) in routes) {
			if (key.second != goal) continue
			val i = path.indexOf(start)
			if (i >= 0 && i < path.lastIndex) return path.subList(i, path.size)
		}
		// Adjacent known surfaces form directed links, including crossings
		// between chunks. Join previously independent walks at shared cells.
		val graph = links ?: buildLinks().also { links = it }
		if (start !in graph || start == goal) return null
		val parent = hashMapOf(start to start)
		val queue = ArrayDeque<Stance>()
		queue.add(start)
		while (queue.isNotEmpty() && parent.size <= 4096) {
			val current = queue.removeFirst()
			for (next in graph[current].orEmpty()) {
				if (parent.putIfAbsent(next, current) != null) continue
				if (next == goal) return generateSequence(goal) { if (it == start) null else parent[it] }.toList().asReversed()
				queue.add(next)
			}
		}
		return null
	}

	private fun buildLinks(): Map<Stance, Set<Stance>> {
		val graph = HashMap<Stance, MutableSet<Stance>>()
		for (path in routes.values) for (i in 1 until path.size) {
			graph.getOrPut(path[i - 1]) { HashSet() }.add(path[i])
		}
		return graph
	}

	@Synchronized
	fun invalidate(changed: Set<PathingChunk>) {
		if (changed.isEmpty()) return
		val affected = HashSet<PathingChunk>()
		for (chunk in changed) for (x in -1..1) for (z in -1..1) affected += PathingChunk(chunk.x + x, chunk.z + z)
		if (routes.values.removeIf { path -> path.any { PathingChunk(it.x shr 4, it.z shr 4) in affected } }) {
			links = null
			dirty = true
		}
	}

	fun save() {
		val snapshot = synchronized(this) {
			if (!dirty) return
			dirty = false
			routes.values.toList()
		}
		try {
			Files.createDirectories(file.parent)
			val tmp = file.resolveSibling("navigation.tmp")
			DataOutputStream(Files.newOutputStream(tmp).buffered()).use { output ->
				output.writeInt(VERSION)
				output.writeShort(snapshot.size)
				for (nodes in snapshot) {
					output.writeShort(nodes.size)
					for (node in nodes) output.writeLong(BlockPos.asLong(node.x, node.y, node.z))
				}
			}
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
		} catch (error: IOException) {
			synchronized(this) { dirty = true }
			LOG.warn("Could not save navigation cache {}", file, error)
		}
	}

	private companion object {
		const val VERSION = 1
		const val LIMIT = 64
		const val MAX_NODES = 1025
	}
}
