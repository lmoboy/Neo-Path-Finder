package com.nekiplay.neopathfinder.pathing.session

import com.lambda.config.blocks.DefaultPathingConfig
import com.lambda.config.blocks.PathingConfig
import com.nekiplay.neopathfinder.pathing.physics.FallLimits
import com.lambda.interaction.managers.rotating.MouseHand
import com.lambda.interaction.managers.rotating.MouseLook
import com.nekiplay.neopathfinder.pathing.actions.CoarseMoveRates
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.actions.families.NeoMovement
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.physics.Vanilla
import com.nekiplay.neopathfinder.pathing.physics.fallLimits
import com.nekiplay.neopathfinder.pathing.search.SearchConfig
import com.nekiplay.neopathfinder.pathing.search.footprintStances
import com.nekiplay.neopathfinder.pathing.search.stanceOf
import com.nekiplay.neopathfinder.pathing.search.supportedStanceOf
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.lambda.util.FolderRegistry
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.phys.Vec3
import java.nio.file.Path
import kotlin.math.roundToInt

internal sealed interface PlanningPreparationResult {
	data class Ready(val preparation: PlanningPreparation) : PlanningPreparationResult
	data class Failed(val reason: String) : PlanningPreparationResult
}

internal data class PlanningPreparation(
	val finalGoal: Stance,
	val waypoints: List<Stance>,
	val bounds: SimulationSnapshotBounds,
	val moveOptions: SimpleMoveOptions,
	val seedConfig: MotionConstraints,
	val initial: MovementSimulationState,
	val profile: PlayerPhysicsProfile,
	val start: Stance,
	val searchConfig: SearchConfig,
	val coarseExpansionBudget: Int,
	val plannerThreads: Int,
	val improverThreads: Int,
	val dumpDirectory: Path?,
	val dumpAllPlans: Boolean,
	val liveImprover: Boolean,
	val useBaritoneCache: Boolean,
	val searchDistance: Int,
	val startedMillis: Long,
	val alternatives: List<Stance> = emptyList(),
	val routeOnly: Boolean = false,
)

internal fun resolveGoalStance(player: LocalPlayer, goal: Stance): Stance {
	val world = player.level()
	if (!world.hasChunk(goal.x shr 4, goal.z shr 4)) return goal
	val pos = BlockPos(goal.x, goal.y, goal.z)
	val state = world.getBlockState(pos)
	if (state.getOptionalValue(BlockStateProperties.DOUBLE_BLOCK_HALF).orElse(null) == DoubleBlockHalf.UPPER) return goal.offset(0, -1, 0)
	val shape = state.getCollisionShape(world, pos)
	if (shape.isEmpty) return goal
	val surface = shape.max(Direction.Axis.Y)
	return if (surface > 0.0 && surface <= CoarseMoveRates.FREE_STEP_RISE) {
		goal.offset(0, 1, 0)
	} else goal
}

internal fun defaultStartupMoveOptions(): SimpleMoveOptions {
	val config = DefaultPathingConfig
	val airReserve = (Vanilla.MAX_AIR - (config.diveSeconds * Vanilla.TICKS_PER_SECOND).roundToInt()).coerceIn(0, Vanilla.MAX_AIR - 1)
	val sprints = config.allowSprint && !config.saveFood
	return SimpleMoveOptions(
		maxWalkOffDepth = SimpleMoveOptions.FULL_WALK_OFF_DEPTH,
		maxDropSpan = SimpleMoveOptions.FULL_DROP_SPAN,
		allowClimbing = config.allowClimbing,
		allowSwimming = config.allowSwimming,
		allowDiving = config.allowDiving,
		maxJumpSpan = config.maxJumpSpan,
		maxJumpDrop = SimpleMoveOptions.FULL_JUMP_DROP,
		allowSlimeBounces = config.allowSlimeBounces,
		maxBounceDrop = config.maxBounceDrop,
		allowNeoJumps = config.allowNeoJumps && sprints,
		fallLimits = FallLimits(),
		hazards = config.hazards,
		avoidMobs = config.avoidMobs,
		airReserve = airReserve,
		jumpPenaltyTicks = if (config.saveFood) SAVE_FOOD_JUMP_TICKS else 0.0,
		frontierTicksPerBlock = config.frontierTicksPerBlock,
	)
}

