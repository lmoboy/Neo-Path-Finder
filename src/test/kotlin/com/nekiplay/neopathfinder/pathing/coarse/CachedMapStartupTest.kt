package com.nekiplay.neopathfinder.pathing.coarse

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulator
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.physics.WaterPhysics
import com.nekiplay.neopathfinder.pathing.session.CoarseFollower
import com.nekiplay.neopathfinder.pathing.session.CoarseService
import com.nekiplay.neopathfinder.pathing.session.walkHorizon
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.snapshot.SectionDerivation
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.store.NavigationCache
import com.nekiplay.neopathfinder.pathing.world.store.TerrainDiskCache
import com.nekiplay.neopathfinder.pathing.world.streaming.PathingWorld
import com.nekiplay.neopathfinder.pathing.world.streaming.TerrainSource
import java.io.File
import net.minecraft.SharedConstants
import net.minecraft.core.SectionPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Optional issue #13 replay. Measures first certification, excluding the client tick and server. */
class CachedMapStartupTest {
	@get:Rule val folder = TemporaryFolder()

	@Test
	fun cachedCheckpoint() {
		val source = System.getenv("NEOPATH_FLAT_CHUNKS")
		assumeTrue("Requires the flatworld checkpoint chunks", !source.isNullOrBlank())
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		check(File(source).copyRecursively(folder.root.resolve("chunks")))
		val bounds = SimulationSnapshotBounds(-64, -64, -32, 63, 319, 143)
		val start = Stance(7, -60, 7)
		val goal = Stance(4, -47, 84)
		val options = SimpleMoveOptions(maxWalkOffDepth = SimpleMoveOptions.FULL_WALK_OFF_DEPTH,
			maxDropSpan = SimpleMoveOptions.FULL_DROP_SPAN, maxJumpDrop = SimpleMoveOptions.FULL_JUMP_DROP)
		CoarsePlanningState.prewarm(options)
		MoveLibraryPrewarm.warmPlanner(options, warmApproach = true)
		val library = CoarsePlanningState.libraryFor(options)
		TerrainDiskCache(folder.root.toPath(), -4, 24, 4903).use { cache ->
			val course = checkpointTerrain(cache)
			repeat(3) { run ->
				val begin = System.nanoTime()
				fun elapsed() = (System.nanoTime() - begin) / 1e6
				val world = PathingWorld(bounds, course, options.hazards)
				try {
					val route = CoarseService(world, listOf(goal), {
						listOf(CoarsePlanningState(world.snapshot, options, start, goal))
					}, listOf(start), 250_000, startupOptions = options).use { service ->
						service.start()
						val frame = requireNotNull(service.awaitRoute(0, start, { elapsed() > 8400 }))
						println("BENCH checkpoint run=$run nodes=${frame.route.nodes.size} routeMs=${elapsed()}")
						check(frame.route.nodes.first() == start && frame.route.goal == goal)
						frame.route
					}
					assertTunnelCrossing(world.snapshot, library, route, goal, sprint = true)
				} finally {
					world.close()
				}
			}
		}
	}

	// Standalone Minecraft bootstrap lacks fluid tags. Read the recorded
	// source blocks and water heights for this still-water tunnel.
	private fun checkpointTerrain(cache: TerrainDiskCache): TerrainSource {
		val cached = CachedSource(cache, minSectionY = -4)
		return object : TerrainSource by cached {
			override fun derive(sectionKey: Long, table: BlockPhysicsTable): ImmutableSnapshotSection? {
				var section = cached.derive(sectionKey, table) ?: return null
				val z = SectionPos.z(sectionKey)
				if (SectionPos.y(sectionKey) != -4 || SectionPos.x(sectionKey) != 0 || z !in 0..1) return section
				val states = cache.loadChunk(0, z)?.states?.get(0) ?: return section
				for (x in 0..15) for (localZ in 0..15) for (y in 0..14) {
					val state = states.get(x, y, localZ)
					if (!state.`is`(Blocks.WATER)) continue
					check(state.fluidState.isSource) { "Flowing water on the course" }
					val height = if (states.get(x, y + 1, localZ).`is`(Blocks.WATER)) 1f else state.fluidState.ownHeight
					val water = SnapshotBlockPhysics(Shapes.empty(), coarseVoxel = CoarseVoxel.WATER, water = WaterPhysics(height, Vec3.ZERO))
					section = section.with(x, y, localZ, water)
				}
				return section
			}
		}
	}

