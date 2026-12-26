package com.nekiplay.neopathfinder.pathing.session

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanningState
import com.nekiplay.neopathfinder.pathing.coarse.SpeedClass
import com.nekiplay.neopathfinder.pathing.world.store.NavigationCache
import com.nekiplay.neopathfinder.pathing.world.streaming.FlatSource
import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import com.nekiplay.neopathfinder.pathing.world.snapshot.ImmutableSnapshotSection
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import net.minecraft.core.SectionPos
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StartupRetryTest {
	@get:Rule val folder = TemporaryFolder()
	private val nodes = List(81) { Stance(it, 0, 0) }

	private fun blockedGraph(
		onRead: () -> Unit = {},
		goalBlocked: Boolean? = null,
		check: (CoarseService, NavigationCache) -> Unit,
	) {
		val source = object : FlatSource() {
			override fun derive(sectionKey: Long, table: BlockPhysicsTable): ImmutableSnapshotSection? {
				onRead()
				if (goalBlocked != null && SectionPos.x(sectionKey) == nodes.last().x shr 4) {
					return if (goalBlocked) ImmutableSnapshotSection.uniform(SnapshotBlockPhysics.FULL_CUBE) else null
				}
				return super.derive(sectionKey, table)
			}
			override val navigation = NavigationCache(folder.root.toPath().resolve("navigation.bin"))
		}
		val building = CountDownLatch(1)
		val release = CountDownLatch(1)
		val service = CoarseService(source.world(), listOf(nodes.last()), {
			building.countDown()
			release.await(10, TimeUnit.SECONDS)
			emptyList()
		}, listOf(nodes.first()), 250_000, startupOptions = SimpleMoveOptions())
		try {
			service.start()
			assertTrue(building.await(5, TimeUnit.SECONDS))
			assertNull(service.frame(0))
			check(service, source.navigation)
			assertEquals(1L, release.count)
		} finally {
			service.close()
			release.countDown()
		}
	}

	@Test
	fun parkedGraphResumesFromNewStartWithPendingTerrain() {
		val world = FlatSource().world()
		val options = SimpleMoveOptions()
		val state = CoarsePlanningState(world.snapshot, options, nodes.first(), nodes.last())
		val service = CoarseService(world, listOf(state), listOf(nodes.first()), 250_000)
		try {
			service.park()
			service.start()
			world.onChunkLoaded(1, 0)
			assertTrue(world.revision > 0)
			service.retarget(0, nodes[48])
			assertNull(service.awaitFrame(0, 200))
			assertEquals(nodes.last(), state.goal)
			service.resume(nodes[12])
			val frame = requireNotNull(service.awaitFrame(0, 5000))
			assertEquals(nodes[12], frame.start)
			assertEquals(nodes[48], frame.route.goal)
			assertEquals(world.revision, frame.route.snapshotRevision)
		} finally {
			service.close()
			world.close()
		}
	}

	@Test
	fun slowInitialLookupDefersDuplicateValidationButCannotBlockRecovery() {
		val waiting = Thread.currentThread()
		val entered = CountDownLatch(1)
		val release = CountDownLatch(1)
		val cache = NavigationCache(folder.root.toPath().resolve("navigation.bin"))
		cache.remember(nodes)
		val source = object : FlatSource() {
			override val navigation: NavigationCache
				get() {
					if (Thread.currentThread() !== waiting) {
						entered.countDown()
						release.await(5, TimeUnit.SECONDS)
					}
					return cache
				}
		}
		val world = source.world()
		val service = CoarseService(world, listOf(nodes.last()), { emptyList() },
			listOf(nodes.first()), 250_000, startupOptions = SimpleMoveOptions())
		try {
			service.start()
			assertTrue(entered.await(5, TimeUnit.SECONDS))
			val began = System.nanoTime()
			val frame = requireNotNull(service.awaitRoute(0, nodes.first(), { System.nanoTime() - began > 3_000_000_000L }))
			assertTrue(frame.publishedNanos - began >= CoarseService.RETRY_DELAY_NANOS + CoarseService.RESTORE_BUDGET_NANOS)
			assertEquals(nodes, frame.route.nodes)
			assertEquals(1L, release.count)
		} finally {
			service.close()
			release.countDown()
			world.close()
		}
	}

	@Test
	fun restoresLateHintAndChangedStartBeforeGraphIsReady() = blockedGraph { service, navigation ->
		navigation.remember(nodes)
		val deadline = System.nanoTime() + 4_000_000_000L
		for (index in listOf(0, 10)) {
			val frame = requireNotNull(service.awaitRoute(0, nodes[index], { System.nanoTime() > deadline }))
			assertTrue(frame.provisional)
			assertEquals(nodes.drop(index), frame.route.nodes)
		}
		assertNotNull(service.moves)
		assertNull(service.awaitRoute(0, nodes[10], { true }, requireSettled = true))
	}

	@Test
	fun cancellationDuringRetryDoesNotPublish() {
		val cancelled = java.util.concurrent.atomic.AtomicBoolean()
		blockedGraph(onRead = { cancelled.set(true) }) { service, navigation ->
			navigation.remember(nodes)
			val deadline = System.nanoTime() + 4_000_000_000L
			assertNull(service.awaitRoute(0, nodes.first(), { cancelled.get() || System.nanoTime() > deadline }))
			assertTrue(cancelled.get())
			assertNull(service.frame(0))
		}
	}

	@Test
	fun missingOrSolidGoalCannotBeRecoveredFromAHint() {
		for (blocked in listOf(false, true)) {
			val reads = java.util.concurrent.atomic.AtomicInteger()
			blockedGraph(onRead = { reads.incrementAndGet() }, goalBlocked = blocked) { service, navigation ->
				navigation.remember(nodes)
				val deadline = System.nanoTime() + 800_000_000L
				assertNull(service.awaitRoute(0, nodes.first(), { System.nanoTime() >= deadline }))
				assertTrue(reads.get() > 0)
				assertNull(service.frame(0))
			}
		}
	}

	@Test
	fun changedStartRefreshesAPartialFieldWhenTheGoalIsVisible() {
		val source = object : FlatSource() {
			override val navigation = NavigationCache(folder.root.toPath().resolve("navigation.bin"))
			var visible = false
			override fun isReadable(chunkX: Int, chunkZ: Int) = visible || chunkX < 4
		}
		val world = source.world()
		val service = CoarseService(world, listOf(nodes.last()), { error("Unexpected graph access") },
			listOf(nodes.first()), 250_000, startupOptions = SimpleMoveOptions())
		try {
			source.navigation.remember(nodes)
			val deadline = System.nanoTime() + 3_000_000_000L
			val partial = requireNotNull(service.awaitRoute(0, nodes.first(), { System.nanoTime() >= deadline }))
			assertNotEquals(partial.route.goal, partial.goal)
			assertTrue(partial.labels.maps(nodes[10]))
			source.visible = true
			val full = requireNotNull(service.resumable(0, nodes[10], SpeedClass.STOPPED, world.snapshot) { false })
			assertEquals(nodes.drop(10), full.route.nodes)
			assertEquals(nodes.last(), full.goal)
		} finally {
			service.close()
			world.close()
		}
	}

	@Test
	fun freshRetryRespectsRetargetAndSettledOnlyWaits() = blockedGraph { service, _ ->
		val deadline = System.nanoTime() + 4_000_000_000L
		val frame = requireNotNull(service.awaitRoute(0, nodes.first(), { System.nanoTime() > deadline }))
		assertEquals(nodes.last(), frame.route.goal)
		service.retarget(0, nodes[64])
		assertNull(service.frame(0))
		val stop = System.nanoTime() + 600_000_000L
		assertNull(service.awaitRoute(0, nodes.first(), { System.nanoTime() > stop }, requireSettled = true))
		assertNull(service.frame(0))
		val replacement = requireNotNull(service.awaitRoute(0, nodes.first(), { System.nanoTime() > deadline }))
		assertEquals(nodes[64], replacement.route.goal)
		assertTrue(replacement.sequence > frame.sequence)
	}
}
