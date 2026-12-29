package com.lambda.interaction.managers.rotating

import com.lambda.Lambda
import com.lambda.event.events.TickEvent
import com.lambda.event.listener.SafeListener.Companion.listen
import net.minecraft.client.player.ClientInput
import net.minecraft.world.entity.player.Input
import net.minecraft.world.phys.Vec2
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Tick-driven rotation with lambda's split between the rotation that is sent to
 * the server ([serverRotation]) and the rotation the movement engine steers by
 * ([activeRotation]). The client camera is deliberately left alone; the packet
 * mixin substitutes [headYaw]/[headPitch] when sending movement packets, and
 * [redirectStrafeInputs] converts path-relative input back into the camera frame.
 */
/** Visible head follow factor per tick; the plan may turn far faster than an eye can follow. */
private const val HEAD_FOLLOW = 0.55f

/** Hard cap on a single tick's visible head step, so a 180° flip still reads as a head turn. */
private const val HEAD_MAX_STEP_DEGREES = 25f

/** Ignore sub-degree head corrections; they are invisible and only add jitter. */
private const val HEAD_DEADBAND_DEGREES = 1.5f

object RotationManager {
	private var leaseOwner: Any? = null
	private var vanillaOverridePredicate: (() -> Boolean)? = null

	private val hand = MouseHand(System.nanoTime())
	private var tickCounter = 0L

	var yawRequest: IRotationRequest? = null
		private set

	@JvmStatic
	var activeRotation = Rotation.ZERO
		private set

	@JvmStatic
	var serverRotation = Rotation.ZERO
		private set

	@JvmStatic
	var prevServerRotation = Rotation.ZERO
		private set

	private var frozenTick = false
	private var frozenTickYaw: Float? = null
	private var frozenTickPitch: Float? = null

	/**
	 * Rotation the current tick's movement is computed with. Frozen on the first
	 * read and reused until the packet goes out: vanilla reads the movement yaw
	 * inside aiStep, the request can then be satisfied or dropped later in the
	 * same tick, and the server must still receive the yaw the client actually
	 * moved with -- otherwise it predicts another direction and flags Simulation.
	 */
	private fun liveYaw(): Float? {
		val request = yawRequest
		if (request == null || request.rotationConfig.rotationMode == RotationMode.Silent) return null
		return if (request.yaw != null) activeRotation.yawF else null
	}

	private fun livePitch(): Float? {
		val request = yawRequest
		if (request == null || request.rotationConfig.rotationMode == RotationMode.Silent) return null
		return if (request.pitch != null) activeRotation.pitchF else null
	}

	private fun freezeTick() {
		frozenTick = true
		frozenTickYaw = liveYaw()
		frozenTickPitch = livePitch()
	}

	@JvmStatic
	fun tickMovementYaw(): Float? = if (frozenTick) frozenTickYaw else liveYaw()

	/**
	 * Re-freezes after {@code MovementEvent.InputUpdate} submitted this tick's frame
	 * rotation. {@code beginSilentTick} runs at the head of {@code aiStep}, before the
	 * engine picks the frame, so its snapshot still holds the previous rotation; the
	 * movement itself happens after the input stage and must use the new one.
	 */
	@JvmStatic
	fun refreezeTick() {
		freezeTick()
		// The engine picks this tick's frame during InputUpdate, so the body has to be
		// pointed at the new rotation now: travel, the jump impulse and collision
		// facing all run after this point.
		val request = yawRequest ?: return
		val player = Lambda.mc.player ?: return
		silentLocked = request.rotationConfig.rotationMode == RotationMode.Lock
		if (!silentSaved) {
			// The request only appeared during InputUpdate, so the camera was never saved.
			silentSaved = true
			savedYaw = player.yRot
			savedPitch = player.xRot
			savedHeadYaw = player.yHeadRot
			savedBodyYaw = player.yBodyRot
			player.yHeadRotO = player.yHeadRot
			player.yBodyRotO = player.yBodyRot
		}
		if (request.yaw != null) {
			player.yRot = activeRotation.yawF
			player.yHeadRot = activeRotation.yawF
			player.yBodyRot = activeRotation.yawF
		}
		if (request.pitch != null) player.xRot = activeRotation.pitchF
	}

