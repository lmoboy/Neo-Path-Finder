package com.nekiplay.neopathfinder.pathing.session

import com.lambda.Lambda.LOG
import com.lambda.context.SafeContext
import com.nekiplay.neopathfinder.pathing.execution.ExecutionDeviation
import com.nekiplay.neopathfinder.pathing.execution.ImprovementArbiter
import com.nekiplay.neopathfinder.pathing.execution.TrajectoryExecutionCursor
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulator
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.physics.SimulationEnvironment
import com.nekiplay.neopathfinder.pathing.physics.SimulationEnvironmentException
import com.nekiplay.neopathfinder.pathing.search.PublishedPath
import com.nekiplay.neopathfinder.pathing.search.TrajectoryPlan
import com.nekiplay.neopathfinder.pathing.search.replaysUnchanged
import com.nekiplay.neopathfinder.pathing.session.AlignmentController.Companion.FIRST_FRAME_LOOK_EPSILON
import com.nekiplay.neopathfinder.pathing.session.AlignmentController.Companion.START_DRIFT_TOLERANCE
import com.nekiplay.neopathfinder.pathing.session.PathingSession.Companion.ALIGNMENT_INPUT
import com.nekiplay.neopathfinder.pathing.session.PathingSession.Companion.PATHING_SOURCE
import com.nekiplay.neopathfinder.pathing.session.PathingSession.State
import com.lambda.interaction.managers.rotating.Rotation
import com.lambda.util.CommunicationUtils.info
import kotlin.math.abs
internal class TapeAdmission(private val walk: PathingSession) {

	fun SafeContext.begin(path: PublishedPath) {
		walk.afloatStart?.let { afloat ->
			walk.afloatStart = null
			if (afloat.state == path.plan.initialState) return joinAfloat(path, player.tickCount - afloat.age)
		}
		executionEnvironmentDeviation(path, nextFrame = 0)?.let { return staleBeforeExecution(it) }

		val drift = with(walk.alignment) { startDrift(path) }
		if (drift > START_DRIFT_TOLERANCE) {
			if (walk.launcher.current == null) return with(walk) { planTrajectory() }
			return with(walk) { recoverOrFail("moved %.2f blocks while planning".format(drift)) }
		}

		val yawDrift = with(walk.alignment) { launchLookError(path) }
		if (yawDrift > FIRST_FRAME_LOOK_EPSILON) {
			walk.telemetry.published = path
			walk.alignment.beginAligning(path)
			walk.tickInput = ALIGNMENT_INPUT
			walk.state = State.Aligning(walk.leg + 1, yawDrift)
			info(
				"Certified trajectory; aligning the look by %.2f° before replay.".format(yawDrift),
				PATHING_SOURCE,
			)
			return
		}

		install(path)
	}

	fun SafeContext.adopt(path: PublishedPath) {
		val replay = walk.replay
		when (val verdict = ImprovementArbiter.judge(
			running = replay?.path,
			cursorFrame = replay?.cursor?.nextFrame,
			awaitingObservation = replay?.cursor?.awaitingObservation == true,
			offered = path,
			runningInvalid = replay?.repairDeadline != null,
		)) {
			ImprovementArbiter.Verdict.BeginFresh -> begin(path)

			is ImprovementArbiter.Verdict.Keep -> keepRunning(path, verdict.reason)

			ImprovementArbiter.Verdict.DeferForObservation -> replay?.pendingImprovement = path

			is ImprovementArbiter.Verdict.Adopt -> {
				val frame = verdict.frame
				executionEnvironmentDeviation(path, nextFrame = frame)?.let { deviation ->
					return keepRunning(path, "publication environment changed: $deviation")
				}
				val repairCut = replay?.repairDeadline
				replay(path, frame)
				walk.launcher.progressed()
				if (repairCut != null) {
					walk.telemetry.countRepair()
					LOG.info("Adopted the repaired tape at frame {} (cut was frame {})", frame, repairCut)
				}
				walk.state = State.Executing(frame, path.plan.tape.frameCount, walk.leg)
				walk.telemetry.countAdoption(path.plan.tape.frameCount)
			}
		}
	}

	fun SafeContext.join(path: PublishedPath) {
		executionEnvironmentDeviation(path, nextFrame = 0)?.let { return staleBeforeExecution(it) }
		replay(path, frame = 0)
		walk.state = State.Executing(0, path.plan.tape.frameCount, walk.leg)
		LOG.info("Joined a {}-frame trajectory planned past the push", path.plan.tape.frameCount)
	}

	private fun SafeContext.joinAfloat(path: PublishedPath, frame: Int) {
		if (frame >= path.plan.tape.frameCount) return with(walk) { recoverOrFail("treaded $frame frames before the first tape arrived") }
		executionEnvironmentDeviation(path, nextFrame = frame)?.let { return staleBeforeExecution(it) }
		walk.alignment.installed()
		replay(path, frame)
		walk.leg++
		walk.state = State.Executing(frame, path.plan.tape.frameCount, walk.leg)
		info("Certified trajectory afloat; joined it at frame $frame after treading water while planning.", PATHING_SOURCE)
	}

