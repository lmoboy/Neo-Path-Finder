package com.nekiplay.neopathfinder.pathing.session

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.lambda.Lambda
import com.nekiplay.neopathfinder.pathing.coarse.approachRoute
import com.nekiplay.neopathfinder.pathing.coarse.canWalkOntoRoute
import com.nekiplay.neopathfinder.pathing.coarse.forwardRoute
import com.nekiplay.neopathfinder.pathing.coarse.initialRoute
import com.nekiplay.neopathfinder.pathing.coarse.restoreKnownPrefix
import com.nekiplay.neopathfinder.pathing.coarse.restoreOrRepair
import com.nekiplay.neopathfinder.pathing.coarse.ChunkCorridor
import com.nekiplay.neopathfinder.pathing.coarse.ChunkRoutes
import com.nekiplay.neopathfinder.pathing.coarse.straightWalk
import com.nekiplay.neopathfinder.pathing.coarse.walkLabels
import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanner
import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanningState
import com.nekiplay.neopathfinder.pathing.coarse.CoarseRoutePlan
import com.nekiplay.neopathfinder.pathing.coarse.FallEdges
import com.nekiplay.neopathfinder.pathing.coarse.FieldLabels
import com.nekiplay.neopathfinder.pathing.coarse.SharedEdges
import com.nekiplay.neopathfinder.pathing.coarse.SimpleMoveLibrary
import com.nekiplay.neopathfinder.pathing.coarse.SpeedClass
import com.nekiplay.neopathfinder.pathing.core.PLANNER_THREAD_PRIORITY
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.debug.PlanningDebugChannel
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.streaming.PathingWorld
import net.minecraft.world.phys.Vec3
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

private val LOG = Lambda.LOG