	@Test
	fun cachedMapStartup() = startup(
		Stance(34, 202, -173), Stance(-102, 142, 112), Rotation.ZERO,
		listOf(0.4, 0.37514).map { PlayerPhysicsProfile(it, 0.3, 0.08, 0.42, 0.6, 0.0, false, 0.6, 1.8) },
	)

	@Test
	fun cachedLobbyStartup() = startup(
		Stance(-49, 200, -122), Stance(-98, 142, 111), Rotation(-90.0, 0.0),
		listOf(PlayerPhysicsProfile(0.346256, 0.3, 0.08, 0.42, 1.2, 0.6, false, 0.6, 1.8)),
		learn = true,
	)

	private fun startup(start: Stance, goal: Stance, facing: Rotation, profiles: List<PlayerPhysicsProfile>, learn: Boolean = false) {
		val source = System.getenv("NEOPATH_BENCHMARK_CHUNKS")
		assumeTrue("Set NEOPATH_BENCHMARK_CHUNKS to the issue #13 chunks directory", !source.isNullOrBlank())
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		check(File(source).copyRecursively(folder.root.resolve("chunks")))
		val options = SimpleMoveOptions(
			jumpPenaltyTicks = 20.0, maxWalkOffDepth = SimpleMoveOptions.FULL_WALK_OFF_DEPTH,
			maxDropSpan = SimpleMoveOptions.FULL_DROP_SPAN, maxJumpDrop = SimpleMoveOptions.FULL_JUMP_DROP,
		)
		CoarsePlanningState.prewarm(options)
		val bounds = SimulationSnapshotBounds(-256, 0, -320, 191, 255, 271)
		TerrainDiskCache(folder.root.toPath(), 0, 16, 4903).use { cache ->
			repeat(3) { run ->
				val begin = System.nanoTime()
				fun elapsed() = (System.nanoTime() - begin) / 1e6
				val world = PathingWorld(bounds, CachedSource(cache, if (learn) cache.navigation else null), options.hazards)
				val leg = CoarsePlanningState(world.snapshot, options, start, goal)
				CoarseService(world, listOf(goal), { listOf(leg) }, listOf(start), 250_000, startupOptions = options).use { service ->
					service.start()
					fun awaitStart() = requireNotNull(service.awaitRoute(0, start, { elapsed() > 8400 }))
					val frame = awaitStart()
					check(frame.provisional && frame.route.goal == goal)
					println("BENCH run=$run nodes=${frame.route.nodes.size} cost=${frame.route.lowerBoundTicks} routeMs=${elapsed()} ${world.terrainLedger()}")
					for (profile in profiles) {
						check(awaitStart() === frame)
						certify(service, world, frame, profile, Vec3(start.x + 0.5, start.y.toDouble(), start.z + 0.5), facing, ::elapsed)
					}
				}
				world.close()
			}
		}
	}

	private fun certify(
		service: CoarseService, world: PathingWorld, frame: CoarseService.Frame,
		profile: PlayerPhysicsProfile, position: Vec3, facing: Rotation, elapsed: () -> Double,
	) {
		val simulationStart = elapsed()
		val initial = MovementSimulationState.synthetic(profile, position, facing)
		var published = false
		CoarseFollower(service, world, world.snapshot, 0, frame).use { follower ->
			walkHorizon(
				frame.route, service.moves, initial, profile, world.snapshot,
				MotionConstraints(jumpPenaltyTicks = 20.0, maxYawDegreesPerFrame = 40.0, sprintModes = listOf(false)),
				publish = { path, _ ->
					if (frame.route.goal != frame.goal) check(path.partial && path.finalGoal == frame.goal)
					check(path.plan.frames.any { it.state.position.distanceToSqr(initial.position) > 0.01 })
					println("BENCH speed=${profile.movementSpeed} jumpBoost=${profile.jumpBoostVelocityModifier} certifiedMs=${elapsed()} simulationMs=${elapsed() - simulationStart} frames=${path.plan.frames.size}")
					published = true
				},
				started = System.currentTimeMillis(), cancelled = { published || elapsed() > 8400 },
				world = follower, field = follower.field, legs = follower, parallelism = 2,
			)
		}
		check(published && elapsed() <= 8400) { "Certification exceeded the startup budget at speed ${profile.movementSpeed}" }
	}