	@JvmStatic
	fun tickMovementPitch(): Float? = if (frozenTick) frozenTickPitch else livePitch()

	private fun unfreezeTick() {
		frozenTick = false
		frozenTickYaw = null
		frozenTickPitch = null
	}

	val movementYaw: Float? get() = tickMovementYaw()

	val movementPitch: Float? get() = tickMovementPitch()

	/** True when the server has not been told the current active rotation yet. */
	@JvmStatic
	fun rotationMismatch(): Boolean =
		kotlin.math.abs(net.minecraft.util.Mth.wrapDegrees(activeRotation.yawF - serverRotation.yawF)) > 1.0e-5f ||
			kotlin.math.abs(activeRotation.pitchF - serverRotation.pitchF) > 1.0e-5f

	/** True while the path owns the rotation; everything else must behave like vanilla. */
	@JvmStatic
	fun isRotating(): Boolean = tickMovementYaw() != null

	/** Yaw the server should see, or null to use the camera yaw. */
	@JvmStatic
	val headYaw: Float?
		get() = tickMovementYaw()

	/** Smoothed yaw for the rendered model, or null when nothing is being rotated. */
	@JvmStatic
	val renderHeadYaw: Float?
		get() = if (yawRequest == null) null else if (visibleHeadYaw.isNaN()) activeRotation.yawF else visibleHeadYaw

	/** Pitch the server should see, or null to use the camera pitch. */
	@JvmStatic
	val headPitch: Float?
		get() = tickMovementPitch()

	/**
	 * Body target for vanilla tickHeadTurn. Lock already has the real camera on the
	 * path, so vanilla must compute the body turn from actual movement instead.
	 */
	@JvmStatic
	fun getBodyTargetYaw(): Float? {
		val request = yawRequest ?: return null
		if (request.rotationConfig.rotationMode == RotationMode.Lock) return null
		return if (request.yaw != null) activeRotation.yawF else null
	}

	fun lease(owner: Any) { leaseOwner = owner }
	fun release(owner: Any) {
		if (leaseOwner !== owner) return
		leaseOwner = null
		clear()
	}

	private var silentSaved = false
	private var silentLocked = false
	private var savedYaw = 0f
	private var savedPitch = 0f
	private var savedHeadYaw = 0f
	private var savedBodyYaw = 0f

	/**
	 * Temporarily points the real body at [activeRotation] for the duration of
	 * one movement tick, then restores the camera. Vanilla movement is computed
	 * from the body yaw, so the path input stays body-relative, while the player
	 * never sees the camera snap: lambda's silent rotation.
	 * <p>
	 * [RotationMode.Lock] keeps the same silent body handling but leaves the
	 * camera on [activeRotation] at the end of the tick, so the real view follows
	 * the path while movement still reads the body yaw.
	 */
	@JvmStatic
	fun beginSilentTick() {
		val player = Lambda.mc.player ?: return
		// Freeze here and nowhere else: the frame rotation for this tick was submitted
		// during TickEvent.Pre, so everything vanilla reads inside aiStep and the packet
		// sent afterwards agree. Freezing on a read would catch the previous rotation.
		freezeTick()
		val request = yawRequest ?: return
		silentLocked = request.rotationConfig.rotationMode == RotationMode.Lock
		if (silentSaved) return
		silentSaved = true
		savedYaw = player.yRot
		savedPitch = player.xRot
		savedHeadYaw = player.yHeadRot
		savedBodyYaw = player.yBodyRot
		player.yHeadRotO = player.yHeadRot
		player.yBodyRotO = player.yBodyRot
		if (request.yaw != null) {
			// The body really points at the path rotation for this tick, like lambda's
			// silent rotation: vanilla movement, the jump impulse and every collision
			// facing then agree with the yaw the packet carries. Sync restores the
			// camera in endSilentTick before anything renders; Lock keeps it there.
			player.yRot = activeRotation.yawF
			player.yHeadRot = activeRotation.yawF
			player.yBodyRot = activeRotation.yawF
		}
		if (request.pitch != null) player.xRot = activeRotation.pitchF
	}

