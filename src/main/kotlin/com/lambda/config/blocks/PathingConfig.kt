package com.lambda.config.blocks

import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.core.ArrivalMode
import com.nekiplay.neopathfinder.pathing.world.snapshot.HazardRules

interface PathingConfig {
	val allowSprint: Boolean
	val saveFood: Boolean
	val allowClimbing: Boolean
	val allowSwimming: Boolean
	val allowDiving: Boolean
	val diveSeconds: Double
	val unlimitedAir: Boolean
	val maxJumpSpan: Int
	val allowNeoJumps: Boolean
	val allowSlimeBounces: Boolean
	val maxBounceDrop: Int
	val openDoors: Boolean
	val closeDoors: Boolean

	val avoidFire: Boolean
	val avoidCacti: Boolean
	val sneakOnMagma: Boolean
	val avoidLavaEdges: Boolean
	val avoidMobs: Boolean
	val ignoreFallDamage: Boolean
	val fallDamageLimit: Double

	val goalRadius: Double
	val touchArrival: Boolean
	val touchRestRadius: Double
	val waypointArrival: ArrivalMode

	val frontierTicksPerBlock: Double
	val horizonRunwayFrames: Int
	val horizonCommitFrames: Int
	val coarseExpansionBudget: Int
	val windowExpansionBudget: Int
	val bootstrapDelayMillis: Int
	val plannerThreads: Int
	val improverThreads: Int

	val useBaritoneCache: Boolean
	val searchDistance: Int

	val dumpFailedPlans: Boolean
	val dumpAllPlans: Boolean
	val liveImprover: Boolean

	val maxFrames: Int get() = MotionConstraints.DEFAULT_MAX_FRAMES

	val hazards: HazardRules
		get() = HazardRules(avoidFire, avoidCacti, sneakOnMagma, openDoors)
}

object DefaultPathingConfig : PathingConfig {
	override var allowSprint = true
	override var saveFood = true
	override var allowClimbing = true
	override var allowSwimming = true
	override var allowDiving = true
	override var diveSeconds = 10.0
	override var unlimitedAir = false
	override var maxJumpSpan = 5
	override var allowNeoJumps = true
	override var allowSlimeBounces = true
	override var maxBounceDrop = 8
	override var openDoors = false
	override var closeDoors = false

	override var avoidFire = true
	override var avoidCacti = true
	override var sneakOnMagma = true
	override var avoidLavaEdges = false
	override var avoidMobs = true
	override var ignoreFallDamage = false
	override var fallDamageLimit = 0.0

	override var goalRadius = 0.20
	override var touchArrival = true
	override var touchRestRadius = 1.6
	override var waypointArrival = ArrivalMode.WALK_THROUGH

	override var frontierTicksPerBlock = 10.0
	override var horizonRunwayFrames = 20
	override var horizonCommitFrames = 20
	override var coarseExpansionBudget = 1_000_000
	override var windowExpansionBudget = 120_000
	override var bootstrapDelayMillis = 0
	override var plannerThreads = 4
	override var improverThreads = 8

	override var useBaritoneCache = true
	override var searchDistance = 8

	override var dumpFailedPlans = false
	override var dumpAllPlans = false
	override var liveImprover = true
}
