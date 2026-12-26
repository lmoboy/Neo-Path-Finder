package com.nekiplay.neopathfinder.pathing.session

import com.nekiplay.neopathfinder.pathing.search.ExecutionFeedback

internal class PlanningSession(@Volatile private var attached: Boolean = true) : ExecutionFeedback {
	@Volatile
	var isCancelled = false
		private set

	var launchRevision: Long = -1L

	var job: PlanningJob? = null

	var preparation: PlanningPreparation? = null

	@Volatile
	private var executionFrame: Int? = null

	@Volatile
	private var holding = false

	@Volatile
	private var adopted: Long = 0L

	@Volatile
	private var refused: Long = 0L

	fun attach() {
		attached = true
	}

	fun updateExecutionFrame(frame: Int?) {
		executionFrame = frame
	}

	fun hold(frame: Int) {
		executionFrame = frame
		holding = true
	}

	// A refused complete plan cannot be refined against the shorter tape still in use.
	// Let completion offer the best plan and release the launcher for a successor.
	fun canRefineLive(spineSequence: Int): Boolean =
		cursorFrame() != null && !holding && (refused < spineSequence || adopted >= spineSequence)

	fun adopt(frame: Int, sequence: Long) {
		holding = false
		executionFrame = frame
		adopted = sequence
	}

	fun refuse(sequence: Long) {
		refused = maxOf(refused, sequence)
	}

	override fun cursorFrame(): Int? = if (attached) executionFrame else null

	override fun adoptedSequence(): Long = if (attached) adopted else Long.MAX_VALUE

	override fun refusedSequence(): Long = if (attached) refused else 0L

	fun cancel() {
		isCancelled = true
	}
}
