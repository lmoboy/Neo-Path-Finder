package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.CollisionClass
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.junit.Assert.*
import org.junit.Test

class CoarsePlannerTest {
	@Test
	fun repairKeepsTheExpansionBudgetAndResumesFromACorrection() {
		val start = Stance(0, 0, 0)
		val goal = Stance(96, 0, 0)
		val planner = CoarsePlanner(WarmFlatView(), CoarsePlanningState.libraryFor(SimpleMoveOptions()), start, goal)
		val limited = planner.repair(maxExpansions = 17)
		assertTrue(limited.expansionLimitReached)
		assertEquals(17, limited.processedNodes)
		var polls = 0
		val stopped = planner.repair(maxExpansions = 10_000) { ++polls >= 2 }
		assertTrue(stopped.cancelled)
		assertTrue(stopped.processedNodes in 1..16)
		planner.updateStart(Stance(95, 0, 0))
		assertTrue(planner.repair(maxExpansions = 1000).converged)
	}

	@Test
	fun interruptedTerrainSyncResumesWithoutLosingOrRepeatingStances() {
		val start = Stance(0, 0, 0)
		val goal = Stance(64, 0, 0)
		val planner = CoarsePlanner(WarmFlatView(), CoarsePlanningState.libraryFor(SimpleMoveOptions()), start, goal)
		assertTrue(planner.repair().converged)
		val before = requireNotNull(planner.routePlan(0))
		val known = mutableListOf<Stance>()
		planner.forEachGraphStance { x, y, z -> known += Stance(x, y, z) }
		assertTrue(known.size > 64)
		planner.markForSync(known)
		val initial = planner.syncedStances
		var polls = 0
		assertTrue(planner.continueSync(64, start) { ++polls >= 2 })
		val completed = planner.syncedStances - initial
		assertTrue(completed in 1L..63L)
		assertTrue(planner.continueSync(Int.MAX_VALUE, start) { true })
		assertEquals(initial + completed, planner.syncedStances)
		assertFalse(planner.continueSync())
		assertEquals(initial + known.size, planner.syncedStances)
		assertTrue(planner.repair().converged)
		assertEquals(before.nodes, requireNotNull(planner.routePlan(1)).nodes)
	}

	@Test
	fun sparseGuidanceMatchesAllEdgesAcrossSpeedAndLabelChanges() {
		val view = WarmFlatView()
		val moves = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val origin = Stance(-1, 0, 0)
		val goal = Stance(4, 0, 0)
		val shared = FieldEdges(view, moves)
		val all = CoarseEdgeCache(view, moves)
		fun labels(speed: SpeedClass, z: Int) = FieldLabels(Long2DoubleOpenHashMap().apply {
			defaultReturnValue(Double.POSITIVE_INFINITY)
			for (x in -3..3) put(PackedStance.pack(x, 0, z, speed), 4.0 - x)
		})
		val north = labels(SpeedClass.STOPPED, -1)
		val south = labels(SpeedClass.MOVING, 1)
		for (labels in listOf(north, south, north)) {
			val field = shared.field(goal, labels, 1)
			val exhaustive = CoarseValueField(view, moves, goal, labels::label, all::edgesFrom, { 1L })
			for (speed in SpeedClass.entries) {
				assertEquals(exhaustive.guide(origin, speed), field.guide(origin, speed), 0.0)
			}
			assertTrue(field.guide(origin).isFinite())
		}
		val field = shared.field(goal, north, 2)
		val exhaustive = CoarseValueField(view, moves, goal, north::label, all::edgesFrom, { 2L })
		assertEquals(exhaustive.steps(origin, 16).map { it.to }, field.steps(origin, 16).map { it.to })
		assertEquals(exhaustive.chain(origin, null, 6), field.chain(origin, null, 6))
		assertEquals(all.edgesFrom(origin).map { it.template }, field.edgesFrom(origin).map { it.template })
	}