	@JvmStatic
	fun endSilentTick() {
		if (!silentSaved) return
		silentSaved = false
		val locked = silentLocked
		silentLocked = false
		val player = Lambda.mc.player ?: return
		if (!locked) {
			// Silent/Sync: the camera must stay where the player left it.
			player.yRot = savedYaw
			player.xRot = savedPitch
		}
		if (yawRequest != null) {
			// Head follows the path immediately. Under Lock the body starts from its
			// previous tick and is advanced by vanilla's 0.3 lerp, so the model turns
			// like a real player instead of snapping level with the camera.
			player.yHeadRot = activeRotation.yawF
			player.yBodyRot = if (locked) savedBodyYaw else activeRotation.yawF
		} else if (locked) {
			// Lock already moved the real view. Keep the head on the camera, but let
			// the body keep its previous yaw and settle with vanilla smoothing.
			player.yHeadRot = player.yRot
			player.yBodyRot = savedBodyYaw
		} else {
			player.yHeadRot = savedHeadYaw
			player.yBodyRot = savedBodyYaw
		}
	}

	/**
	 * Last word on the visible orientation: LivingEntity.tick runs after aiStep
	 * and recomputes yBodyRot/yHeadRot, so apply the path rotation at its tail.
	 */
	@JvmStatic
	fun applyVisibleRotation(player: net.minecraft.client.player.LocalPlayer) {
		val request = yawRequest ?: return
		if (request.rotationConfig.rotationMode == RotationMode.Follow && request.yaw != null) {
			player.yRot = travelYaw(player.yRot, player.x - player.xOld, player.z - player.zOld,
				request.rotationConfig.turnSpeed)
		}
		val head = smoothVisibleHead(player.yHeadRot, activeRotation.yawF)
		updateVisibleBody(player)
		player.yHeadRot = head
		player.yBodyRot = visibleBodyYaw
		player.yHeadRotO = previousVisibleHeadYaw
		player.yBodyRotO = previousVisibleBodyYaw
	}

	private var visibleBodyYaw = Float.NaN
	private var previousVisibleBodyYaw = Float.NaN
	private var visibleHeadYaw = Float.NaN
	private var previousVisibleHeadYaw = Float.NaN
	/** Silent/Sync: body follows movement with lambda's 0.3 lerp. Lock uses vanilla body lag. */
	private fun updateVisibleBody(player: net.minecraft.client.player.LocalPlayer) {
		if (yawRequest?.rotationConfig?.rotationMode == RotationMode.Lock) {
			// Lock moves the real view, so the body needs no separate aim: vanilla
			// tickHeadTurn has already advanced it from the previous tick by 0.3.
			previousVisibleBodyYaw = player.yBodyRotO
			visibleBodyYaw = player.yBodyRot
			return
		}
		// Follow the smoothed head, not the packet yaw, or the body snaps ahead of the visible head.
		val head = if (visibleHeadYaw.isNaN()) activeRotation.yawF else visibleHeadYaw
		var renderYaw = if (visibleBodyYaw.isNaN()) player.yBodyRot else visibleBodyYaw
		if (renderYaw.isNaN()) renderYaw = head
		var offset = renderYaw
		val dx = player.x - player.xOld
		val dz = player.z - player.zOld
		if (dx * dx + dz * dz > 0.0025000002) {
			var moveAngle = (Math.atan2(dz, dx) * 57.295776 - 90.0).toFloat()
			val diff = kotlin.math.abs(net.minecraft.util.Mth.wrapDegrees(head - moveAngle))
			if (diff > 95.0f && diff < 265.0f) moveAngle -= 180.0f
			offset = moveAngle
		}
		var proposed = renderYaw + net.minecraft.util.Mth.wrapDegrees(offset - renderYaw) * 0.3f
		val headDiff = net.minecraft.util.Mth.wrapDegrees(head - proposed)
		if (kotlin.math.abs(headDiff) > 50.0f) proposed += headDiff - kotlin.math.sign(headDiff) * 50.0f
		previousVisibleBodyYaw = if (visibleBodyYaw.isNaN()) proposed else visibleBodyYaw
		visibleBodyYaw = net.minecraft.util.Mth.wrapDegrees(proposed)
	}

