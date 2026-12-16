package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import org.junit.Assert.*
import org.junit.Test

class CoarsePlannerTest {
	@Test
	fun flatRouteReachesGoalAndReusesSearch() {
		val library = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val start = Stance(0, 0, 0)
		val runs = System.getenv("NEOPATH_PROFILE_RUNS")?.toIntOrNull()?.coerceIn(1, 20) ?: 1
		for (distance in listOf(8) + List(runs) { 256 }) {
			val goal = Stance(0, 0, distance)
			val planner = CoarsePlanner(MoveLibraryPrewarm.WarmFlatView(), library, start, goal)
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
}
