package com.nekiplay.neopathfinder.pathing.search

import com.nekiplay.neopathfinder.pathing.actions.TrajectoryDecision
import com.nekiplay.neopathfinder.pathing.coarse.SpeedClass
import com.nekiplay.neopathfinder.pathing.coarse.ValueField
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.search.Publications.Companion.DIVERGENCE_MARGIN_FRAMES

internal class Publisher(
	private val searchConfig: SearchConfig,
	private val field: ValueField,
	private val frontier: Frontier,
	private val clock: SearchClock,
	private val publications: Publications,
	private val sink: ((MotionPlanResult.Success, Boolean) -> Unit)?,
	private val budget: ExpansionBudget,
	private val incumbent: Incumbent,
	private val finisher: Finisher,
	private val certifier: Certifier,
	private val probe: SearchProbe,
	private val live: Boolean,
) {
	val enabled: Boolean get() = sink != null

	var commitAttempts = 0
		private set

	var refusals = 0
		private set

	private enum class Refusal(val label: String) {
		CAP("cap"),
		UNSTOPPABLE("unstoppable"),
		OFF_INCUMBENT("off-incumbent"),
		UNJUDGED("unjudged"),
		SHORT("short"),
		TEMPO("tempo"),
		UNPUBLISHABLE("unpublishable"),
		NO_BRAKE("no-brake"),
		SUBMERGED("submerged"),
		CERTIFY("certify"),
		NO_PROGRESS("no-progress"),
		COMMIT("commit"),
	}

	private val refusalCounts = IntArray(Refusal.entries.size)

	val refusalReasons: Map<String, Int>
		get() = Refusal.entries.filter { refusalCounts[it.ordinal] > 0 }.associate { it.label to refusalCounts[it.ordinal] }

	private var expansionsAtPublish = 0
	private var finalScore = Int.MAX_VALUE
	private var tipAbandoned = false

	private data class CommitInputs(
		val tip: ValueAnchor?,
		val root: ValueAnchor?,
		val adopted: Long,
		val along: ValueAnchor?,
		val target: ValueAnchor,
	)

	private var refusedCommit: CommitInputs? = null

	private var deferredPrefix: ValueAnchor? = null

	private var firstOffered: Solution? = null

	fun forgetRefusedCommit() {
		refusedCommit = null
	}

	fun abandonTip() {
		tipAbandoned = true
		refusedCommit = null
	}

	fun publishPrefix(anchor: ValueAnchor) {
		if (sink == null) return
		// Reject frames outside the publication window before querying terrain costs.
		val cursor = publications.cursor()
		val tip = publications.tip
		if (anchor.elapsed > publicationCap(cursor ?: -1) && !plungesFromWithin(anchor, cursor ?: -1)) return refuse(Refusal.CAP)
		if (tip != null) {
			if (!publications.upToDate) return refuse(Refusal.UNJUDGED)
			if (anchor.elapsed < tip.elapsed + searchConfig.horizonCommitFrames) return refuse(Refusal.SHORT)
		}
		val remaining = field.guide(anchor.stance)
		if (!remaining.isFinite() || remaining <= FINISH_VALUE_TICKS) return
		if (!field.guide(anchor.stance, SpeedClass.STOPPED).isFinite()) return refuse(Refusal.UNSTOPPABLE)
		if (incumbent.best?.anchor?.descendsFrom(anchor) == false) return refuse(Refusal.OFF_INCUMBENT)
		if (tip == null) {
			val walking = anchor.decision?.movement == MovementId.WALK && anchor.state.onGround && !anchor.state.touchingWater
			val minimum = if (walking) searchConfig.firstWalkFrames() else searchConfig.horizonCommitFrames
			if (anchor.elapsed < minimum && (anchor.decision as? TrajectoryDecision.Fall)?.water != true) return
			// A grounded prefix can start early only after the same braking and replay checks.
			if (!firstPublicationDue() && !(walking && live && clock.elapsedMillis() >= searchConfig.safePrefixDelayMillis)) {
				return deferPrefix(anchor)
			}
			if (remaining <= FIRST_PUBLISH_MIN_REMAINING_TICKS) return
		} else {
			if (incumbent.best == null && field.guideFor(tip) - field.guideFor(anchor) < MIN_COMMIT_PROGRESS_TICKS) return refuse(Refusal.NO_PROGRESS)
			if (budget.count - expansionsAtPublish < searchConfig.minCommitExpansions) return refuse(Refusal.TEMPO)
			val executing = cursor ?: return
			if (tip.elapsed - executing > searchConfig.horizonRunwayFrames) return
			if (!publishableOver(tip, anchor, executing)) return refuse(Refusal.UNPUBLISHABLE)
		}
		publishBraked(anchor)?.let(::refuse)
	}

	fun publishAfloat(root: ValueAnchor) {
		if (sink == null || publications.tip != null || !root.state.touchingWater || root.state.onGround) return
		val treading = finisher.treadTape(root) ?: return refuse(Refusal.NO_BRAKE)
		val certified = certifier.certify(treading) as? MotionPlanResult.Success ?: return refuse(Refusal.CERTIFY)
		publish(root, tailAnchor(root, certified, root.collisionEvents), certified, arrives = false)
	}

	fun publishFirst(solution: Solution, sealable: Boolean) {
		if (!live || sink == null || publications.tip != null || firstOffered === solution || !firstPublicationDue()) return
		firstOffered = solution
		for (candidate in solution.anchor.lineFrom(frontier.root)) {
			if (candidate.elapsed < searchConfig.horizonCommitFrames) continue
			if (field.guide(candidate.stance) <= FIRST_PUBLISH_MIN_REMAINING_TICKS) break
			if (publishBraked(candidate) == null) return
		}
		if (sealable && incumbent.ready(solution)) publishFinal(solution)
	}

	private var nextFallback = 0

	fun tryFirstPrefix() {
		if (sink == null || publications.tip != null || !firstPublicationDue()) return
		val anchor = deferredPrefix
		deferredPrefix = null
		if (anchor != null && frontier.canReach(anchor)) publishPrefix(anchor)
		if (publications.tip != null || budget.count < nextFallback) return
		// A live branch may pass the cap before the first publication window.
		// Walk its ancestors even if nothing has reached the parking horizon.
		nextFallback = budget.count + 128
		commit(urgent = false, along = incumbent.best?.anchor)
	}

	private fun firstPublicationDue(): Boolean =
		clock.elapsedMillis() >= searchConfig.safePrefixDelayMillis && budget.count >= searchConfig.minCommitExpansions

	private fun deferPrefix(anchor: ValueAnchor) {
		val held = deferredPrefix
		if (held == null || arrivalEstimate(anchor) < arrivalEstimate(held)) deferredPrefix = anchor
	}

	fun commit(urgent: Boolean, along: ValueAnchor? = null): Boolean {
		if (sink == null) return false
		val tip = publications.tip
		if (!urgent && budget.count - expansionsAtPublish < searchConfig.minCommitExpansions) return false
		if (!publications.upToDate) return false
		val executing = publications.cursor() ?: -1
		val floor = maxOf(frontier.root?.elapsed ?: 0, executing)
		val leaf = along?.takeIf { it.elapsed > floor }
		val target = leaf
			?: (if (frontier.hasParked) frontier.parkedEntries.minByOrNull { it.order } else frontier.bestLiveEntryDeeperThan(floor))?.anchor
			?: return false
		val inputs = CommitInputs(tip, frontier.root, publications.adopted(), leaf, target)
		if (inputs == refusedCommit) return false
		commitAttempts++
		if (tip != null && field.guideFor(tip) - field.guideFor(target) < MIN_COMMIT_PROGRESS_TICKS) return refuseCommit(inputs, Refusal.NO_PROGRESS)
		val cap = publicationCap(executing)
		fun tryCandidate(candidate: ValueAnchor): Boolean {
			if (tip == null && field.guide(candidate.stance) <= FINISH_VALUE_TICKS) return false
			if (tip != null && !publishableOver(tip, candidate, executing)) {
				refuse(Refusal.UNPUBLISHABLE)
				return false
			}
			return publishBraked(candidate) == null
		}
		// Prefer the latest in-budget anchor. Only store the overflow path,
		// which must be tried in the opposite order, nearest the cap first.
		var beyond: ArrayList<ValueAnchor>? = null
		var node: ValueAnchor? = target
		while (node != null && node !== inputs.root && node.parent != null && node.elapsed > floor) {
			if (node.elapsed > cap) {
				if (beyond == null) beyond = ArrayList()
				beyond.add(node)
			} else if (tryCandidate(node)) return true
			node = node.parent
		}
		if (beyond != null) {
			for (i in beyond.lastIndex downTo 0) if (tryCandidate(beyond[i])) return true
		}
		return refuseCommit(inputs, Refusal.COMMIT)
	}

	fun publishFinal(solution: Solution): Boolean {
		if (sink == null) return false
		val newest = publications.newest
		if (newest == null && !live) return false
		if (solution.score >= finalScore) return false
		if (newest != null && finalScore != Int.MAX_VALUE && solution.score + SWAP_FLOOR_GAIN_TICKS > tipArrival(newest.anchor)) return false
		if (!publications.adoptable(solution.anchor)) return false
		if (!publications.upToDate) return false
		val certified = certifier.certify(solution) as? MotionPlanResult.Success ?: return false
		val terminal = tailAnchor(solution.anchor, certified, solution.collisionEvents)
		finalScore = solution.score
		publish(terminal, terminal, certified, arrives = true)
		incumbent.seal(solution)
		return true
	}

	fun seal(solution: Solution): Solution? =
		solution.takeIf { !publishFinal(solution) && !incumbent.isSealed && publications.tip == null }

	private fun refuse(reason: Refusal) {
		refusals++
		refusalCounts[reason.ordinal]++
	}

	private fun refuseCommit(inputs: CommitInputs, reason: Refusal): Boolean {
		refuse(reason)
		refusedCommit = inputs
		return false
	}

	private fun publicationCap(executing: Int): Int =
		maxOf(executing, 0) + searchConfig.horizonCommitFrames * PUBLISH_RUNWAY_CHUNKS

	private fun plungesFromWithin(anchor: ValueAnchor, executing: Int): Boolean =
		anchor.decision?.movement == MovementId.FALL && (anchor.parent?.elapsed ?: Int.MAX_VALUE) <= publicationCap(executing)

	private fun publishableOver(tip: ValueAnchor, candidate: ValueAnchor, executing: Int): Boolean {
		if (executing >= 0 && publications.divergence(candidate) < executing + DIVERGENCE_MARGIN_FRAMES) return false
		if (candidate.descendsFrom(tip)) return candidate.elapsed > tip.elapsed
		if (tip.descendsFrom(candidate)) return false
		if (executing >= 0 && candidate.elapsed < executing + searchConfig.horizonCommitFrames) return false
		if (tipAbandoned) return true
		return arrivalEstimate(candidate) + SWAP_FLOOR_GAIN_TICKS <= tipArrival(tip)
	}

	private fun tipArrival(tip: ValueAnchor): Double =
		incumbent.best?.takeIf { it.anchor.descendsFrom(tip) }?.score?.toDouble() ?: arrivalEstimate(tip, staleAllowance())

	private fun staleAllowance(): Double =
		((budget.count - expansionsAtPublish - STALE_TIP_FLOOR_EXPANSIONS).toDouble() / STALE_TIP_RAMP_EXPANSIONS)
			.coerceIn(0.0, 1.0) * STALE_TIP_MAX_TICKS

	private fun arrivalEstimate(anchor: ValueAnchor, allowance: Double = 0.0): Double =
		anchor.arrivalEstimate(field.guideFor(anchor), allowance)

	private fun publishBraked(anchor: ValueAnchor): Refusal? {
		val braked = finisher.brakeToStop(anchor) ?: return Refusal.NO_BRAKE
		if ((braked.tailFrames.lastOrNull()?.state ?: anchor.state).eyeInWater) return Refusal.SUBMERGED
		val certified = certifier.certify(braked) as? MotionPlanResult.Success ?: return Refusal.CERTIFY
		publish(anchor, tailAnchor(anchor, certified, anchor.collisionEvents), certified, arrives = false)
		return null
	}

	private fun publish(anchor: ValueAnchor, brake: ValueAnchor, certified: MotionPlanResult.Success, arrives: Boolean) {
		deferredPrefix = null
		publications.record(anchor, brake, certified)
		expansionsAtPublish = budget.count
		refusedCommit = null
		tipAbandoned = false
		sink?.invoke(certified, arrives)
	}

	private fun tailAnchor(parent: ValueAnchor, certified: MotionPlanResult.Success, collisionEvents: Int): ValueAnchor {
		val frames = certified.plan.frames
		var link = parent
		fun linkTo(until: Int) {
			val tail = frames.subList(link.elapsed, until)
			val state = tail.last().state
			val from = link.elapsed
			val edits = certified.plan.edits.filter { it.frame in from until until }
			link = ValueAnchor(
				state = state,
				stance = heldStanceOf(field.view, state),
				elapsed = until,
				collisionEvents = collisionEvents,
				inputSwitches = parent.inputSwitches,
				parent = link,
				inputs = tail.map { it.input },
				trace = probe.traceOf(tail),
				jumps = parent.jumps,
				edits = if (edits.isEmpty()) link.edits else link.edits + edits.map { it.cell },
			)
		}
		if (!frames.last().state.onGround) {
			val level = stanceOf(frames.last().state).y
			for (until in parent.elapsed + 1 until frames.size) {
				if (until - link.elapsed >= HOLD_LINK_FRAMES && field.floatsAt(frames[until - 1].state, level)) linkTo(until)
			}
		}
		linkTo(frames.size)
		return link
	}

	private companion object {
		const val MIN_COMMIT_PROGRESS_TICKS = 1.0

		const val STALE_TIP_FLOOR_EXPANSIONS = 2000

		const val STALE_TIP_RAMP_EXPANSIONS = 4000

		const val STALE_TIP_MAX_TICKS = 30.0

		const val FIRST_PUBLISH_MIN_REMAINING_TICKS = 30.0

		const val PUBLISH_RUNWAY_CHUNKS = 3

		const val HOLD_LINK_FRAMES = 10
	}
}