	private fun SafeContext.staleBeforeExecution(deviation: ExecutionDeviation) = with(walk) {
		recover("certified plan became stale before execution: $deviation", reuseCoarseState = true,
			resumeRoute = deviation is ExecutionDeviation.PhysicsProfile)
	}

	private fun keepRunning(rejected: PublishedPath, reason: String) {
		walk.launcher.current?.refuse(rejected.publicationSequence.toLong())
		walk.telemetry.countRejectedImprovement()
		walk.replay?.takeIf { it.holding }?.let { held ->
			held.heldRefusals++
			held.lastHeldRefusal = reason
		}

		LOG.debug("Pathing kept the running tape: $reason (${rejected.plan.tape.frameCount} frames offered)")
	}

	fun SafeContext.install(path: PublishedPath) {
		executionEnvironmentDeviation(path, nextFrame = 0)?.let { return staleBeforeExecution(it) }
		walk.faceStart(path.plan)
		reportTurnBudget(path)
		walk.alignment.installed()
		replay(path, frame = 0)
		walk.leg++
		walk.state = State.Executing(0, path.plan.tape.frameCount, walk.leg)
		info(
			"Certified continuous trajectory: ${path.route.nodes.first()} -> ${path.route.goal}, " +
					"${path.plan.tape.frameCount} frames, ${path.attempts} attempts, " +
					"${path.planMillis} ms, ${path.controlSegments} continuous segment(s)" +
					path.spliceFrames.takeIf { it.isNotEmpty() }
						?.let { ", predicted splice frames ${it.joinToString()}" }.orEmpty(),
			PATHING_SOURCE,
		)
	}
	/**
	 * The planner now prices turns against the same per-tick cap the executor replays, so a tape
	 * that still turns faster than the cap means the two models drifted apart. Log once per plan.
	 */
	private fun reportTurnBudget(path: PublishedPath) {
		val cap = walk.request.rotationConfig.turnSpeed
		if (!cap.isFinite() || cap <= 0.0) return
		var previous = path.plan.initialState.rotation
		for (frame in 0 until path.plan.tape.frameCount) {
			val state = path.plan.frames.getOrNull(frame)?.state ?: return
			val turn = abs(Rotation.wrap(state.rotation.yaw - previous.yaw))
			// A mouse count of slack: the tape lives on the mouse grid, which can sit half a count
			// past a round cap without the plan having exceeded it in any meaningful way.
			val slack = path.plan.physicsProfile.look?.degreesPerCount ?: 1e-6
			if (turn > cap + slack) {
				LOG.warn(
					"Pathing tape turn {}° exceeds cap {}° at frame {}",
					"%.2f".format(turn), "%.2f".format(cap), frame,
				)
				return
			}
			previous = state.rotation
		}
	}


	private fun replay(path: PublishedPath, frame: Int) {
		walk.telemetry.published = path
		walk.replay = Replay(path, TrajectoryExecutionCursor(path.plan, frame, walk.journey?.world?.terrainSnapshot))
		walk.launcher.current?.adopt(frame, path.publicationSequence.toLong())
	}

	fun SafeContext.executionEnvironmentDeviation(
		path: PublishedPath,
		nextFrame: Int,
		untilFrame: Int = path.plan.tape.frameCount,
		afterInput: Boolean = false,
	): ExecutionDeviation? {
		val liveProfile = with(walk) { liveProfile() }
		val world = walk.journey?.world
		if (!path.plan.acceptsProfile(liveProfile, world?.terrainSnapshot, nextFrame, afterInput)) {
			return ExecutionDeviation.PhysicsProfile(path.plan.physicsProfile, liveProfile)
		}
		if (world == null) return null
		val replay = walk.replay?.takeIf { it.path === path }
		val since = maxOf(path.plan.snapshotRevision, replay?.verifiedRevision ?: Long.MIN_VALUE)
		val revision = world.revision
		if (revision <= since) return null
		val mutation = world.mutationsSince(since)
			.firstOrNull { path.plan.reads(it, nextFrame, untilFrame) } ?: return null
		if (replay != null) {
			if (path.plan.replaysUnchanged(world.terrainSnapshot, nextFrame, untilFrame)) {
				replay.verifiedRevision = revision
				walk.telemetry.countVerifiedChange()
				return null
			}
		}
		return ExecutionDeviation.WorldChanged(path.plan.snapshotRevision, mutation)
	}

}

internal fun TrajectoryPlan.acceptsProfile(
	live: PlayerPhysicsProfile,
	terrain: SimulationEnvironment?,
	frame: Int,
	afterInput: Boolean,
): Boolean {
	if (physicsProfile.isCompatibleWith(live)) return true
	// Some servers lower step height during a drop and restore it on landing.
	if (!physicsProfile.copy(stepHeight = live.stepHeight).isCompatibleWith(live)) return false
	// The cursor checks the observed result of an input that already ran.
	if (afterInput || frame == tape.frameCount) return true
	if (terrain == null || tape[frame].use != null) return false

	// Check only the upcoming input. A later climb or sneak near a ledge can still depend on step height.
	val start = if (frame == 0) initialState else frames[frame - 1].state
	return try {
		MovementSimulator(live, terrain, start).tickMovement(tape[frame]) == frames[frame].state
	} catch (_: SimulationEnvironmentException) {
		false
	}
}
