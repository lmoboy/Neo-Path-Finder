package com.nekiplay.neopathfinder.pathing.coarse

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulator
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.session.CoarseFollower
import com.nekiplay.neopathfinder.pathing.session.CoarseService
import com.nekiplay.neopathfinder.pathing.session.walkHorizon
import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.snapshot.SectionDerivation
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.store.TerrainDiskCache
import com.nekiplay.neopathfinder.pathing.world.store.NavigationCache
import com.nekiplay.neopathfinder.pathing.world.streaming.PathingWorld
import com.nekiplay.neopathfinder.pathing.world.streaming.TerrainSource
import net.minecraft.SharedConstants
import net.minecraft.core.SectionPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.phys.Vec3
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Optional issue #13 replay. Measures first certification, excluding the client tick and server. */
class CachedMapStartupTest {
	@get:Rule val folder = TemporaryFolder()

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
						val simulationStart = elapsed()
						val initial = MovementSimulationState.synthetic(profile, Vec3(start.x + 0.5, start.y.toDouble(), start.z + 0.5), facing)
						var published = false
						CoarseFollower(service, world, world.snapshot, 0, frame).use { follower ->
							walkHorizon(
								frame.route, leg.planner, initial, profile, world.snapshot,
								MotionConstraints(jumpPenaltyTicks = 20.0, maxYawDegreesPerFrame = 40.0, sprintModes = listOf(false)),
								publish = { path, _ ->
									check(path.plan.frames.any { it.state.position.distanceToSqr(initial.position) > 0.01 })
									println("BENCH speed=${profile.movementSpeed} certifiedMs=${elapsed()} simulationMs=${elapsed() - simulationStart} frames=${path.plan.frames.size}")
									published = true
								},
								started = System.currentTimeMillis(), cancelled = { published || elapsed() > 8400 },
								world = follower, field = follower.field, legs = follower, parallelism = 2,
							)
						}
						check(published && elapsed() <= 8400) { "Certification exceeded the startup budget at speed ${profile.movementSpeed}" }
					}
				}
				world.close()
			}
		}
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
