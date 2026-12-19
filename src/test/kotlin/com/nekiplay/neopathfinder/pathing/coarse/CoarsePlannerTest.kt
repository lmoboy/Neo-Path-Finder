package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.CollisionClass
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.junit.Assert.*
import org.junit.Test

class CoarsePlannerTest {
	@Test
	fun publishesWithoutParkingAfterInitialDelay() {
		var published = false
		val config = com.nekiplay.neopathfinder.pathing.search.SearchConfig(
			maxExpansions = 512, horizonCommitFrames = 2, minCommitExpansions = 64, localHorizonFrames = 0,
		)
		MoveLibraryPrewarm.warmPlanner(SimpleMoveOptions(), config) { path, arrives ->
			if (!arrives && path.plan.frames.isNotEmpty()) published = true
		}
		assertTrue(published)
	}

	@Test
	fun warmupRunsTrajectorySearch() {
		assertNotNull(MoveLibraryPrewarm.warmPlanner(SimpleMoveOptions()))
	}

	@Test
	fun flatRouteReachesGoalAndReusesSearch() {
		val library = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val start = Stance(0, 0, 0)
		val runs = System.getenv("NEOPATH_PROFILE_RUNS")?.toIntOrNull()?.coerceIn(1, 20) ?: 1
		for (distance in listOf(8) + List(runs) { 256 }) {
			val goal = Stance(0, 0, distance)
			val planner = CoarsePlanner(WarmFlatView(), library, start, goal)
			val began = System.nanoTime()
			val search = planner.repair(maxExpansions = 150_000)
			val settled = System.nanoTime()
			val route = requireNotNull(planner.routePlan(snapshotRevision = 1L)) { "distance=$distance search=$search" }
			val finished = System.nanoTime()
			val runtime = Runtime.getRuntime()
			println("distance=$distance nodes=${search.processedNodes} graph=${planner.graphSize} " +
				"repairMs=${(settled - began) / 1e6} routeMs=${(finished - settled) / 1e6} " +
				"nodesPerSecond=${search.processedNodes * 1_000_000_000L / (settled - began).coerceAtLeast(1)} " +
				"heapUsedBytes=${runtime.totalMemory() - runtime.freeMemory()}")
			assertEquals(start, route.nodes.first())
			assertEquals(goal, route.nodes.last())
			assertEquals(0, planner.repair(maxExpansions = 150_000).processedNodes)
		}
	}

	private class WarmFlatView : CoarseVoxelView {
		override fun voxel(x: Int, y: Int, z: Int): CoarseVoxel =
			if (y <= -1) CoarseVoxel.FULL_BLOCK else CoarseVoxel.AIR

		override fun collisionShape(x: Int, y: Int, z: Int): VoxelShape =
			if (y <= -1) Shapes.block() else Shapes.empty()

		override fun collisionClass(x: Int, y: Int, z: Int): CollisionClass =
			if (y <= -1) CollisionClass.FULL else CollisionClass.EMPTY

		override val mayBounce: Boolean get() = false
		override fun mayBounceWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean = false
		override val maySoftLand: Boolean get() = false
		override fun maySoftLandWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean = false
		override fun mayContainHoney(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean = false
		override fun isKnown(x: Int, y: Int, z: Int): Boolean = true
	}
}