	@Test
	fun indexedWalkGuidanceMatchesAllEdgesAcrossBoundariesAndDetours() {
		val view = WarmFlatView()
		val start = Stance(-20, 0, -20)
		val goal = Stance(20, 0, 20)
		val moves = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val planner = CoarsePlanner(view, moves, start, goal)
		val labels = requireNotNull(planner.straightWalk(start, 1) { false }).walkLabels()
		val field = FieldEdges(view, moves).field(goal, labels, 1)
		val all = CoarseEdgeCache(view, moves)
		val expected = CoarseValueField(view, moves, goal, labels::label, all::edgesFrom, { 1L })
		val origin = Stance(-1, 0, 0)
		for (blocked in listOf(longArrayOf(), longArrayOf(BlockPos.asLong(0, 0, 0)), longArrayOf())) {
			field.obstruct(blocked)
			expected.obstruct(blocked)
			for (x in listOf(-17, -9, -1, 0, 7, 15, 20)) {
				val at = Stance(x, 0, x + 1)
				assertTrue(expected.guide(at).isFinite())
				for (speed in SpeedClass.entries) {
					assertEquals(expected.guide(at, speed), field.guide(at, speed), 0.0)
				}
			}
		}
		assertEquals(expected.steps(origin, 16).map { it.to }, field.steps(origin, 16).map { it.to })
		assertEquals(expected.chain(origin, null, 6), field.chain(origin, null, 6))
		assertEquals(all.edgesFrom(origin).map { it.template }, field.edgesFrom(origin).map { it.template })
	}

	@Test
	fun correctedPositionCanRejoinOnlyAcrossAnOpenWalk() {
		val view = WarmFlatView()
		val start = Stance(0, 0, 0)
		val moves = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val planner = CoarsePlanner(view, moves, start, Stance(16, 0, 0))
		val labels = requireNotNull(planner.straightWalk(start, 0L) { false }).walkLabels()
		val corrected = Stance(8, 0, 1)
		assertFalse(labels.maps(corrected))
		assertTrue(labels.canWalkOntoRoute(corrected, view, moves))
		assertFalse(labels.canWalkOntoRoute(Stance(8, 0, 2), view, moves))
		assertFalse(labels.canWalkOntoRoute(Stance(8, 1, 1), view, moves))
		val unknown = object : CoarseVoxelView by view {
			override fun isKnown(x: Int, y: Int, z: Int) = z != 0
		}
		val occupied = object : CoarseVoxelView by view {
			override fun entityAt(x: Int, y: Int, z: Int) = z == 0
		}
		val blocked = object : CoarseVoxelView by view {
			override fun cursor() = this
			override fun voxel(x: Int, y: Int, z: Int) = if (z == 0) CoarseVoxel.FULL_BLOCK else view.voxel(x, y, z)
		}
		assertFalse("unknown", labels.canWalkOntoRoute(corrected, unknown, moves))
		assertFalse("occupied", labels.canWalkOntoRoute(corrected, occupied, moves))
		assertFalse("blocked", labels.canWalkOntoRoute(corrected, blocked, moves))
	}

	@Test
	fun uphillGuidanceChecksTheDropAndReportsOnlyMovementCosts() {
		val start = Stance(0, 0, 0)
		val goal = Stance(64, 16, 0)
		val view = SnapshotSimulationEnvironment.synthetic(SimulationSnapshotBounds(-8, -8, -8, 72, 32, 8), buildMap {
			for (x in 0..64) {
				if (x == 39) continue
				val height = when {
					x < 6 -> 0
					x < 12 -> -1
					x <= 38 -> minOf(18, x - 12)
					else -> 16
				}
				put(BlockPos(x, height - 1, 0), SnapshotBlockPhysics.FULL_CUBE)
			}
		})
		fun find(span: Int) = forwardRoute(view, CoarsePlanningState.libraryFor(SimpleMoveOptions(maxDropSpan = span)),
			start, goal, 2) { false }
		assertNull(find(1))
		val route = requireNotNull(find(2))
		assertEquals(start, route.nodes.first())
		assertEquals(goal, route.goal)
		assertTrue(route.edges.any { it.from.x == 38 && it.to.x == 40 })
		assertEquals(route.edges.sumOf { it.lowerBoundTicks }, route.lowerBoundTicks, 1e-8)
		assertEquals(route.edges.flatMapTo(HashSet()) { it.readSet }, route.dependencies)
	}

