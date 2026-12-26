package com.nekiplay.neopathfinder.pathing.session

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.store.NavigationCache
import com.nekiplay.neopathfinder.pathing.world.streaming.FlatSource
import com.nekiplay.neopathfinder.pathing.world.snapshot.BlockPhysicsTable
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StartupRetryTest {
	@get:Rule val folder = TemporaryFolder()
	private val nodes = List(81) { Stance(it, 0, 0) }

	private fun blockedGraph(onRead: () -> Unit = {}, check: (CoarseService, NavigationCache) -> Unit) {
		val source = object : FlatSource() {
			override fun derive(sectionKey: Long, table: BlockPhysicsTable) =
				super.derive(sectionKey, table).also { onRead() }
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