	@Test
	fun cachedLobbyCrossingsSurviveReopenAndRefineNewEndpoints() {
		val source = System.getenv("NEOPATH_BENCHMARK_CHUNKS")
		assumeTrue("Set NEOPATH_BENCHMARK_CHUNKS to the lobby chunks directory", !source.isNullOrBlank())
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		check(File(source).copyRecursively(folder.root.resolve("chunks")))
		val options = SimpleMoveOptions(
			jumpPenaltyTicks = 20.0, maxWalkOffDepth = SimpleMoveOptions.FULL_WALK_OFF_DEPTH,
			maxDropSpan = SimpleMoveOptions.FULL_DROP_SPAN, maxJumpDrop = SimpleMoveOptions.FULL_JUMP_DROP,
		)
		val start = Stance(-49, 200, -122)
		val goal = Stance(-98, 142, 111)
		val bounds = SimulationSnapshotBounds(-256, 0, -320, 191, 255, 271)
		TerrainDiskCache(folder.root.toPath(), 0, 16, 4903).use { cache ->
			val world = PathingWorld(bounds, CachedSource(cache), options.hazards)
			try {
				val moves = CoarsePlanningState.libraryFor(options)
				val planner = CoarsePlanner(world.snapshot, moves, start, goal)
				val guide = requireNotNull(planner.initialRoute(start, world.revision) { false })
				cache.navigation.remember(guide.nodes)
				cache.flush()
				val index = NavigationCache(folder.root.toPath().resolve("navigation.bin"))
				for ((from, to) in listOf(start to goal, start.offset(0, 0, 1) to goal.offset(1, 0, 0))) {
					val began = System.nanoTime()
					val nodes = requireNotNull(index.find(from, to, approach = true))
					val restored = requireNotNull(restoreGuidance(world.snapshot, moves, nodes, to, world.revision, parallel = true) { false })
					check(restored.nodes.first() == from && restored.goal == to)
					if (from == start && to == goal) check(restored.lowerBoundTicks <= guide.lowerBoundTicks + 1e-6)
					check(restored.edges.all { it.standingStart && it.flips.isEmpty() })
					println("BENCH restored $from -> $to nodes=${nodes.size} elapsedMs=${(System.nanoTime() - began) / 1e6}")
				}
			} finally {
				world.close()
			}
		}
	}

	@Test
	fun longLobbyDescentWithoutHints() = offlineStartup(Stance(-25, 200, -121), saved = false)

	@Test
	fun mediumLobbyStartWithoutHints() = offlineStartup(Stance(-33, 202, -103), saved = false, goal = Stance(-79, 200, -122), expectForward = true)

	@Test
	fun blockedLobbyStartWithoutHints() = offlineStartup(
		Stance(-34, 212, -96), saved = false, retry = true,
		position = Vec3(-33.30000001192093, 212.0, -95.36709864608642),
	)

	@Test
	fun changedLobbyStartWithoutHints() = offlineStartup(Stance(-33, 202, -103), saved = false, retry = true)

	@Test
	fun savedLobbyStart() = offlineStartup(Stance(-74, 200, -121), saved = true)

	@Test
	fun uphillLobbyStartWithoutHints() = offlineStartup(Stance(-127, 149, 19), saved = false, goal = Stance(-79, 200, -122))