	@JvmStatic
	fun getVisibleBodyYaw(): Float = visibleBodyYaw

	/**
	 * The plan may turn 40-70° per tick (Instant: 180°). Showing that raw reads as a snap-cut,
	 * so the visible head follows with a bounded step and ignores sub-degree noise.
	 */
	private fun smoothVisibleHead(current: Float, target: Float): Float {
		if (visibleHeadYaw.isNaN()) {
			visibleHeadYaw = current
			previousVisibleHeadYaw = current
		}
		val delta = net.minecraft.util.Mth.wrapDegrees(target - visibleHeadYaw)
		previousVisibleHeadYaw = visibleHeadYaw
		if (kotlin.math.abs(delta) <= HEAD_DEADBAND_DEGREES) return visibleHeadYaw
		val step = net.minecraft.util.Mth.clamp(delta * HEAD_FOLLOW, -HEAD_MAX_STEP_DEGREES, HEAD_MAX_STEP_DEGREES)
		visibleHeadYaw = net.minecraft.util.Mth.wrapDegrees(visibleHeadYaw + step)
		return visibleHeadYaw
	}

	private var renderSaved = false
	private var savedYRot = 0f
	private var savedYRotO = 0f
	private var savedYHeadRot = 0f
	private var savedYHeadRotO = 0f
	private var savedYBodyRot = 0f
	private var savedYBodyRotO = 0f

	/**
	 * Lambda/Neo-Scripts style: expose the silent rotation to the renderer only
	 * while LivingEntityRenderer extracts its render state, then restore the
	 * camera for Silent/Sync. Lock already has the real camera on the path.
	 */
	@JvmStatic
	fun beginRenderExtract(player: net.minecraft.client.player.LocalPlayer): Boolean {
		if (yawRequest == null) return false
		savedYRot = player.yRot
		savedYRotO = player.yRotO
		savedYHeadRot = player.yHeadRot
		savedYHeadRotO = player.yHeadRotO
		savedYBodyRot = player.yBodyRot
		savedYBodyRotO = player.yBodyRotO
		renderSaved = true

		val yaw = if (visibleHeadYaw.isNaN()) activeRotation.yawF else visibleHeadYaw
		val yawPrev = if (previousVisibleHeadYaw.isNaN()) yaw else previousVisibleHeadYaw
		val body = if (visibleBodyYaw.isNaN()) yaw else visibleBodyYaw
		// yRot is the actual camera; only the transient extract view is redirected.
		player.yHeadRot = yaw
		player.yHeadRotO = yawPrev
		player.yBodyRot = body
		player.yBodyRotO = if (previousVisibleBodyYaw.isNaN()) body else previousVisibleBodyYaw
		return true
	}

	@JvmStatic
	fun endRenderExtract(player: net.minecraft.client.player.LocalPlayer) {
		if (!renderSaved) return
		renderSaved = false
		player.yRot = savedYRot
		player.yRotO = savedYRotO
		player.yHeadRot = savedYHeadRot
		player.yHeadRotO = savedYHeadRotO
		player.yBodyRot = savedYBodyRot
		player.yBodyRotO = savedYBodyRotO
	}

	/** Drops any pending look so a stopped path stops steering the body. */
	@JvmStatic
	fun clear() {
		yawRequest = null
		visibleBodyYaw = Float.NaN
		previousVisibleBodyYaw = Float.NaN
		visibleHeadYaw = Float.NaN
		previousVisibleHeadYaw = Float.NaN
		hand.rest()
		// If the tick that carried the path never reached its tail, finish the
		// silent restore here. Lock intentionally leaves the real camera where
		// the path pointed it, because the player is already looking there.
		if (silentSaved) endSilentTick()
		frozenTick = false
		frozenTickYaw = null
		frozenTickPitch = null
		// Do not snap the body/head back to the camera: vanilla turns them
		// smoothly on the following ticks, which is what lambda looks like.
	}
	fun holdsLease(owner: Any): Boolean = leaseOwner === owner

