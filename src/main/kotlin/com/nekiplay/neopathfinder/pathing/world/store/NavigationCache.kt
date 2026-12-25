package com.nekiplay.neopathfinder.pathing.world.store

import com.lambda.Lambda.LOG
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.store.PortalGraph.Companion.MAX_NODES
import com.nekiplay.neopathfinder.pathing.world.store.PortalGraph.Companion.MAX_RUN_EDGES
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
	private val runs = LinkedHashSet<List<Stance>>()
	private var graph: PortalGraph? = null

	init {
		if (Files.isRegularFile(file)) try {
			DataInputStream(Files.newInputStream(file).buffered()).use { input ->
				val version = input.readInt()
				if (version !in 1..VERSION) throw IOException("Unknown navigation version")
				for (nodes in input.paths(LIMIT, MAX_NODES)) {
					routes[nodes.first() to nodes.last()] = nodes
					if (version == 1) rememberRuns(nodes)
				}
				if (version >= 2) runs.addAll(input.paths(RUN_LIMIT, MAX_RUN_EDGES + 1))
			}
		} catch (error: IOException) {
			routes.clear()
			runs.clear()
			LOG.warn("Ignoring unreadable navigation cache {}", file, error)
		}
	}

	private fun DataInputStream.paths(limit: Int, maxNodes: Int): List<List<Stance>> {
		val count = readUnsignedShort()
		if (count > limit) throw IOException("Invalid route count")
		return List(count) {
			val length = readUnsignedShort()
			if (length !in 2..maxNodes) throw IOException("Invalid route length")
			List(length) {
				val pos = readLong()
				Stance(BlockPos.getX(pos), BlockPos.getY(pos), BlockPos.getZ(pos))
			}
		}
	}

	private fun rememberRuns(nodes: List<Stance>) {
		var first = 0
		for (i in 1..nodes.lastIndex) {
			if (i < nodes.lastIndex && i - first < MAX_RUN_EDGES && nodes[first].chunk() == nodes[i].chunk()) continue
			val run = nodes.subList(first, i + 1).toList()
			runs.remove(run)
			runs.add(run)
			if (runs.size > RUN_LIMIT) runs.remove(runs.first())
			first = i
		}
		graph = null
	}

	@Synchronized
	fun remember(nodes: List<Stance>) {
		if (nodes.size !in 2..MAX_NODES) return
		val key = nodes.first() to nodes.last()
		if (routes[key] == nodes) return
		rememberRuns(nodes)
		routes.remove(key)
		routes[key] = nodes.toList()
		if (routes.size > LIMIT) routes.remove(routes.keys.first())
		dirty = true
	}

	fun find(start: Stance, goal: Stance, approach: Boolean = false, cancelled: () -> Boolean = { false }): List<Stance>? {
		if (cancelled()) return null
		val index = synchronized(this) {
			routes[start to goal]?.let { return it }
			for ((key, path) in routes) {
				if (key.second != goal) continue
				val i = path.indexOf(start)
				if (i >= 0 && i < path.lastIndex) return path.subList(i, path.size)
			}
			graph ?: PortalGraph(runs).also { graph = it }
		}
		return index.find(start, goal, approach, cancelled)
	}

	@Synchronized
	fun invalidate(changed: Set<PathingChunk>) {
		if (changed.isEmpty()) return
		val affected = HashSet<PathingChunk>()
		for (chunk in changed) for (x in -1..1) for (z in -1..1) affected += PathingChunk(chunk.x + x, chunk.z + z)
		fun touches(path: List<Stance>) = path.any { it.chunk() in affected }
		if (routes.values.removeIf(::touches)) dirty = true
		if (runs.removeIf(::touches)) {
			graph = null
			dirty = true
		}
	}

	private fun DataOutputStream.writePaths(paths: List<List<Stance>>) {
		writeShort(paths.size)
		for (nodes in paths) {
			writeShort(nodes.size)
			for (node in nodes) writeLong(BlockPos.asLong(node.x, node.y, node.z))
		}
	}

	fun save() {
		val snapshot = synchronized(this) {
			if (!dirty) return
			dirty = false
			routes.values.toList() to runs.toList()
		}
		try {
			Files.createDirectories(file.parent)
			val tmp = file.resolveSibling("navigation.tmp")
			DataOutputStream(Files.newOutputStream(tmp).buffered()).use { output ->
				output.writeInt(VERSION)
				output.writePaths(snapshot.first)
				output.writePaths(snapshot.second)
			}
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
		} catch (error: IOException) {
			synchronized(this) { dirty = true }
			LOG.warn("Could not save navigation cache {}", file, error)
		}
	}

	private companion object {
		const val VERSION = 2
		const val LIMIT = 64
		const val RUN_LIMIT = 4096
	}
}
