package com.nekiplay.neopathfinder.pathing.world.store

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanningState
import com.nekiplay.neopathfinder.pathing.coarse.restoreGuidance
import com.nekiplay.neopathfinder.pathing.coarse.restoreOrRepair
import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.core.VoxelPos
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import net.minecraft.core.BlockPos
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream

class NavigationCacheTest {
	@get:Rule val folder = TemporaryFolder()
	private val file get() = folder.root.toPath().resolve("navigation.bin")
	private fun line(a: Int, b: Int) = (a..b).map { Stance(it, 0, 0) }

	@Test
	fun nearbyEndpointsSkipLongSavedDetoursUnlessBlocked() {
		val bounds = SimulationSnapshotBounds(-10, -10, -10, 48, 10, 48)
		val moves = CoarsePlanningState.libraryFor(SimpleMoveOptions(allowDiagonal = false))
		val nodes = (0..32).map { Stance(0, 0, it) } + (1..6).map { Stance(it, 0, 32) } +
			(31 downTo 0).map { Stance(6, 0, it) }
		fun restore(shortcut: Boolean, stop: Boolean = false): List<Stance>? {
			val ground = buildMap {
				for (node in nodes) put(BlockPos(node.x, -1, node.z), SnapshotBlockPhysics.FULL_CUBE)
				if (shortcut) for (x in 1..5) put(BlockPos(x, -1, 0), SnapshotBlockPhysics.FULL_CUBE)
			}
			val view = SnapshotSimulationEnvironment.synthetic(bounds, ground)
			return restoreOrRepair(view, moves, nodes, nodes.last(), 1, {}) { stop }?.nodes
		}
		assertEquals(line(0, 6), restore(shortcut = true))
		assertEquals(nodes, restore(shortcut = false))
		assertNull(restore(shortcut = true, stop = true))
	}

	@Test
	fun savedRouteRepairsOneBlockedSpanAndRechecksTheSuffix() {
		val bounds = SimulationSnapshotBounds(-10, -10, -10, 78, 10, 10)
		val moves = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val nodes = line(0, 64)
		fun repair(vararg walls: Int, stop: Boolean = false): List<Stance>? {
			val ground = buildMap {
				for (x in -4..69) for (z in -5..5) put(BlockPos(x, -1, z), SnapshotBlockPhysics.FULL_CUBE)
				for (x in walls) for (y in 0..2) put(BlockPos(x, y, 0), SnapshotBlockPhysics.FULL_CUBE)
			}
			val view = SnapshotSimulationEnvironment.synthetic(bounds, ground)
			return restoreOrRepair(view, moves, nodes, nodes.last(), 1, {}) { stop }?.nodes
		}
		val repaired = requireNotNull(repair(32))
		assertEquals(nodes.take(29), repaired.take(29))
		assertEquals(nodes.takeLast(28), repaired.takeLast(28))
		assertFalse(nodes[32] in repaired)
		assertTrue(repaired.any { it.z != 0 })
		assertNull(repair(32, 54))
		assertNull(repair(64))
		assertNull(repair(32, stop = true))
	}

	@Test
	fun reopenJoinsIntersectionsAndPreservesDirection() {
		val east = line(-40, 60)
		val south = (-8..44).map { Stance(-6, 0, it) }
		NavigationCache(file).apply {
			remember(east)
			remember(south)
			save()
		}
		val index = NavigationCache(file)
		val expected = line(-33, -6) + south.filter { it.z in 1..36 }
		assertEquals(expected, index.find(expected.first(), expected.last()))
		assertNull(index.find(expected.last(), expected.first()))
		assertNull(index.find(expected.first(), expected.last()) { true })
	}

	@Test
	fun invalidationKeepsDistantRunsAcrossReopen() {
		val route = line(-50, 100)
		NavigationCache(file).apply {
			remember(route)
			invalidate(setOf(PathingChunk(0, 0)))
			save()
		}
		val index = NavigationCache(file)
		assertNull(index.find(route.first(), route.last()))
		assertNull(index.find(Stance(17, 0, 0), Stance(22, 0, 0)))
		val remaining = line(53, 90)
		assertEquals(remaining, index.find(remaining.first(), remaining.last()))
	}

	@Test
	fun localEditAcrossChunkBorderKeepsOtherFloors() {
		val lower = line(-32, 31)
		val upper = lower.map { it.offset(0, 40, 0) }
		val index = NavigationCache(file)
		index.remember(lower)
		index.remember(upper)
		index.invalidate(emptySet(), setOf(VoxelPos(-1, -1, 0)))
		assertNull(index.find(lower.first(), lower.last()))
		assertNull(index.find(Stance(0, 0, 0), Stance(4, 0, 0)))
		assertEquals(upper, index.find(upper.first(), upper.last()))
	}

	@Test
	fun readLegacyRoutesAndMigrateTheirCrossings() {
		val route = line(-19, 34)
		DataOutputStream(file.toFile().outputStream()).use { out ->
			out.writeInt(1)
			out.writeShort(1)
			out.writeShort(route.size)
			for (node in route) out.writeLong(BlockPos.asLong(node.x, node.y, node.z))
		}
		NavigationCache(file).apply {
			assertEquals(route, find(route.first(), route.last()))
			remember(line(34, 65))
			save()
		}
		assertEquals(line(-17, 60), NavigationCache(file).find(Stance(-17, 0, 0), Stance(60, 0, 0)))
	}

	@Test
	fun novelEndpointsNeedLiveValidation() {
		val index = NavigationCache(file)
		index.remember(line(0, 64))
		val start = Stance(1, 0, -1)
		val goal = Stance(63, 0, 2)
		assertNull(index.find(start, goal))
		val nodes = requireNotNull(index.find(start, goal, approach = true))
		assertEquals(start, nodes.first())
		assertEquals(goal, nodes.last())
		val bounds = SimulationSnapshotBounds(-10, -10, -10, 78, 10, 10)
		val ground = buildMap {
			for (x in -4..69) for (z in -5..5) put(BlockPos(x, -1, z), SnapshotBlockPhysics.FULL_CUBE)
		}
		val moves = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		fun verify(blocks: Map<BlockPos, SnapshotBlockPhysics>) =
			restoreGuidance(SnapshotSimulationEnvironment.synthetic(bounds, blocks), moves, nodes, goal, 1) { false }
		assertEquals(nodes, verify(ground)?.nodes)
		assertNull(verify(ground + (BlockPos(32, 0, 0) to SnapshotBlockPhysics.FULL_CUBE)))
		assertNull(verify(ground + (BlockPos(goal.x, goal.y, goal.z) to SnapshotBlockPhysics.FULL_CUBE)))
	}
}