	@Test
	fun forwardGuidanceDetoursAndHonorsCancellation() {
		val start = Stance(0, 0, 0)
		val goal = Stance(70, 0, 6)
		val view = object : CoarseVoxelView by WarmFlatView() {
			override fun isKnown(x: Int, y: Int, z: Int) = x != 20 || z >= 10
			override fun entityAt(x: Int, y: Int, z: Int) = x == 40 && z < 12
		}
		val planner = CoarsePlanner(view, CoarsePlanningState.libraryFor(SimpleMoveOptions()), start, goal)
		assertNull(planner.initialRoute(start, 1) { true })
		val route = requireNotNull(planner.initialRoute(start, 2) { false })
		assertEquals(2L, route.snapshotRevision)
		assertEquals(start, route.nodes.first())
		assertEquals(goal, route.goal)
		assertTrue(route.nodes.all { view.isKnown(it.x, it.y, it.z) && !view.entityAt(it.x, it.y, it.z) })
		assertTrue(route.edges.all { it.standingStart && it.flips.isEmpty() })
		assertEquals(route.edges.flatMapTo(HashSet()) { it.readSet }, route.dependencies)
		assertEquals(route.edges.sumOf { it.lowerBoundTicks }, route.lowerBoundTicks, 1e-8)
		val unknownGoal = object : CoarseVoxelView by WarmFlatView() {
			override fun isKnown(x: Int, y: Int, z: Int) = x < goal.x
		}
		assertNull(CoarsePlanner(unknownGoal, planner.moves, start, goal).initialRoute(start, 2) { false })
	}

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
	fun compareWorkerCounts() {
		if (System.getenv("NEOPATH_PROFILE_RUNS") == null) return
		val options = SimpleMoveOptions()
		MoveLibraryPrewarm.warmPlanner(options)
		for (workers in listOf(1, 2, 4)) {
			val began = System.nanoTime()
			var first = -1.0
			val result = MoveLibraryPrewarm.warmPlanner(options, parallelism = workers) { _, _ ->
				if (first < 0) first = (System.nanoTime() - began) / 1e6
			}
			assertTrue(first >= 0)
			println("workers=$workers firstPublishMs=$first elapsedMs=" + (System.nanoTime() - began) / 1e6 + " result=" + result?.javaClass?.simpleName)
		}
	}

	@Test
	fun warmupRunsTrajectorySearch() {
		assertNotNull(MoveLibraryPrewarm.warmPlanner(SimpleMoveOptions()))
		var certified = false
		assertNotNull(MoveLibraryPrewarm.warmPlanner(SimpleMoveOptions(), warmApproach = true) { path, arrives ->
			if (!arrives && path.plan.frames.isNotEmpty()) certified = true
		})
		assertTrue(certified)
	}

	@Test
	fun chunkSearchCrossesBoundariesAndDetoursAroundMissingTerrain() {
		val start = Stance(-18, 0, 0)
		val goal = Stance(37, 0, 8)
		val view = object : CoarseVoxelView by WarmFlatView() {
			override fun isKnown(x: Int, y: Int, z: Int) = x != 0 || z >= 8
		}
		val planner = CoarsePlanner(view, CoarsePlanningState.libraryFor(SimpleMoveOptions()), start, goal)
		val search = ChunkRoutes(planner)
		for (weight in listOf(1.0, 1.5)) {
			val began = System.nanoTime()
			val route = requireNotNull(search.find(start, 1, { false }, weight))
			println("chunkWeight=$weight ticks=${route.lowerBoundTicks} ms=" + (System.nanoTime() - began) / 1e6)
			assertEquals(goal, route.goal)
			assertTrue(route.nodes.all { view.isKnown(it.x, it.y, it.z) })
		}
		val stale = (-18..37).map { Stance(it, 0, 0) } + (1..8).map { Stance(37, 0, it) }
		assertNull(search.restore(stale, 2) { false })
		assertNull(search.find(start, 1, { true }))
	}

	@Test
	fun straightWalkChecksEachCellBeforePublishing() {
		val start = Stance(0, 0, 0)
		val goal = Stance(0, 0, 256)
		val library = CoarsePlanningState.libraryFor(SimpleMoveOptions())
		val planner = CoarsePlanner(WarmFlatView(), library, start, goal)
		val began = System.nanoTime()
		val route = requireNotNull(planner.straightWalk(start, 1) { false })
		val labels = route.walkLabels()
		println("straightWalkMs=" + (System.nanoTime() - began) / 1e6)
		assertEquals(256, route.edges.size)
		assertTrue(labels.maps(start))
		assertEquals(0.0, labels.label(goal, SpeedClass.STOPPED), 0.0)
		assertNull(planner.straightWalk(start, 1) { true })
		val gap = object : CoarseVoxelView by WarmFlatView() {
			override fun isKnown(x: Int, y: Int, z: Int) = z != 120
		}
		assertNull(CoarsePlanner(gap, library, start, goal).straightWalk(start, 1) { false })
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