	fun holdVanillaOverridesWhile(predicate: () -> Boolean) { vanillaOverridePredicate = predicate }
	fun vanillaOverridesHeld(): Boolean = vanillaOverridePredicate?.invoke() == true

	inline fun actingAs(owner: Any, block: RotationManager.() -> Unit) {
		block()
	}

	fun submit(request: IRotationRequest) {
		yawRequest = request
		hand.rest()
		updateActiveRotation()
	}

	private fun look(): MouseLook = MouseLook(
		MouseLook.factor(
			Lambda.mc.options.sensitivity().get(),
			Lambda.mc.options.cameraType.isFirstPerson() && Lambda.mc.player?.isUsingItem == true,
		),
		Lambda.mc.options.invertMouseX().get(),
		Lambda.mc.options.invertMouseY().get(),
	)

	@Suppress("UNNECESSARY_SAFE_CALL")
	private fun updateActiveRotation() {
		val player = net.minecraft.client.Minecraft.getInstance()?.player ?: return
		val request = yawRequest
		if (request == null) {
			activeRotation = Rotation(player.yRot, player.xRot)
			return
		}
		val current = activeRotation
		val target = Rotation(request.yaw ?: current.yaw, request.pitch ?: current.pitch)
		val next = if (request.exact) {
			hand.rest()
			target
		} else {
			val config = request.rotationConfig
			val limits = MouseHand.Limits(config.turnSpeed, config.turnAcceleration, config.turnNoise)
			val step = hand.step(current, target, look(), limits, tickCounter)
			hand.commit(step)
			look().turn(current, step.dx, step.dy)
		}
		activeRotation = Rotation(
			if (request.yaw != null) next.yaw else current.yaw,
			if (request.pitch != null) next.pitch else current.pitch,
		)

		if (!request.exact && look().reaches(activeRotation, target)) {
			yawRequest = null
			hand.rest()
		}
	}

	/**
	 * Called by the packet mixin right after vanilla sent the movement packet.
	 * Commits the rotation the server just received; the request ages here,
	 * matching lambda's onRotationSend.
	 */
	@JvmStatic
	fun onRotationSend() {
		prevServerRotation = serverRotation
		serverRotation = activeRotation
		hand.rest()
		unfreezeTick()
	}

	/**
	 * Converts path-relative input into the camera frame so vanilla movement
	 * follows [activeRotation] while the camera stays where the player left it.
	 */
	@JvmStatic
	fun redirectStrafeInputs(input: ClientInput) {
		val movementYaw = movementYaw ?: return
		val player = Lambda.mc.player ?: return
		val forward = input.moveVector.y
		val strafe = input.moveVector.x
		if (forward == 0f && strafe == 0f) return

		val cameraYaw = player.yRot
		val worldAngle = Math.toRadians(movementYaw.toDouble()) + atan2(-strafe.toDouble(), forward.toDouble())
		val relative = worldAngle - Math.toRadians(cameraYaw.toDouble())
		val length = kotlin.math.hypot(forward.toDouble(), strafe.toDouble())
		val newForward = (cos(relative) * length).toFloat()
		val newStrafe = (-sin(relative) * length).toFloat()
		input.moveVector = Vec2(newStrafe, newForward).normalized()
		input.keyPresses = Input(
			newForward > 0f,
			newForward < 0f,
			newStrafe > 0f,
			newStrafe < 0f,
			input.keyPresses.jump(),
			input.keyPresses.shift(),
			input.keyPresses.sprint(),
		)
	}

	init {
		listen<TickEvent.Pre> {
			tickCounter++
			unfreezeTick()
			if (yawRequest == null) {
				hand.rest()
				val player = Lambda.mc.player
				if (player != null) activeRotation = Rotation(player.yRot, player.xRot)
				return@listen
			}
			updateActiveRotation()
		}
	}
}