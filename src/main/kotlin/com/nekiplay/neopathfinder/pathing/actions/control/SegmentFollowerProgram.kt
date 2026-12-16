package com.nekiplay.neopathfinder.pathing.actions.control

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.ControlProgram
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.LaunchTrigger
import com.nekiplay.neopathfinder.pathing.core.HorizontalPoint
import com.nekiplay.neopathfinder.pathing.core.alongEdge
import com.nekiplay.neopathfinder.pathing.core.horizontalDistance
import com.nekiplay.neopathfinder.pathing.launch.AirPlan
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.Turning
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.cos
/** Below this yaw error the walk holds full speed; the arc only matters through bends. */
private const val FULL_SPEED_TURN_DEGREES = 15.0

/** Past this yaw error the walk stops and pivots instead of sliding. */
private const val TURN_STOP_DEGREES = 90.0

/** Kept so a corner is an arc, not a full stop followed by a hop. */
private const val MIN_CORNER_FORWARD = 0.35

/** Ignore sub-degree yaw corrections so the head does not jitter on a straight line. */
private const val TARGET_DEADBAND_DEGREES = 1.0

/** Corner cut only makes sense on gentle bends; on a sharp one it aims past the point. */
private const val SHARP_TURN_DEGREES = 45.0

/** Bend at a node that counts as a corner: below it the walk cuts, at or above it aims at the node. */
private const val CORNER_TURN_DEGREES = 25.0

/** Bend above which the walk starts braking; at sprint even a small one needs the arc. */
private const val CORNER_BRAKE_DEGREES = 8.0

/** Inside this distance of a real corner the walk aims at the node, not past it. */
private const val CORNER_AIM_BLOCKS = 1.2

/** Share of the achievable curvature the walk uses, leaving margin for friction and lag. */
private const val CORNER_CURVATURE_USE = 0.8

/** User tolerance for a corner node: inside this the walk yields and pivots if it must. */
private const val CORNER_REACH_BLOCKS = 0.15

/** Never crawl slower than this on the approach, or the walk reads as stop-and-go. */
private const val CORNER_MIN_FORWARD = 0.15

/** Vanilla ground friction: 0.91 drag times the default 0.6 slipperiness. */
private const val GROUND_FRICTION = 0.91 * 0.6

/** In the air only 0.91 of the horizontal velocity survives each tick. */
private const val AIR_FRICTION = 0.91

/** Below this the velocity carries no usable direction, so aim straight at the node. */
private const val STEER_MIN_SPEED = 0.05

/** Sprint is released once the walk slows to this share of its cruise speed. */
private const val SPRINT_HOLD_FORWARD = 0.99

private const val VIA_RELEASE_LEAD = 0.45