	private fun offlineStartup(
		start: Stance, saved: Boolean, goal: Stance = Stance(-98, 142, 111),
		retry: Boolean = false, expectForward: Boolean = false,
		position: Vec3 = Vec3(start.x + 0.5, start.y.toDouble(), start.z + 0.5),
	) {
		val source = System.getenv("NEOPATH_OFFLINE_CHUNKS")?.let(::File)
		assumeTrue("Requires the offline lobby chunks", source?.isDirectory == true)
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		check(source!!.copyRecursively(folder.root.resolve("chunks")))
		val expected = if (saved) {
			val navigation = source.parentFile.resolve("navigation.bin")
			assumeTrue("Requires recorded lobby routes", navigation.isFile)
			val route = NavigationCache(navigation.copyTo(folder.root.resolve("navigation.bin")).toPath()).find(start, goal, approach = true)
			assumeTrue("Requires a saved route from $start", route != null)
			route
		} else null
		val bounds = SimulationSnapshotBounds(-256, -64, -320, 191, 319, 271)
		val options = SimpleMoveOptions(
			jumpPenaltyTicks = 20.0, maxWalkOffDepth = SimpleMoveOptions.FULL_WALK_OFF_DEPTH,
			maxDropSpan = SimpleMoveOptions.FULL_DROP_SPAN, maxJumpDrop = SimpleMoveOptions.FULL_JUMP_DROP,
		)
		CoarsePlanningState.prewarm(options)
		TerrainDiskCache(folder.root.toPath(), -4, 24, 4903).use { cache ->
			val navigation = if (saved) cache.navigation else null
			val begin = System.nanoTime()
			fun elapsed() = (System.nanoTime() - begin) / 1e6
			val world = PathingWorld(bounds, CachedSource(cache, navigation, minSectionY = -4), options.hazards)
			try {
				CoarseService(world, listOf(goal), {
					listOf(CoarsePlanningState(world.snapshot, options, start, goal))
				}, listOf(start), 250_000, startupOptions = options).use { service ->
					service.start()
					val initial = requireNotNull(service.awaitRoute(0, start, { elapsed() > 8400 }))
					val frame = if (retry) {
						check(service.alternate(0, start, initial) { true } == null)
						requireNotNull(service.alternate(0, start, initial) { elapsed() > 8400 })
					} else initial
					check(frame.route.nodes.first() == start && frame.route.goal == goal)
					val name = if (expectForward) "mediumStart" else if (saved) "savedStart" else if (goal.y > start.y) "uphillStart" else "changedStart"
					if (goal.y > start.y || expectForward) check(frame.provisional)
					println("BENCH $name start=$start nodes=${frame.route.nodes.size} routeMs=${elapsed()}")
					val profile = PlayerPhysicsProfile(0.346256, 0.3, 0.08, 0.42, 1.2, 0.6, false, 0.6, 1.8)
					certify(service, world, frame, profile, position, Rotation.ZERO, ::elapsed)
					if (saved) check(frame.route.nodes == expected)
				}
			} finally {
				world.close()
			}
		}
	}