private const val UNLIMITED_FALL_DAMAGE = 100_000

internal fun PlayerPhysicsProfile.planned(
	config: PathingConfig,
	turnLimitDegreesPerTick: Double = Double.POSITIVE_INFINITY,
): PlayerPhysicsProfile =
	copy(
		canDrown = canDrown && !config.unlimitedAir,
		look = MouseLook(MouseLook.factor(Minecraft.getInstance().options.sensitivity().get())),
		turnLimitDegreesPerTick = turnLimitDegreesPerTick,
	)

internal fun preparePlanning(
	player: LocalPlayer,
	request: PathingRequest,
	goal: Stance,
	waypoints: List<Stance>,
	initialOverride: MovementSimulationState? = null,
): PlanningPreparationResult {
	val started = System.currentTimeMillis()
	val config = request.pathingConfig
	val turnSpeed = request.rotationConfig.turnSpeed
	val hand = with(request.rotationConfig) { MouseHand.Limits(turnSpeed, turnAcceleration, turnNoise) }
		.takeUnless { it.noise == 0.0 && it.acceleration >= 2.0 * it.speed }

	@Suppress("NAME_SHADOWING")
	val goal = resolveGoalStance(player, goal)
	val resolvedWaypoints = waypoints.map { resolveGoalStance(player, it) }
	val acceptedFallDamage = if (config.ignoreFallDamage) UNLIMITED_FALL_DAMAGE else (config.fallDamageLimit * Vanilla.HEALTH_PER_HEART).toInt()
	val fallLimits = player.fallLimits(acceptedDamage = acceptedFallDamage)
	val airReserve = (Vanilla.MAX_AIR - (config.diveSeconds * Vanilla.TICKS_PER_SECOND).roundToInt()).coerceIn(0, Vanilla.MAX_AIR - 1)
	val profile = PlayerPhysicsProfile.capture(player).planned(config, turnSpeed)
	val sprints = config.allowSprint && !config.saveFood && profile.canSprint
	val moveOptions = SimpleMoveOptions(
		maxWalkOffDepth = SimpleMoveOptions.FULL_WALK_OFF_DEPTH,
		maxDropSpan = SimpleMoveOptions.FULL_DROP_SPAN,
		allowClimbing = config.allowClimbing,
		allowSwimming = config.allowSwimming,
		allowDiving = config.allowDiving,
		maxJumpSpan = config.maxJumpSpan,
		maxJumpDrop = SimpleMoveOptions.FULL_JUMP_DROP,
		allowSlimeBounces = config.allowSlimeBounces,
		maxBounceDrop = config.maxBounceDrop,
		allowNeoJumps = config.allowNeoJumps && sprints && turnSpeed >= NeoMovement.MIN_TURN_DEGREES_PER_FRAME &&
				(hand == null || hand.acceleration >= NeoMovement.MIN_TURN_DEGREES_PER_FRAME),
		fallLimits = fallLimits,
		hazards = config.hazards,
		avoidMobs = config.avoidMobs,
		airReserve = airReserve,
		jumpPenaltyTicks = if (config.saveFood) SAVE_FOOD_JUMP_TICKS else 0.0,
		frontierTicksPerBlock = config.frontierTicksPerBlock,
	)
	val seedConfig = MotionConstraints(
		maxFrames = config.maxFrames,
		maxYawDegreesPerFrame = turnSpeed,
		goalRadius = config.goalRadius,
		touchArrival = config.touchArrival,
		touchRestRadius = config.touchRestRadius,
		fallLimits = fallLimits,
		sprintModes = if (sprints) listOf(true, false) else listOf(false),
		jumpPenaltyTicks = if (config.saveFood) SAVE_FOOD_JUMP_TICKS else 0.0,
		avoidLavaEdges = config.avoidLavaEdges,
		airReserve = airReserve,
		look = profile.look,
		hand = hand,
		openDoors = config.hazards.openDoors,
		closeDoors = config.hazards.openDoors && config.closeDoors,
	)
	val initial = initialOverride ?: MovementSimulationState.from(player)
	val start = supportedStanceOf(initial) ?: footing(player, initial) ?: stanceOf(initial)

	if (!plannableEntry(initial.velocity)) {
		return PlanningPreparationResult.Failed(
			"entry velocity %.3f b/t is outside what the planner simulates".format(initial.velocity.horizontalDistance())
		)
	}

	if (!player.level().worldBorder.isWithinBounds(BlockPos(goal.x, goal.y, goal.z))) {
		return PlanningPreparationResult.Failed("destination is outside the world border")
	}

	val world = player.level()
	val bounds = SimulationSnapshotBounds(
		minX = Int.MIN_VALUE,
		minY = world.minY,
		minZ = Int.MIN_VALUE,
		maxX = Int.MAX_VALUE,
		maxY = world.minY + world.height - 1,
		maxZ = Int.MAX_VALUE,
	)
	if (goal.y !in bounds.simulableStanceY) {
		return PlanningPreparationResult.Failed("destination is outside the simulable build height")
	}

	val dumpDirectory = if (config.dumpFailedPlans || config.dumpAllPlans || java.lang.Boolean.getBoolean("lambda.pathing.dumpFailures")) {
		FolderRegistry.pathingDumps
	} else {
		null
	}
	return PlanningPreparationResult.Ready(
		PlanningPreparation(
			finalGoal = goal,
			waypoints = resolvedWaypoints,
			bounds = bounds,
			moveOptions = moveOptions,
			seedConfig = seedConfig,
			initial = initial,
			profile = profile,
			start = start,
			searchConfig = SearchConfig.horizon(
				runwayFrames = config.horizonRunwayFrames,
				commitFrames = config.horizonCommitFrames,
				windowExpansions = config.windowExpansionBudget,
				bootstrapDelayMillis = config.bootstrapDelayMillis.toLong(),
			),
			coarseExpansionBudget = config.coarseExpansionBudget,
			plannerThreads = config.plannerThreads,
			improverThreads = config.improverThreads,
			dumpDirectory = dumpDirectory,
			dumpAllPlans = config.dumpAllPlans,
			liveImprover = config.liveImprover,
			useBaritoneCache = config.useBaritoneCache,
			searchDistance = config.searchDistance,
			startedMillis = started,
		)
	)
}

private fun plannableEntry(velocity: Vec3): Boolean =
	velocity.horizontalDistance() <= MAX_ENTRY_HORIZONTAL_SPEED && velocity.y <= MAX_ENTRY_ASCENT_SPEED

private const val MAX_ENTRY_HORIZONTAL_SPEED = 0.6

private const val MAX_ENTRY_ASCENT_SPEED = 0.5

private const val SAVE_FOOD_JUMP_TICKS = 20.0

private fun footing(player: LocalPlayer, initial: MovementSimulationState): Stance? {
	if (!initial.onGround || standsOn(player, stanceOf(initial))) return null
	return footprintStances(initial).firstOrNull { standsOn(player, it) }
}

private fun standsOn(player: LocalPlayer, stance: Stance): Boolean {
	val below = BlockPos(stance.x, stance.y - 1, stance.z)
	val state = player.level().getBlockState(below)
	return !state.`is`(BlockTags.CLIMBABLE) && !state.getCollisionShape(player.level(), below).isEmpty
}