internal class SegmentFollowerProgram(
	nodes: List<HorizontalPoint>,
	private val sprint: Boolean,
	private val lookAheadNodes: Int,
	private val launch: LaunchTrigger?,
	private val turning: Turning,
	private val easeTurns: Boolean = false,
	private val holdTicks: Int = Int.MAX_VALUE,
	private val airPlan: AirPlan? = null,
	private val holdJumpInFlight: Boolean = false,
	private var via: HorizontalPoint? = null,
) : ControlProgram {
	private var airborneTicks = 0
	private val pursuit = PursuitTracker(nodes)
	private val origin = nodes.first()

	override fun input(frame: Int, observed: MovementSimulationState): MovementSimulationInput {
		pursuit.advance(observed)
		val jump = launch?.press(observed) == true
		via = via?.takeIf { alongEdge(origin, it, observed.position.x, observed.position.z) < horizontalDistance(origin, it) - VIA_RELEASE_LEAD }

		val aimIndex = minOf(pursuit.nodes.lastIndex, pursuit.progressIndex + lookAheadNodes)
		val bend = bendAt(aimIndex)
		// Look one node further so braking starts before the corner, not on top of it.
		val bendNext = bendAt(aimIndex + 1)
		val bendAhead = maxOf(bend, bendNext)
		// Brake for the node the bend is actually at. Measuring to the node one before it started
		// the braking a whole segment late, which is what carried sprint speed into the corner.
		val cornerIndex = if (bendNext > bend) aimIndex + 1 else aimIndex
		val cornerNode = pursuit.targetAlong(cornerIndex)
		val approach = hypot(cornerNode.x - observed.position.x, cornerNode.z - observed.position.z)
		val speed = hypot(observed.velocity.x, observed.velocity.z)
		val corner = cornerForward(approach, bendAhead, speed)
		// Near a real corner, aim at the node itself: look-ahead cutting is what carries the body
		// wide of a turn it is already committed to making.
		val cornerAim = bendAhead > CORNER_TURN_DEGREES && approach <= CORNER_AIM_BLOCKS
		val aimPoint = if (cornerAim) cornerNode else via ?: pursuit.targetAlong(aimIndex)
		var desiredYaw = steerYaw(aimPoint, observed)
		var yawError = Rotation.wrap(desiredYaw - observed.rotation.yaw)
		if (!cornerAim && via == null && bendAhead <= CORNER_TURN_DEGREES &&
			abs(yawError) in FULL_SPEED_TURN_DEGREES..SHARP_TURN_DEGREES
		) {
			// Aim past a gentle bend so the turn is one arc instead of a rotate-then-walk staircase.
			// Sharp corners keep the immediate target: cutting them drives past the point.
			desiredYaw = steerYaw(pursuit.targetAlong(aimIndex + 1), observed)
			yawError = Rotation.wrap(desiredYaw - observed.rotation.yaw)
		}
		val rotation = if (abs(yawError) < TARGET_DEADBAND_DEGREES) {
			observed.rotation
		} else {
			turning.yawTo(observed, desiredYaw)
		}

		val flying = jump || (launch?.hasFired == true && !observed.onGround)
		val jumpKey = jump || (holdJumpInFlight && flying)
		if (flying) airborneTicks++ else airborneTicks = 0
		val coasting = flying && airborneTicks > holdTicks

		val steered = if (via == null && flying && !observed.onGround) airPlan?.steer(observed, rotation.yaw, airborneTicks) else null
		val cruise = if (easeTurns) easedForward(yawError) else 1.0
		// Sprinting into a bend is what carries the body past the node; release it on the approach.
		val forward = minOf(cruise, corner)
		val sprinting = sprint && forward > SPRINT_HOLD_FORWARD

		return MovementSimulationInput(
			forward = when {
				steered != null -> steered.forward
				coasting -> 0.0
				else -> forward
			},
			strafe = steered?.strafe ?: 0.0,
			sprint = sprinting,
			jump = jumpKey,
			rotation = rotation,
		)
	}

	/**
	 * Corner speed: full speed straight, a cosine falloff through the bend, and a stop only for
	 * near-reversals. The old rule dropped to zero above 50°, which read as a stutter, not a turn.
	 */
	private fun easedForward(yawError: Double): Double {
		val error = abs(yawError)
		if (error > TURN_STOP_DEGREES) return 0.0
		if (error <= FULL_SPEED_TURN_DEGREES) return 1.0
		return cos(Math.toRadians(minOf(error, 90.0))).coerceIn(MIN_CORNER_FORWARD, 1.0)
	}

	/** Yaw change the path makes at [index], in degrees. Zero for the ends and for straight runs. */
	private fun bendAt(index: Int): Double {
		val nodes = pursuit.nodes
		if (index <= 0 || index >= nodes.lastIndex) return 0.0
		val inX = nodes[index].x - nodes[index - 1].x
		val inZ = nodes[index].z - nodes[index - 1].z
		val outX = nodes[index + 1].x - nodes[index].x
		val outZ = nodes[index + 1].z - nodes[index].z
		if (inX == 0.0 && inZ == 0.0 || outX == 0.0 && outZ == 0.0) return 0.0
		val incoming = Math.toDegrees(Math.atan2(inX, inZ))
		val outgoing = Math.toDegrees(Math.atan2(outX, outZ))
		return abs(Rotation.wrap(outgoing - incoming))
	}

	/**
	 * Corner speed: full speed straight, then a taper keyed to the remaining distance so the node
	 * is crossed slowly instead of being overrun at sprint speed and corrected afterwards.
	 */
	private fun cornerForward(distanceToNode: Double, bend: Double, speed: Double): Double {
		if (bend <= CORNER_BRAKE_DEGREES) return 1.0
		if (distanceToNode <= CORNER_REACH_BLOCKS) return 0.0
		val yawRate = Math.toRadians(turning.degreesPerTick)
		if (!yawRate.isFinite() || yawRate <= 0.0) return 1.0
		// A `bend`-degree turn spread over `distanceToNode` blocks needs curvature `bend / distance`.
		// The body can only supply `yawRate / speed`, so the fastest it may enter at is
		// `yawRate * distance / bend`. Braking is therefore driven by speed, not by a fixed radius.
		val maxSpeed = yawRate * distanceToNode / Math.toRadians(minOf(bend, 90.0)) * CORNER_CURVATURE_USE
		if (speed <= maxSpeed) return 1.0
		return (maxSpeed / speed).coerceIn(CORNER_MIN_FORWARD, 1.0)
	}

	/**
	 * Yaw whose input acceleration turns the *velocity* onto [node].
	 *
	 * Vanilla never rotates the velocity vector with the look direction: a tick is
	 * `velocity = friction * velocity + acceleration * input(yaw)`, and the body only moves by the
	 * velocity. Aiming the yaw at the node therefore drifts wide whenever the body already carries
	 * speed, so aim the input at `nodeDirection * speed - friction * velocity` instead.
	 */
	private fun steerYaw(node: HorizontalPoint, observed: MovementSimulationState): Double {
		val friction = if (observed.onGround) GROUND_FRICTION else AIR_FRICTION
		val velocityX = observed.velocity.x
		val velocityZ = observed.velocity.z
		val speed = hypot(velocityX, velocityZ).coerceAtLeast(STEER_MIN_SPEED)
		val offsetX = node.x - observed.position.x
		val offsetZ = node.z - observed.position.z
		val distance = hypot(offsetX, offsetZ)
		if (distance <= 1e-6) return observed.rotation.yaw
		val inputX = offsetX / distance * speed - friction * velocityX
		val inputZ = offsetZ / distance * speed - friction * velocityZ
		if (hypot(inputX, inputZ) <= 1e-6) return observed.rotation.yaw
		val aim = HorizontalPoint(observed.position.x + inputX, observed.position.y, observed.position.z + inputZ)
		return yawTowards(aim, observed)
	}
}