internal class CoarseService(
	private val world: PathingWorld?,
	goals: List<Stance>,
	private val buildLegs: () -> List<CoarsePlanningState>,
	starts: List<Stance>,
	val expansionBudget: Int,
	private val expandsField: Boolean = true,
	private val requestedNanos: Long = System.nanoTime(),
	private val startupOptions: SimpleMoveOptions? = null,
) : AutoCloseable {
	constructor(
		world: PathingWorld?,
		legs: List<CoarsePlanningState>,
		starts: List<Stance>,
		expansionBudget: Int,
		expandsField: Boolean = true,
	) : this(world, legs.map { it.goal }, { legs }, starts, expansionBudget, expandsField)

	class Frame(
		val sequence: Long,
		val start: Stance,
		val goal: Stance,
		val route: CoarseRoutePlan,
		val labels: FieldLabels,
		val anchorCount: Int,
		val publishedNanos: Long,
		val provisional: Boolean = false,
	)

	private class Request(val leg: Int, val stance: Stance, val speed: SpeedClass, val waiting: Boolean)

	private class Failure(val start: Stance, val reason: String)

	private val goals = goals.toTypedArray()

	private val retargets = HashMap<Int, Stance>()

	private val lock = ReentrantLock()
	private val published = lock.newCondition()
	private val frames = arrayOfNulls<Frame>(goals.size)
	private val failures = arrayOfNulls<Failure>(goals.size)
	private var request: Request? = null

	private val events = world?.subscribe()
	private val starts = starts.toTypedArray()
	private val speeds = Array(goals.size) { SpeedClass.STOPPED }
	private val dirty = BooleanArray(goals.size) { true }
	// A start the search cannot reach is usually a stale world snapshot around the player
	// rather than a genuinely walled-in spot, so rebuild before giving up on the path.
	private val startRecoveries = IntArray(goals.size)

	@Volatile
	private var built: List<CoarsePlanningState>? = null

	private val legs: List<CoarsePlanningState> get() = built ?: build()

	private fun build(): List<CoarsePlanningState> = synchronized(this) { built ?: buildLegs().also { built = it } }
	private var revision = 0L
	private val settledRevisions = AtomicLongArray(goals.size)

	private val backlogs = BooleanArray(goals.size)
	private var sequence = 0L
	private var settled = -1

	@Volatile
	private var closed = false

	@Volatile
	private var parked = false

	private class InitialLookup(val start: Stance, val goal: Stance)

	@Volatile
	private var initialLookup: InitialLookup? = null

	@Volatile
	private var approachChecked = false

	@Volatile
	private var settling: PhaseTimings? = null

	@Volatile
	private var settlingLeg = -1

	val legCount: Int get() = goals.size

	val moves: SimpleMoveLibrary get() = startupOptions?.let { CoarsePlanningState.libraryFor(it) } ?: legs.first().planner.moves

	fun goal(leg: Int): Stance = lock.withLock { goals[leg] }

	fun retarget(leg: Int, goal: Stance) = lock.withLock {
		if (goals[leg] == goal) return@withLock
		goals[leg] = goal
		retargets[leg] = goal
		frames[leg] = null
		failures[leg] = null
		published.signalAll()
	}

	fun start() {
		Thread(::run, "NeoPathfinder-PathPlanner-coarse").apply {
			isDaemon = true
			priority = if (elevated(starts.first(), goals.first())) Thread.NORM_PRIORITY else PLANNER_THREAD_PRIORITY
		}.start()
	}

	override fun close() {
		closed = true
		events?.close()
		lock.withLock { published.signalAll() }
	}

	// World events keep accumulating in the subscription. Drain them before
	// the next repair, once the new command has supplied its actual start.
	fun park() = lock.withLock {
		parked = true
	}

	fun resume(start: Stance) = lock.withLock {
		if (!parked || closed) return@withLock
		request = Request(0, start, SpeedClass.STOPPED, waiting = true)
		parked = false
		published.signalAll()
	}

	fun follow(leg: Int, stance: Stance, speed: SpeedClass, waiting: Boolean = false) = lock.withLock {
		val current = request
		if (current == null || current.leg != leg || current.stance != stance || current.speed != speed || current.waiting != waiting) {
			request = Request(leg, stance, speed, waiting)
		}
	}

	fun frame(leg: Int): Frame? = lock.withLock { frames[leg] }

	fun activity(): String = buildString {
		val leg = lock.withLock { request }?.leg ?: 0
		val active = settling
		if (active == null) append("idle") else {
			append("settling leg ").append(settlingLeg).append(" for ").append(active.elapsedMillis).append(" ms")
			active.current?.let { append(" (").append(it).append(')') }
		}
		val (framed, failed) = lock.withLock { frames[leg] to failures[leg] }
		if (framed == null) append(", no frame for leg ").append(leg) else {
			append(", leg ").append(leg).append(" frame #").append(framed.sequence)
			append(' ').append((System.nanoTime() - framed.publishedNanos) / 1_000_000L).append(" ms old from ").append(framed.start)
			append(", route ").append(framed.route.nodes.size).append(" nodes to ").append(framed.route.goal)
		}
		failed?.let { append(", failure from ").append(it.start).append(": ").append(it.reason) }
	}

	fun awaitFrame(leg: Int, timeoutMillis: Long, accept: (Frame) -> Boolean = { true }): Frame? = lock.withLock {
		var remaining = timeoutMillis * 1_000_000L
		var frame = standing(leg)?.takeIf(accept)
		while (frame == null && !closed && remaining > 0L) {
			remaining = published.awaitNanos(remaining)
			frame = standing(leg)?.takeIf(accept)
		}
		frame
	}

	private fun standing(leg: Int): Frame? = frames[leg]?.takeUnless { failures[leg]?.start == it.start }

	fun awaitLeg(leg: Int): Frame? = lock.withLock {
		var frame = standing(leg)
		while (frame == null && !closed && failures[leg]?.start != starts[leg]) {
			published.awaitNanos(ROUTE_POLL_MILLIS * 1_000_000L)
			frame = standing(leg)
		}
		frame
	}

	fun resumable(leg: Int, start: Stance, speed: SpeedClass, view: CoarseVoxelView, cancelled: () -> Boolean): Frame? {
		follow(leg, start, speed)
		fun current() = lock.withLock { standing(leg)?.takeIf { it.goal == goals[leg] } }
		var frame = current() ?: return null
		val target = frame.goal
		// A correction can land on labels for a frontier that is no longer
		// useful. Try the newly visible goal before reusing that partial field.
		if (world != null && startupOptions != null && frame.start != start && frame.route.goal != target &&
			view.isKnown(target.x, target.y, target.z) && !cancelled()
		) {
			retryGuidance(world, leg, start, target, cancelled, savedOnly = false)
			frame = current() ?: return null
		}
		if (frame.labels.maps(start)) return frame
		if (!frame.provisional || frame.route.goal != frame.goal) return null
		if (!frame.labels.canWalkOntoRoute(start, view, moves)) return null
		LOG.info("Resuming provisional route from {} via an adjacent walk", start)
		return frame
	}

	fun awaitRoute(leg: Int, start: Stance, cancelled: () -> Boolean, requireSettled: Boolean = false, arrives: (Stance) -> Boolean = { it == goal(leg) }): Frame? {
		val began = System.nanoTime()
		val waitUntil = began + FULL_ROUTE_WAIT_MILLIS * 1_000_000L
		var frame: Frame? = null
		var hopelessSince = 0L
		var target = goal(leg)
		var retryAt = if (frame(leg)?.start?.let { it != start } == true) began else began + RETRY_DELAY_NANOS
		var retries = 0
		var checkSaved = !requireSettled && startupOptions != null && world?.navigation != null
		while (!cancelled() && !closed) {
			follow(leg, start, SpeedClass.STOPPED, waiting = true)
			if (goal(leg) != target) {
				target = goal(leg)
				retries = 0
				retryAt = System.nanoTime()
				frame = null
				hopelessSince = 0L
			}
			val now = System.nanoTime()
			if (!requireSettled && frame == null && startupOptions != null && world != null &&
				retries < 2 && !hopeless(leg, start)
			) {
				// A cold library can leave the initial search running when the
				// first retry becomes due. Give that search one validation
				// budget without spending a retry or delaying changed starts.
				val lookup = initialLookup
				val sameLookup = leg == 0 && lookup?.start == start && lookup.goal == target &&
					now - began < RETRY_DELAY_NANOS + RESTORE_BUDGET_NANOS
				if (now >= retryAt && !sameLookup) {
					checkSaved = false
					retryGuidance(world, leg, start, target, cancelled, savedOnly = false)
					retries++
					retryAt = System.nanoTime() + RETRY_DELAY_NANOS
				} else if (checkSaved && approachChecked && now - began >= HINT_POLL_MILLIS * 1_000_000L) {
					checkSaved = false
					retryGuidance(world, leg, start, target, cancelled, savedOnly = true)
				}
			}
			val next = awaitFrame(leg, if (checkSaved) HINT_POLL_MILLIS else ROUTE_POLL_MILLIS) {
				it.start == start && it.goal == target && it !== frame && (!requireSettled || !it.provisional)
			}
			if (cancelled() || closed) return null
			if (target != goal(leg)) continue
			if (next != null) {
				frame = next
				if (arrives(next.route.goal) || next.provisional || !awaitsGoalChunk(target)) return next
			} else if (frame == null && hopeless(leg, start)) {
				if (hopelessSince == 0L) hopelessSince = System.nanoTime()
				else if (System.nanoTime() - hopelessSince > HOPELESS_MILLIS * 1_000_000L) return null
			} else hopelessSince = 0L
			if (frame != null && (!learning(leg) || System.nanoTime() > waitUntil)) return frame
		}
		return null
	}

	// Keep the alternate labels local to this search. A newer graph publication
	// can still supersede them, but the rejected generation cannot.
	fun alternate(leg: Int, start: Stance, rejected: Frame, cancelled: () -> Boolean): Frame? {
		val source = world ?: return null
		val began = System.nanoTime()
		val revision = source.revision
		val journal = source.snapshot.journal?.version
		val obstacles = source.obstacleCells
		fun stop() = closed || cancelled() || System.nanoTime() - began >= RETRY_BUDGET_NANOS ||
			source.revision != revision || source.snapshot.journal?.version != journal ||
			source.obstacleCells !== obstacles || frame(leg) !== rejected || goal(leg) != rejected.goal
		if (stop()) return null
		val route = forwardRoute(source.snapshot, moves, start, rejected.goal, revision, cancelled = ::stop) ?: return null
		val labels = route.walkLabels()
		if (stop() || route.goal != rejected.goal) return null
		LOG.info("Alternate guidance from {}: {} nodes in {} ms", start, route.nodes.size, (System.nanoTime() - began) / 1e6)
		return Frame(rejected.sequence, start, rejected.goal, route, labels, 0, System.nanoTime(), provisional = true)
	}

	// Run on the waiting job. It must never acquire the graph build lock or touch D* state.
	private fun retryGuidance(source: PathingWorld, leg: Int, start: Stance, goal: Stance, cancelled: () -> Boolean, savedOnly: Boolean) {
		val previous = frame(leg)
		if (previous?.start == start) return
		val began = System.nanoTime()
		val version = source.revision
		val journal = source.snapshot.journal?.version
		val obstacles = source.obstacleCells
		fun obsolete() = closed || cancelled() || source.revision != version ||
			source.snapshot.journal?.version != journal || source.obstacleCells !== obstacles ||
			lock.withLock { goals[leg] != goal || frames[leg] !== previous || failures[leg]?.start == start ||
				request?.leg != leg || request?.stance != start }
		fun stop() = obsolete() || System.nanoTime() - began >= RETRY_BUDGET_NANOS
		val library = moves
		val saved = restoreSaved(source, library, start, goal, allowPrefix = legCount == 1 && expandsField, cancelled = ::stop)
		if (saved == null && (savedOnly || stop())) return
		val route = saved ?: if (elevated(start, goal))
			approachRoute(source.snapshot, library, start, goal, version, ::stop)
		else forwardRoute(source.snapshot, library, start, goal, version, cancelled = ::stop)
		val labels = route?.walkLabels()
		val result = when {
			obsolete() -> "superseded or terrain changed"
			stop() -> "timeout"
			route == null || labels == null -> "no guidance"
			offer(leg, start, goal, route, labels, 0, provisional = true, valid = { !obsolete() }) == null -> "superseded"
			route.goal != goal -> "verified prefix of ${route.nodes.size} nodes to ${route.goal}"
			saved != null -> "restored"
			else -> {
				source.navigation?.remember(route.nodes)
				"computed"
			}
		}
		LOG.info("Guidance retry {} -> {} after {} ms: {}", start, goal, (System.nanoTime() - began) / 1e6, result)
	}

	// The simulation can exhaust its prefix before D* finishes. Use its
	// wait time to check the original route once the destination streams in.
	fun extendPrefix(leg: Int, prefix: Frame): Boolean {
		val source = world ?: return false
		val goal = prefix.goal
		if (!prefix.provisional || prefix.route.goal == goal || !source.snapshot.isKnown(goal.x, goal.y, goal.z)) return false
		val version = source.revision
		val journal = source.snapshot.journal?.version
		val obstacles = source.obstacleCells
		val deadline = System.nanoTime() + APPROACH_BUDGET_NANOS
		fun obsolete() = closed || System.nanoTime() >= deadline || source.revision != version ||
			source.snapshot.journal?.version != journal || source.obstacleCells !== obstacles ||
			lock.withLock { frames[leg] !== prefix || goals[leg] != goal || failures[leg] != null }
		if (obsolete()) return false
		val route = restoreSaved(source, moves, prefix.start, goal, cancelled = ::obsolete) ?: return false
		val original = prefix.route.nodes
		if (route.nodes.size <= original.size || route.nodes.subList(0, original.size) != original) return false
		offer(leg, prefix.start, goal, route, route.walkLabels(), 0, provisional = true, valid = { !obsolete() }) ?: return false
		LOG.info("Extended saved route from {} to {} nodes for {}", original.size, route.nodes.size, goal)
		return true
	}

	private fun awaitsGoalChunk(goal: Stance): Boolean {
		val world = world ?: return false
		return !world.readable(goal.x shr 4, goal.z shr 4) && world.loadable(goal.x shr 4, goal.z shr 4)
	}

	private fun learning(leg: Int): Boolean {
		val world = world ?: return false
		return settling != null || settledRevisions.get(leg) != world.revision
	}

	fun failure(leg: Int, start: Stance): String? = lock.withLock { failures[leg]?.takeIf { it.start == start }?.reason }

	fun settle() {
		while (!closed && !parked) if (!advance()) return
	}

	private fun hopeless(leg: Int, start: Stance): Boolean = lock.withLock { failures[leg]?.start == start }

	private fun restoreSaved(
		source: PathingWorld, library: SimpleMoveLibrary, start: Stance, goal: Stance,
		allowPrefix: Boolean = false, cancelled: () -> Boolean,
	): CoarseRoutePlan? {
		val navigation = source.navigation ?: return null
		val began = System.nanoTime()
		val deadline = began + RESTORE_BUDGET_NANOS
		val nodes = navigation.find(start, goal, approach = true) { cancelled() || System.nanoTime() >= deadline }
		if (nodes == null) {
			LOG.info("Saved route {} -> {} unavailable: {}", start, goal,
				if (System.nanoTime() >= deadline) "lookup timeout" else "no matching route")
			return null
		}
		val version = source.revision
		val journal = source.snapshot.journal?.version
		val obstacles = source.obstacleCells
		fun changed() = source.snapshot.journal?.version != journal || source.obstacleCells !== obstacles
		fun stop() = cancelled() || System.nanoTime() >= deadline || changed()
		val route = if (allowPrefix && source.snapshot.isUnknown(goal.x, goal.y, goal.z)) {
			restoreKnownPrefix(source.snapshot, library, nodes, version, ::stop)
		} else restoreOrRepair(source.snapshot, library, nodes, goal, version,
			report = { LOG.info("Saved route {} -> {}: {}", start, goal, it) }, cancelled = ::stop,
		)
		val reason = when {
			cancelled() -> "cancelled"
			source.obstacleCells !== obstacles -> "obstacles changed"
			changed() || source.revision != version -> "terrain changed"
			System.nanoTime() >= deadline -> "validation timeout"
			route == null -> "validation failed"
			else -> return route
		}
		LOG.info("Saved route {} -> {} rejected after {} ms: {}", start, goal, (System.nanoTime() - began) / 1e6, reason)
		return null
	}

	// Full graph construction can wait on client-thread terrain flags. The
	// approach only needs the snapshot and movement library.
	private fun publishApproach() {
		val source = world ?: return
		val options = startupOptions ?: return
		val start = starts.first()
		val goal = goal(0)
		val began = System.nanoTime()
		initialLookup = InitialLookup(start, goal)
		val library = CoarsePlanningState.libraryFor(options)
		val ready = System.nanoTime()
		val restored = restoreSaved(source, library, start, goal) { closed || goal(0) != goal }
		val checked = System.nanoTime()
		if (restored == null) initialLookup = null
		if (closed || goal(0) != goal) return
		val route = restored ?: if (elevated(start, goal)) {
			val searchStart = System.nanoTime()
			approachRoute(source.snapshot, library, start, goal, source.revision) {
				closed || System.nanoTime() - searchStart >= APPROACH_BUDGET_NANOS
			} ?: return
		} else return
		if (!closed && goal == goal(0) && source.revision == route.snapshotRevision) {
			offer(0, start, goal, route, route.walkLabels(), 0, provisional = true) ?: return
			if (restored == null) source.navigation?.remember(route.nodes)
			LOG.info("Approach restored={} started after {} ms and took {} ms (library {} ms, saved route {} ms) with {}",
				restored != null, (began - requestedNanos) / 1e6, (System.nanoTime() - began) / 1e6,
				(ready - began) / 1e6, (checked - ready) / 1e6, source.terrainLedger())
		}
	}

	private fun run() {
		try {
			try {
				publishApproach()
			} finally {
				initialLookup = null
			}
			approachChecked = true
			Thread.currentThread().priority = PLANNER_THREAD_PRIORITY
			build()
			while (!closed) {
				lock.withLock {
					while (parked && !closed) published.await()
					if (closed) return
				}
				val began = System.nanoTime()
				val worked = advance()
				if (!worked) awaitWork()
				val rest = EPOCH_NANOS - (System.nanoTime() - began)
				if (rest > 0L && !closed) Thread.sleep(rest / 1_000_000L)
			}
		} catch (failure: Throwable) {
			LOG.error("The coarse planner thread failed", failure)
			closed = true
			lock.withLock {
				for (leg in goals.indices) failures[leg] = Failure(starts[leg], "the coarse planner crashed: ${failure.message}")
				published.signalAll()
			}
		}
	}

	private fun awaitWork() {
		val world = world ?: return
		val seen = revision
		val wanted = lock.withLock { request }
		val until = System.nanoTime() + IDLE_MILLIS * 1_000_000L
		while (!closed && System.nanoTime() < until) {
			if (world.awaitEvents(seen, POLL_MILLIS)) return
			if (lock.withLock { request !== wanted || retargets.isNotEmpty() }) return
		}
	}

	private fun advance(): Boolean {
		val batch = events?.drain()
		val moved = lock.withLock { HashMap(retargets).also { retargets.clear() } }
		for ((leg, goal) in moved) {
			legs[leg].retarget(goal, starts[leg], speeds[leg])
			dirty[leg] = true
		}
		if (batch != null && !batch.isEmpty) {
			val began = System.nanoTime()
			revision = batch.revision
			world?.navigation?.invalidate(batch.chunks, batch.mutations)
			val applied = HashSet<SharedEdges>()
			for (leg in legs.indices) {
				legs[leg].applyEvents(batch, maxStances = 0, applied = applied)
				dirty[leg] = true
			}
			val elapsed = (System.nanoTime() - began) / 1e6
			if (elapsed >= 50.0 || LOG.isDebugEnabled) {
				LOG.info("Terrain invalidation revision={} chunks={} sections={} cells={} elapsedMs={}",
					revision, batch.chunks.size, batch.sections.size, batch.mutations.size, elapsed)
			}
		}
		val wanted = lock.withLock { request }
		val active = wanted?.leg ?: 0
		if (wanted != null) moveStart(active, wanted.stance, wanted.speed)
		val waiting = (active + 1 until legs.size).firstOrNull { dirty[it] }
		val activeDue = dirty[active] || reframe(active)
		val leg = when {
			waiting != null && (!activeDue || settled == active) -> waiting
			activeDue -> active
			else -> return false
		}
		settled = leg
		settle(leg)
		return true
	}

	private fun moveStart(leg: Int, stance: Stance, speed: SpeedClass) {
		if (starts[leg] == stance && speeds[leg] == speed) return
		starts[leg] = stance
		speeds[leg] = speed
		legs[leg].planner.updateStart(stance, speed)
	}

	private fun reframe(leg: Int): Boolean {
		val framed = lock.withLock { frames[leg] } ?: return failure(leg, starts[leg]) == null
		val start = starts[leg]
		if (framed.start == start) return false
		val moved = maxOf(abs(start.x - framed.start.x), abs(start.y - framed.start.y), abs(start.z - framed.start.z))
		return moved > REFRAME_BLOCKS || System.nanoTime() - framed.publishedNanos > REFRAME_NANOS
	}

	private fun settle(leg: Int) {
		dirty[leg] = false
		val through = revision
		val timings = PhaseTimings()
		val planner = legs[leg].planner
		val synced = planner.syncedStances
		val exact = planner.exactEdgeChecks
		val arrivals = planner.arrivalEdgeChecks
		settlingLeg = leg
		settling = timings
		try {
			settleRoute(leg, timings)
		} finally {
			if (!dirty[leg] && !backlogs[leg]) settledRevisions.set(leg, through)
			settling = null
		}
		val millis = timings.elapsedMillis
		if (millis >= SLOW_SETTLE_MILLIS || LOG.isDebugEnabled) {
			LOG.info(
				"Coarse leg {} from {} settled ({} graph nodes, {} anchors, {} stances synced, {} exact edge checks, {} predecessor edge checks): {}",
				leg, starts[leg], planner.graphSize, planner.anchorCount, planner.syncedStances - synced,
				planner.exactEdgeChecks - exact, planner.arrivalEdgeChecks - arrivals, timings,
			)
		}
	}

	private fun searchChunks(leg: Int, planner: CoarsePlanner, start: Stance, goal: Stance): CoarseRoutePlan? {
		val deadline = System.nanoTime() + 25_000_000L
		val search = ChunkRoutes(planner)
		val stop = { closed || parked || System.nanoTime() >= deadline }
		val known = if (leg == 0 && startupOptions != null) null else world?.navigation?.find(start, goal, approach = true, cancelled = stop)
		if (known != null) search.restore(known, revision, stop)?.let { return it }
		// Workers scan the direct corridor while the coarse thread evaluates
		// chunk crossings. Only use completed bands from this live world.
		val source = world
		val corridor = if (source != null && planner.view === source.snapshot && source.revision == revision)
			ChunkCorridor.start(source, start, goal) { closed || parked || this.goal(leg) != goal }
		else null
		try {
			return search.find(start, revision, stop) ?: corridor?.route(start, goal, planner.moves, revision)
		} finally {
			corridor?.close()
		}
	}

	private fun settleRoute(leg: Int, timings: PhaseTimings) {
		val state = legs[leg]
		val planner = state.planner
		val start = starts[leg]
		val goal = planner.goalStance
		// Interrupt obsolete work for a new command or correction. Ordinary
		// follower updates must leave the background field free to converge.
		var interrupted = false
		fun obsolete(): Boolean {
			if (!interrupted) interrupted = closed || parked || lock.withLock {
				val wanted = request
				goals[leg] != goal || wanted != null && wanted.waiting && wanted.leg == leg && wanted.stance != start
			}
			if (interrupted) dirty[leg] = true
			return interrupted
		}
		if (obsolete()) return
		backlogs[leg] = timings.measure("sync") { planner.continueSync(SYNC_SLICE_STANCES, start, ::obsolete) }
		if (backlogs[leg]) dirty[leg] = true
		if (obsolete()) return
		if (!backlogs[leg] && lock.withLock { frames[leg] == null }) {
			val direct = timings.measure("corridor") {
				planner.straightWalk(start, revision, ::obsolete)
					?: searchChunks(leg, planner, start, goal)
			}
			val guidance = if (elevated(start, goal)) direct else direct ?: timings.measure("forward") {
				val started = System.nanoTime()
				// Avoid racing the same forward search on the waiting job. Its
				// existing timeout still permits a retry if this worker stalls.
				val sharedView = leg == 0 && planner.view === world?.snapshot
				if (sharedView) initialLookup = InitialLookup(start, goal)
				try {
					planner.initialRoute(start, revision) { obsolete() || System.nanoTime() - started >= FORWARD_BUDGET_NANOS }
				} finally {
					if (sharedView) initialLookup = null
				}
			}
			if (guidance != null && !obsolete()) {
				publish(leg, start, guidance, timings, guidance.walkLabels())
				world?.navigation?.remember(guidance.nodes)
			}
		}
		if (obsolete()) return
		val repair = timings.measure("repair") { planner.repair(maxExpansions = expansionBudget, cancelled = ::obsolete) }
		if (obsolete()) return
		if (!repair.converged && !repair.provenUnreachable) {
			val stall = repair.stall?.let { "; stalled: $it" } ?: ""
			return fail(leg, start, "coarse search did not converge within $expansionBudget expansions$stall")
		}
		val route = if (repair.provenUnreachable) null else {
			val framed = lock.withLock { frames[leg]?.let { !it.provisional || it.route.goal == goal } == true }
			if (expandsField && framed && !backlogs[leg]) timings.measure("field") { planner.expandSearchField(cancelled = ::obsolete) }
			if (!framed) dirty[leg] = true
			timings.measure("route") { state.routePlan(revision, ::obsolete, expansionBudget) }
		}
		if (obsolete()) return
		if (route == null) {
			val group = state.edges
			if (state.forgetMemory(start, speeds[leg])) {
				LOG.info("Remembered terrain leaves no coarse route from {} to {}; planning leg {} without it", start, state.goal, leg)
				for (other in legs.indices) if (other != leg && group != null && legs[other].edges === group) legs[other].rebuild(starts[other], speeds[other])
				for (other in legs.indices) if (other == leg || group != null && legs[other].edges === state.edges) dirty[other] = true
				return
			}
			val unreachable = planner.unreachableReport
			if (unreachable != null && unreachable.contains("unreachable-start") && startRecoveries[leg] < QUICK_START_RECOVERIES) {
				startRecoveries[leg]++
				LOG.info(
					"Coarse leg {} cannot reach its own start {} ({}); rebuilding the planner around the start (attempt {}/{})",
					leg, start, unreachable, startRecoveries[leg], QUICK_START_RECOVERIES,
				)
				state.rebuild(start, speeds[leg])
				dirty[leg] = true
				return
			}
			val why = unreachable ?: planner.routeFailureReport()
			return fail(leg, start, "no coarse route to the goal: $why")
		}
		publish(leg, start, route, timings)
		if (timings.measure("recall") { state.recallMemory(route, start) }) {
			val group = state.edges
			for (other in legs.indices) if (other == leg || group != null && legs[other].edges === group) dirty[other] = true
		}
	}

	private fun publish(leg: Int, start: Stance, route: CoarseRoutePlan, timings: PhaseTimings, initial: FieldLabels? = null) {
		val planner = legs[leg].planner
		val labels = initial ?: timings.measure("labels") {
			val body = lock.withLock { request }?.takeIf { it.leg == leg }?.stance ?: start
			planner.labels(listOf(start, body), route.nodes, LABEL_RADIUS_BLOCKS, ROUTE_LABEL_BAND_BLOCKS, LABEL_HEIGHT_BLOCKS)
		}
		val frame = offer(leg, start, legs[leg].goal, route, labels, planner.anchorCount, initial != null) ?: return
		startRecoveries[leg] = 0
		PlanningDebugChannel.refreshGraph(planner, Vec3(start.x + 0.5, start.y.toDouble(), start.z + 0.5))
		PlanningDebugChannel.publishCoarse(PlanningDebugChannel.CoarseSample(frame.sequence, planner.graphSize, frame.anchorCount, timings.elapsedMillis))
	}

	private fun offer(
		leg: Int, start: Stance, goal: Stance, route: CoarseRoutePlan, labels: FieldLabels,
		anchorCount: Int, provisional: Boolean, valid: () -> Boolean = { true },
	): Frame? {
		val frame = lock.withLock {
			if (closed || parked || goal != goals[leg] || !valid()) return null
			val current = frames[leg]
			if (provisional && current?.start == start && (!current.provisional || current.route.goal == goal || route.goal != goal)) return null
			val wanted = request?.takeIf { it.leg == leg }?.stance
			if (wanted != null && start != wanted && current?.start == wanted) return null
			val next = Frame(++sequence, start, goal, route, labels, anchorCount, System.nanoTime(), provisional)
			frames[leg] = next
			failures[leg] = null
			published.signalAll()
			next
		}
		if (frame.sequence == 1L && frame.route.goal == frame.goal) {
			LOG.info("First complete coarse leg {} -> {} in {} ms ({} nodes, provisional={})",
				frame.start, frame.route.goal, (frame.publishedNanos - requestedNanos) / 1e6, frame.route.nodes.size, frame.provisional)
		}
		return frame
	}

	private fun fail(leg: Int, start: Stance, reason: String) = lock.withLock {
		if (leg in retargets) return@withLock
		failures[leg] = Failure(start, reason)
		published.signalAll()
	}

	internal companion object {
		fun elevated(start: Stance, goal: Stance): Boolean =
			goal.y > start.y && maxOf(abs(goal.x - start.x), abs(goal.z - start.z)) in 16..128

		const val RETRY_DELAY_NANOS = 400_000_000L
		const val RETRY_BUDGET_NANOS = 1_000_000_000L
		const val RESTORE_BUDGET_NANOS = 500_000_000L
		const val APPROACH_BUDGET_NANOS = 150_000_000L
		const val FORWARD_BUDGET_NANOS = 3_500_000_000L
		const val FULL_ROUTE_WAIT_MILLIS = 8_000L
		const val HOPELESS_MILLIS = 1_000L
		const val HINT_POLL_MILLIS = 50L
		const val ROUTE_POLL_MILLIS = 100L
		const val EPOCH_NANOS = 100_000_000L
		const val IDLE_MILLIS = 250L
		const val POLL_MILLIS = 25L
		const val REFRAME_BLOCKS = 12
		const val REFRAME_NANOS = 300_000_000L
		const val SLOW_SETTLE_MILLIS = 1_000L
		const val SYNC_SLICE_STANCES = 3_000
		const val LABEL_RADIUS_BLOCKS = 128
		const val ROUTE_LABEL_BAND_BLOCKS = 48
		const val LABEL_HEIGHT_BLOCKS = FallEdges.MAX_DEPTH + 32
		const val QUICK_START_RECOVERIES = 2
	}
}
