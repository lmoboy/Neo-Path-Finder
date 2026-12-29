package com.nekiplay.neopathfinder.pathing.session

import com.lambda.Lambda.LOG
import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanningState
import com.nekiplay.neopathfinder.pathing.coarse.SpeedClass
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.core.PLANNER_THREAD_PRIORITY
import com.nekiplay.neopathfinder.pathing.debug.ImprovementDiff
import com.nekiplay.neopathfinder.pathing.debug.PlanDump
import com.nekiplay.neopathfinder.pathing.debug.PlanningDebugChannel
import com.nekiplay.neopathfinder.pathing.physics.SimulationEnvironmentException
import com.nekiplay.neopathfinder.pathing.search.MotionPlanResult
import com.nekiplay.neopathfinder.pathing.search.PlanImprover
import com.nekiplay.neopathfinder.pathing.search.PlanLeg
import com.nekiplay.neopathfinder.pathing.search.PlanRefiner
import com.nekiplay.neopathfinder.pathing.search.PlanSegment
import com.nekiplay.neopathfinder.pathing.search.PublishedPath
import com.nekiplay.neopathfinder.pathing.search.SearchExit
import com.nekiplay.neopathfinder.pathing.search.SearchProbe
import com.nekiplay.neopathfinder.pathing.search.SearchStats
import com.nekiplay.neopathfinder.pathing.search.VirtualPacing
import com.nekiplay.neopathfinder.pathing.world.snapshot.CellEdit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.random.Random