	/** Replay the teleport retry using a private copy of the singleplayer navigation index. */
	@Test
	fun repeatedLobbyGuidance() {
		val source = System.getenv("NEOPATH_OFFLINE_CHUNKS")?.let(::File)
		val navigation = source?.parentFile?.resolve("navigation.bin")
		assumeTrue("Requires the recorded offline lobby route", navigation?.isFile == true)
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		check(source!!.copyRecursively(folder.root.resolve("chunks")))
		navigation!!.copyTo(folder.root.resolve("navigation.bin"))
		val start = Stance(-79, 200, -122)
		val goal = Stance(-98, 142, 111)
		val bounds = SimulationSnapshotBounds(-256, -64, -320, 191, 319, 271)
		val options = SimpleMoveOptions(
			jumpPenaltyTicks = 20.0, maxWalkOffDepth = SimpleMoveOptions.FULL_WALK_OFF_DEPTH,
			maxDropSpan = SimpleMoveOptions.FULL_DROP_SPAN, maxJumpDrop = SimpleMoveOptions.FULL_JUMP_DROP,
		)
		CoarsePlanningState.prewarm(options)
		TerrainDiskCache(folder.root.toPath(), -4, 24, 4903).use { cache ->
			val saved = cache.navigation.find(start, goal)
			assumeTrue("Requires the recorded start and destination", saved != null && saved.size >= 24)
			val starts = saved!!.distinct().take(20)
			check(starts.size == 20)
			val fresh = System.getenv("NEOPATH_FRESH_ROUTES") == "1"
			for (learned in if (fresh) listOf(true, false) else listOf(true)) {
				val samples = starts.mapIndexed { index, from ->
					val begin = System.nanoTime()
					fun elapsed() = (System.nanoTime() - begin) / 1e6
					val sourceCopy = CachedSource(cache, if (learned) cache.navigation else null, minSectionY = -4)
					val world = PathingWorld(bounds, sourceCopy, options.hazards)
					try {
						val service = CoarseService(world, listOf(goal), {
							listOf(CoarsePlanningState(world.snapshot, options, from, goal))
						}, listOf(from), 250_000, startupOptions = options)
						service.use {
							it.start()
							val frame = requireNotNull(it.awaitRoute(0, from, { elapsed() > 8400 })) { "No route from $from" }
							val ms = elapsed()
							check(frame.route.nodes.first() == from && frame.route.goal == goal)
							check(frame.provisional && frame.route.edges.all { edge -> edge.standingStart && edge.flips.isEmpty() })
							println("BENCH retry=$index learned=$learned start=$from nodes=${frame.route.nodes.size} routeMs=$ms")
							ms
						}
					} finally {
						world.close()
					}
				}.sorted()
				println("BENCH learned=$learned n=20 medianMs=${(samples[9] + samples[10]) / 2} p95Ms=${samples[18]} maxMs=${samples.last()}")
			}
			// Hide the section of the route that failed on both 1.1.6 retries.
			// The requested goal is outside the visible terrain. A verified
			// prefix can start movement, but must never signal arrival.
			val cached = CachedSource(cache, cache.navigation, -4)
			val visible = java.util.concurrent.atomic.AtomicBoolean()
			val limited = object : TerrainSource by cached {
				override fun isReadable(chunkX: Int, chunkZ: Int) = (visible.get() || chunkZ < 3) && cached.isReadable(chunkX, chunkZ)
				override fun mayLoad(chunkX: Int, chunkZ: Int) = true
				override fun derive(sectionKey: Long, table: BlockPhysicsTable) =
					if (visible.get() || SectionPos.z(sectionKey) < 3) cached.derive(sectionKey, table) else null
			}
			val partialWorld = PathingWorld(bounds, limited, options.hazards)
			val unblock = java.util.concurrent.CountDownLatch(1)
			val partialService = CoarseService(partialWorld, listOf(goal), {
				unblock.await(10, java.util.concurrent.TimeUnit.SECONDS)
				emptyList()
			}, listOf(start), 250_000, startupOptions = options)
			try {
				val begin = System.nanoTime()
				fun elapsed() = (System.nanoTime() - begin) / 1e6
				partialService.start()
				val prefix = requireNotNull(partialService.awaitRoute(0, start, { elapsed() > 2500 }))
				check(prefix.provisional && prefix.goal == goal && prefix.route.goal != goal)
				check(prefix.route.nodes.size in 24 until saved.size)
				check(prefix.route.nodes == saved.take(prefix.route.nodes.size) && prefix.route.nodes.all { it.z < 48 })
				check(cache.navigation.find(start, goal) == saved)
				println("BENCH missingTerrain nodes=${prefix.route.nodes.size} routeMs=${elapsed()}")
				val profile = PlayerPhysicsProfile(0.346256, 0.3, 0.08, 0.42, 1.2, 0.6, false, 0.6, 1.8)
				certify(partialService, partialWorld, prefix, profile, Vec3(-78.01, 200.0, -121.48), Rotation(147.49, 6.74), ::elapsed)
				CoarseFollower(partialService, partialWorld, partialWorld.snapshot, 0, prefix).use { follower ->
					visible.set(true)
					for (chunk in saved.filter { it.z >= 48 }.map { it.x shr 4 to (it.z shr 4) }.distinct()) {
						partialWorld.onChunkLoaded(chunk.first, chunk.second)
					}
					check(follower.await(50))
					val complete = requireNotNull(partialService.frame(0))
					check(complete.route.nodes == saved && complete.goal == goal && complete.sequence > prefix.sequence)
				}
			} finally {
				partialService.close()
				unblock.countDown()
				partialWorld.close()
			}
			// Inject the missing first lookup while the reverse graph stays blocked.
			// Use the teleport position and rotation from the second command.
			for (boost in listOf(0.0, 0.6)) {
				val hints = NavigationCache(folder.root.toPath().resolve("late-$boost.bin"))
				val release = java.util.concurrent.CountDownLatch(1)
				val begin = System.nanoTime()
				fun elapsed() = (System.nanoTime() - begin) / 1e6
				val world = PathingWorld(bounds, CachedSource(cache, hints, -4), options.hazards)
				val service = CoarseService(world, listOf(goal), {
					hints.remember(saved)
					release.await(10, java.util.concurrent.TimeUnit.SECONDS)
					emptyList()
				}, listOf(start), 250_000, startupOptions = options)
				try {
					service.start()
					val frame = requireNotNull(service.awaitRoute(0, start, { elapsed() > 8400 }))
					check(frame.route.nodes == saved)
					println("BENCH blockedGraph jumpBoost=$boost routeMs=${elapsed()}")
					val profile = PlayerPhysicsProfile(0.346256, 0.3, 0.08, 0.42, 1.2, boost, false, 0.6, 1.8)
					certify(service, world, frame, profile, Vec3(-78.01, 200.0, -121.48), Rotation(147.49, 6.74), ::elapsed)
				} finally {
					service.close()
					release.countDown()
					world.close()
				}
			}
		}
	}