internal class PlanningJob(
	private val preparation: PlanningPreparation,
	private val journey: PlanningJourney,
	private val cancelled: () -> Boolean,
	private val execution: PlanningSession,
	private val publish: (PublishedPath, Boolean) -> Unit,
	private val rehearsal: Rehearsal? = null,
	private val onRehearsal: (RehearsalPoint, PublishedPath) -> Unit = { _, _ -> },
	private val onRehearsalProgress: (String) -> Unit = {},
	private val resumed: Boolean = false,
	private val tryOpening: Boolean = false,
	val throughMobs: Boolean = false,
) {
	private val world = journey.world
	private val coarse = journey.coarse
	private val leg = journey.firstLegFor(preparation)
	private val snapshot = if (throughMobs) world.terrainSnapshot else world.snapshot
	private val start = preparation.start
	private val goal = coarse.goal(leg)

	@Volatile
	var phase = "queued"
		private set

	@Volatile
	var phaseSince = System.currentTimeMillis()
		private set

	@Volatile
	var stats: SearchStats? = null
		private set

	@Volatile
	var statsAt = 0L
		private set

	@Volatile
	var publications = 0
		private set

	private val probe = object : SearchProbe by PlanningDebugChannel {
		override fun stats(view: SearchStats) {
			record(view)
			PlanningDebugChannel.stats(view)
		}
	}

	private fun record(view: SearchStats) {
		stats = view
		statsAt = System.currentTimeMillis()
	}

	private fun enter(next: String) {
		phase = next
		phaseSince = System.currentTimeMillis()
	}

	fun start(): CompletableFuture<PathPlanResult> = CompletableFuture.supplyAsync(::run, PLANNER)

	private fun run(): PathPlanResult {
		if (cancelled()) return PathPlanResult.Cancelled
		val result = plan()
		if (result is PathPlanResult.Planned && publications == 0) logFirstCertification(result.path)
		return result
	}

	private fun logFirstCertification(path: PublishedPath) {
		LOG.info("First certified path {} -> {} after {} ms ({} frames, resumed={})",
			start, goal, System.currentTimeMillis() - preparation.startedMillis, path.plan.frames.size, resumed)
	}

	private fun plan(): PathPlanResult {
		if (tryOpening && coarse.frame(leg) == null) {
			val revision = world.revision
			val opening = try {
				openingWalk(preparation, snapshot, revision, cancelled)
			} catch (_: SimulationEnvironmentException) {
				// Missing terrain can still become available to the full search.
				null
			}
			if (opening != null && revision == world.revision && !cancelled() &&
				coarse.failure(leg, start) == null && coarse.frame(leg) == null
			) return PathPlanResult.Planned(opening)
		}
		val began = System.nanoTime()
		enter("awaiting a coarse route from $start")
		val resumedFrame = if (resumed) {
			coarse.resumable(leg, start, SpeedClass.of(preparation.initial.velocity.horizontalDistance()), snapshot, cancelled)
		} else null
		if (resumed && resumedFrame == null && rehearsal == null && CoarseService.elevated(start, goal)) {
			// A short opening walk may end between two jump nodes. Reuse only
			// the exit location and certify a fresh crossing from the new body.
			val guide = coarse.awaitFrame(leg, CoarseService.APPROACH_BUDGET_NANOS / 1_000_000L)
			if (guide != null && guide.provisional && guide.goal == goal && guide.start != start &&
				guide.start.y == start.y && kotlin.math.abs(guide.start.x - start.x) <= 3 &&
				kotlin.math.abs(guide.start.z - start.z) <= 3 && !cancelled()
			) guide.route.swimExit()?.let { exit -> crossing(exit)?.let { return it } }
		}
		val frame = resumedFrame ?: coarse.awaitRoute(leg, start, cancelled)
		if (cancelled()) return PathPlanResult.Cancelled.also { enter("cancelled") }
		if (frame == null) return noRoute().also { enter("no coarse route") }
		enter("searching")
		PlanningDebugChannel.publishRoute(frame.route)
		LOG.info(
			"Planning startup {} -> {}: coarse route of {} nodes to {} after {} ms, since-request={} ms; terrain: {}",
			start, goal, frame.route.nodes.size, frame.route.goal, (System.nanoTime() - began) / 1_000_000L,
			System.currentTimeMillis() - preparation.startedMillis, world.terrainLedger(),
		)
		if (rehearsal != null) return rehearse(frame).also { enter("finished: ${it::class.simpleName}") }
		frame.route.swimExit()?.let { exit -> crossing(exit)?.let { return it } }
		val result = follow(frame)
		if (result !is PathPlanResult.Failed || publications != 0 || cancelled()) return result
		if (!frame.provisional) {
			val failed = stats ?: return result
			if (failed.exit != SearchExit.DRAINED || failed.expansions > EARLY_DRAIN_LIMIT || result.mobs) return result
			val alternate = coarse.alternate(leg, start, frame, cancelled) ?: return result
			PlanningDebugChannel.publishRoute(alternate.route)
			return follow(alternate)
		}
		// Sparse guidance can miss a necessary detour. Retry with full labels
		// only if no input has been issued from this search.
		enter("awaiting full route after provisional search")
		val repaired = coarse.awaitRoute(leg, start, cancelled, requireSettled = true) ?: return result
		return if (cancelled()) PathPlanResult.Cancelled else follow(repaired)
	}

	private fun crossing(exit: Stance): PathPlanResult.Planned? {
		val revision = world.revision
		val crossing = try {
			swimCrossing(preparation, snapshot, CoarsePlanningState.libraryFor(preparation.moveOptions), exit, revision, rootEdits(), cancelled)
		} catch (_: SimulationEnvironmentException) {
			null
		}
		LOG.info("Swim crossing {} -> {} certified={} revisionStable={}", start, exit, crossing != null, revision == world.revision)
		if (crossing != null && revision == world.revision && !cancelled()) return PathPlanResult.Planned(crossing)
		return null
	}

	private fun follow(frame: CoarseService.Frame): PathPlanResult {
		return CoarseFollower(coarse, world, snapshot, leg, frame, preparation.initial.air, preparation.profile.canDrown, keepsWalkedFrames = preparation.liveImprover, avoidsMobs = !throughMobs).use { follower ->
			walk(follower).let { if (it is PathPlanResult.Failed && !throughMobs && mobsOnRoute(follower)) it.copy(mobs = true) else it }.also {
				enter("finished: ${it::class.simpleName}")
				dumpOutcome(it, follower)
			}.let { improveLive(it, follower) }
		}
	}

	private fun rehearse(first: CoarseService.Frame): PathPlanResult {
		val began = System.currentTimeMillis()
		var planLegs: List<PlanLeg>? = null
		var outcome: PathPlanResult = PathPlanResult.Cancelled
		var holdTicks = 0L
		for ((attempt, micros) in SPINE_MICROS_PER_EXPANSION.withIndex()) {
			if (cancelled()) return PathPlanResult.Cancelled
			val frame = if (attempt == 0) first else coarse.awaitRoute(leg, start, cancelled) ?: break
			enter("rehearsing the spine at $micros us per expansion")
			onRehearsalProgress(if (attempt == 0) "planning the spine" else "planning the spine, attempt ${attempt + 1}")
			val pacing = VirtualPacing(micros)
			outcome = CoarseFollower(coarse, world, snapshot, leg, frame, preparation.initial.air, preparation.profile.canDrown, keepsWalkedFrames = true).use { follower ->
				walkHorizon(
					follower.route, coarse.moves, preparation.initial, preparation.profile, snapshot, preparation.seedConfig, pacing,
					publish = { path, _ -> pacing.offer(path) },
					started = preparation.startedMillis,
					searchConfig = preparation.searchConfig,
					world = follower,
					clock = pacing,
					cancelled = cancelled,
					finalGoal = preparation.finalGoal,
					field = follower.field,
					probe = probe,
					onConcluded = {
						record(it)
						LOG.info("Rehearsal spine at {} us {} -> {}: {} {}", micros, start, preparation.finalGoal, it, follower.ledger)
					},
					legs = follower,
					parallelism = preparation.plannerThreads,
					rootEdits = rootEdits(),
				).also {
					dumpOutcome(it, follower)
					planLegs = follower.planLegs(leg)
				}
			}
			holdTicks = pacing.holdTicks
			if ((outcome as? PathPlanResult.Planned)?.path?.partial == false || outcome == PathPlanResult.Cancelled) break
		}
		val spine = (outcome as? PathPlanResult.Planned)?.path?.takeUnless { it.partial } ?: return outcome
		LOG.info("Rehearsal spine: {} frames in {} ms, {} hold ticks", spine.plan.tape.frameCount, System.currentTimeMillis() - began, holdTicks)
		onRehearsal(RehearsalPoint(System.currentTimeMillis() - began, spine.plan.tape.frameCount, "spine"), spine)
		val legs = planLegs ?: return PathPlanResult.Planned(spine)
		return improve(spine, legs, began, live = false)
	}

	private fun improveLive(outcome: PathPlanResult, follower: CoarseFollower): PathPlanResult {
		if (!preparation.liveImprover || cancelled()) return outcome
		val path = (outcome as? PathPlanResult.Planned)?.path?.takeUnless { it.partial } ?: return outcome
		if (!execution.canRefineLive(path.publicationSequence)) return outcome
		val legs = follower.planLegs(leg) ?: return outcome
		return improve(path, legs, preparation.startedMillis, live = true)
	}

	private fun improve(spine: PublishedPath, legs: List<PlanLeg>, began: Long, live: Boolean): PathPlanResult {
		val label = if (live) "Live improver" else "Rehearsal improver"
		fun stopRefining() = cancelled() || (live && !execution.canRefineLive(spine.publicationSequence))
		val refiner = PlanRefiner(
			coarse.moves.catalog, legs, preparation.initial, preparation.profile, snapshot, preparation.seedConfig,
			preparation.improverThreads, ::stopRefining,
		)
		try {
			var plan = PlanRefiner.Plan(spine.plan.segments, spine.legTouches)
			var best = spine
			val versions = HashMap<Int, Pair<PlanRefiner.Plan, PublishedPath>>()
			versions[spine.publicationSequence] = plan to spine
			val offered = HashSet<Int>()
			val improver = PlanImprover(refiner, plan, Random(System.nanoTime()))
			var improvedAt = System.currentTimeMillis()
			var certifyFailures = 0
			while (!stopRefining()) {
				val performing = live || rehearsal?.performing == true
				var minFrame = 0
				if (performing) {
					val runningSequence = execution.adoptedSequence().toInt()
					val running = versions[runningSequence]
					if (running != null && best.publicationSequence > runningSequence) {
						if (execution.refusedSequence() >= best.publicationSequence) {
							plan = running.first
							best = running.second
							improver.reset(plan)
						} else if (offered.add(best.publicationSequence)) {
							publish(best, true)
						}
					}
					minFrame = (execution.cursorFrame() ?: if (live) break else 0) + LIVE_REFINE_LEAD_FRAMES
					if (plan.segments.none { it is PlanSegment.Move && it.startFrame >= minFrame }) break
				} else if (System.currentTimeMillis() - improvedAt > IMPROVER_PATIENCE_MILLIS) break
				val progress = "improving: ${plan.frames} frames after ${improver.iterations} tries"
				enter(progress)
				onRehearsalProgress(progress)
				if (improver.iterations % IMPROVER_LOG_TRIES == 0) {
					LOG.info("{}: {} frames after {} tries, outcomes {}, certify failures {}, grafts {}", label, plan.frames, improver.iterations, refiner.outcomes, certifyFailures, refiner.grafts)
				}
				val improved = improver.step(minFrame, annealing = !performing)
				rehearsal?.temperature = improver.temperature.takeUnless { performing }
				if (improved == null) continue
				val certified = refiner.certify(improved)
				if (certified == null) {
					certifyFailures++
					LOG.info("{}: a {}-frame candidate failed certification", label, improved.frames)
					improver.reset(plan)
					continue
				}
				plan = improved
				val previous = best
				best = stamp(certified, best.publicationSequence + 1)
				PlanningDebugChannel.publishImprovement(ImprovementDiff.of(previous.plan, best.plan))
				improvedAt = System.currentTimeMillis()
				LOG.info("{} improved to {} frames after {} tries, {} ms", label, plan.frames, improver.iterations, System.currentTimeMillis() - began)
				versions[best.publicationSequence] = plan to best
				onRehearsal(RehearsalPoint(System.currentTimeMillis() - began, best.plan.tape.frameCount, "try ${improver.iterations}"), best)
				if (performing && offered.add(best.publicationSequence)) publish(best, true)
			}
			LOG.info("{} finished: {} -> {} frames, {} expansions, {} grafts", label, spine.plan.tape.frameCount, best.plan.tape.frameCount, refiner.expansions, refiner.grafts)
			return PathPlanResult.Planned(best)
		} finally {
			refiner.close()
		}
	}

	private fun stamp(certified: MotionPlanResult.Success, sequence: Int) = PublishedPath(
		route = certified.sourceRoute,
		plan = certified.plan,
		safeAnchorStance = certified.safeAnchorStance,
		safeAnchorFrame = certified.safeAnchorFrame,
		attempts = certified.attemptCount,
		planMillis = System.currentTimeMillis() - preparation.startedMillis,
		finalGoal = preparation.finalGoal,
		partial = false,
		publicationSequence = sequence,
		legTouches = certified.legTouches,
	)

	private fun mobsOnRoute(follower: CoarseFollower): Boolean =
		follower.route.nodes.any { snapshot.entityAt(it.x, it.y, it.z) || snapshot.entityAt(it.x, it.y + 1, it.z) }

	private fun noRoute(): PathPlanResult {
		val reason = coarse.failure(leg, start) ?: "no coarse route to the goal"
		LOG.warn("No coarse route {} -> {}: {}", start, goal, reason)
		dump("no-route", reason)
		return PathPlanResult.Failed(reason)
	}

	private fun walk(follower: CoarseFollower): PathPlanResult {
		fun gcMillis() = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime.coerceAtLeast(0L) }
		val gcStart = gcMillis()
		val startedNanos = System.nanoTime()
		return walkHorizon(
			follower.route, coarse.moves, preparation.initial, preparation.profile, snapshot, preparation.seedConfig, execution,
			publish = { path, running ->
				if (publications++ == 0) logFirstCertification(path)
				publish(path, running)
			},
			started = preparation.startedMillis,
			searchConfig = preparation.searchConfig,
			cancelled = cancelled,
			finalGoal = preparation.finalGoal,
			world = follower,
			field = follower.field,
			probe = probe,
			onConcluded = {
				record(it)
				LOG.info("Trajectory elapsedMs={} batchMs={} certificationMs={} frames={} reused={} jvmGcMs={} selectionMs={} finishRoundMs={} applicationMs={} rejectedBeforeDispatch={}",
					(System.nanoTime() - startedNanos) / 1e6, it.batchNanos / 1e6, it.certificationNanos / 1e6,
					it.rolloutFrames, it.reusedFrames, gcMillis() - gcStart,
					it.selectionNanos / 1e6, it.finishRoundNanos / 1e6, it.applicationNanos / 1e6, it.rejectedBeforeDispatch)
				if (LOG.isDebugEnabled) {
					val elapsed = (System.nanoTime() - startedNanos).coerceAtLeast(1L)
					val runtime = Runtime.getRuntime()
					LOG.debug(
						"Trajectory elapsedMs={} expansionsPerSecond={} heapUsedBytes={}",
						elapsed / 1_000_000L, it.expansions * 1_000_000_000L / elapsed,
						runtime.totalMemory() - runtime.freeMemory(),
					)
				}
				LOG.info("Trajectory search {} -> {}: {} {}", start, preparation.finalGoal, it, follower.ledger)
				PlanningDebugChannel.publishExhaustion(it, follower.ledger)
			},
			legs = follower,
			parallelism = preparation.plannerThreads,
			rootEdits = rootEdits(),
		)
	}

	private fun rootEdits(): List<CellEdit> = if (preparation.seedConfig.closeDoors) journey.changedToggles() else emptyList()

	private fun dumpOutcome(outcome: PathPlanResult, follower: CoarseFollower) {
		if (outcome is PathPlanResult.Failed) {
			val note = buildString {
				append(outcome.reason)
				append("; route ").append(follower.route.nodes.joinToString(" "))
				append("; anchors ").append(follower.anchorCount)
			}
			dump("failed plan", note)
		}
		if (outcome is PathPlanResult.Planned && preparation.dumpAllPlans) {
			val path = outcome.path
			dump(
				"planned",
				"planned ${path.plan.frames.size} frames in ${System.currentTimeMillis() - preparation.startedMillis} ms; " +
						"${path.movementProfile()}; route ${path.route.nodes.joinToString(" ")}",
			)
		}
	}

	fun dumpEvent(kind: String, note: String, execution: PlanDump.ExecutionTrace?) {
		if (preparation.dumpDirectory == null || journey.terrain == null) return
		DUMPS.execute { dump(kind, "$kind: $note", execution) }
	}

	private fun dump(kind: String, note: String, execution: PlanDump.ExecutionTrace? = null) {
		val directory = preparation.dumpDirectory ?: return
		val terrain = journey.terrain ?: return
		runCatching {
			PlanDump.write(
				directory, terrain.store, terrain.recordedSections(), snapshot.bounds, start, goal, preparation.initial,
				preparation.profile, preparation.moveOptions, preparation.seedConfig, note = note, execution = execution,
				obstacles = journey.world.obstacleCells,
			)
		}.onFailure { LOG.error("Could not write the $kind dump", it) }
			.onSuccess { LOG.info("Wrote the {} dump: {}", kind, it) }
	}

	private companion object {
		val SPINE_MICROS_PER_EXPANSION = longArrayOf(83, 70, 100, 60, 120)

		// Include a small set of rejected opening moves against a wall.
		const val EARLY_DRAIN_LIMIT = 32
		const val LIVE_REFINE_LEAD_FRAMES = 60

		const val IMPROVER_LOG_TRIES = 100

		const val IMPROVER_PATIENCE_MILLIS = 600_000L

		val PLANNER: ExecutorService = Executors.newSingleThreadExecutor { task ->
			Thread(task, "NeoPathfinder-PathPlanner").apply {
				isDaemon = true
				priority = PLANNER_THREAD_PRIORITY
			}
		}

		val DUMPS: ExecutorService = Executors.newSingleThreadExecutor { task ->
			Thread(task, "NeoPathfinder-PlanDumps").apply {
				isDaemon = true
				priority = PLANNER_THREAD_PRIORITY
			}
		}
	}
}