	/** Replay short input sequences on the singleplayer copy of the lobby, including its negative build height. */
	@Test
	fun offlineLobbyMovement() {
		val source = System.getenv("NEOPATH_OFFLINE_CHUNKS")
		assumeTrue("Set NEOPATH_OFFLINE_CHUNKS to the offline lobby chunks directory", !source.isNullOrBlank())
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		check(File(source).copyRecursively(folder.root.resolve("chunks")))
		val bounds = SimulationSnapshotBounds(-128, -64, -208, 31, 319, -33)
		TerrainDiskCache(folder.root.toPath(), -4, 24, 4903).use { cache ->
			val world = PathingWorld(bounds, CachedSource(cache, minSectionY = -4), SimpleMoveOptions().hazards)
			try {
				val profile = PlayerPhysicsProfile(0.1, 0.3, 0.08, 0.42, 0.6, 0.0, false, 0.6, 1.8)
				val start = Vec3(-48.5, 200.0, -121.5)
				val inputs = List(48) { i ->
					List(20) { tick ->
						MovementSimulationInput(forward = 1.0, sprint = i % 2 == 0, jump = tick == i % 4 && i % 4 != 0)
					}
				}
				val starts = inputs.indices.map { MovementSimulationState.synthetic(profile, start, Rotation(it * 7.5, 0.0)) }
				val tracked = world.snapshot.trackingView()
				for (i in inputs.indices) {
					val reference = MovementSimulator(profile, tracked, starts[i])
					val actual = MovementSimulator(profile, world.snapshot, starts[i])
					for (input in inputs[i]) check(reference.tickMovement(input) == actual.tickMovement(input))
				}
				val runs = System.getenv("NEOPATH_PROFILE_RUNS")?.toIntOrNull() ?: return
				repeat(runs) { run ->
					var checksum = 0.0
					val began = System.nanoTime()
					repeat(100) {
						for (i in inputs.indices) {
							val sim = MovementSimulator(profile, world.snapshot, starts[i])
							for (input in inputs[i]) checksum += sim.tickMovement(input).position.x
						}
					}
					val frames = 100 * inputs.sumOf { it.size }
					println("BENCH offline run=$run frames=$frames ms=${(System.nanoTime() - began) / 1e6} checksum=$checksum")
				}
			} finally {
				world.close()
			}
		}
	}

	private class CachedSource(
		val cache: TerrainDiskCache,
		override val navigation: NavigationCache? = null,
		val minSectionY: Int = 0,
	) : TerrainSource {
		override fun isReadable(chunkX: Int, chunkZ: Int) = cache.hasChunk(chunkX, chunkZ)
		override fun mayLoad(chunkX: Int, chunkZ: Int) = false
		override fun derive(sectionKey: Long, table: BlockPhysicsTable): ImmutableSnapshotSection? {
			val x = SectionPos.x(sectionKey)
			val y = SectionPos.y(sectionKey)
			val z = SectionPos.z(sectionKey)
			val chunk = cache.loadChunk(x, z) ?: return null
			val states = chunk.states[y - minSectionY] ?: return ImmutableSnapshotSection.uniform(SnapshotBlockPhysics.AIR)
			return SectionDerivation.derive(states, table, x * 16, y * 16, z * 16, EmptyBlockGetter.INSTANCE)
		}
		override fun physicsAt(x: Int, y: Int, z: Int, table: BlockPhysicsTable) = null
		override fun chunkFlags(chunkX: Int, chunkZ: Int, table: BlockPhysicsTable) = cache.flags
		override fun readableFlags(table: BlockPhysicsTable) = cache.flags
		override fun forEachReadableChunk(action: (Int, Int) -> Unit) = cache.forEachChunk(action)
		override fun attach(chunkX: Int, chunkZ: Int) = false
		override fun detach(chunkX: Int, chunkZ: Int, sections: Array<LevelChunkSection>?) = longArrayOf()
		override val playerChunkX = 2
		override val playerChunkZ = -11
		override val viewDistance = 8
		override fun isOnClientThread() = false
	}
}
