package com.nekiplay.neopathfinder.pathing.physics

import net.minecraft.world.phys.AABB
import net.minecraft.core.Direction
import net.minecraft.world.phys.Vec3

internal object VanillaBlockCollisionResolver {
	fun adjust(
		movement: Vec3,
		boundingBox: AABB,
		onGround: Boolean,
		stepHeight: Double,
		collect: (AABB, BlockCollisions) -> Unit,
	): Vec3 {
		if (movement.lengthSqr() == 0.0) return movement

		val buffer = BUFFERS.get()
		fun collisionsIn(query: AABB): BlockCollisions = buffer.also { it.clear(); collect(query, it) }

		val normalShapes = collisionsIn(boundingBox.expandTowards(movement))
		if (normalShapes.isEmpty) return movement
		if (movement.y < 0 && normalShapes.floorOnly(boundingBox.minY) &&
			normalShapes.maxOffset(Direction.Axis.Y, boundingBox, movement.y) == 0.0) {
			fun horizontal(value: Double) = if (kotlin.math.abs(value) < Vanilla.COLLISION_EPSILON) 0.0 else value
			return Vec3(horizontal(movement.x), 0.0, horizontal(movement.z))
		}
		val normal = clip(movement, boundingBox, normalShapes)
		val xBlocked = movement.x != normal.x
		val yBlocked = movement.y != normal.y
		val zBlocked = movement.z != normal.z
		val landedDuringMove = yBlocked && movement.y < 0.0

		if (stepHeight <= 0.0 || (!landedDuringMove && !onGround) || (!xBlocked && !zBlocked)) {
			return normal
		}

		val stepBase = if (landedDuringMove) boundingBox.move(0.0, normal.y, 0.0) else boundingBox
		var stepQuery = stepBase.expandTowards(movement.x, stepHeight, movement.z)
		if (!landedDuringMove) {
			stepQuery = stepQuery.expandTowards(0.0, (-Vanilla.STEP_PROBE_DEPTH).toDouble(), 0.0)
		}

		val stepShapes = collisionsIn(stepQuery)
		val baseVerticalOffset = normal.y.toFloat()
		for (candidateHeight in stepShapes.stepHeights(stepBase.minY, stepHeight.toFloat(), baseVerticalOffset)) {
			val candidate = clip(
				movement = Vec3(movement.x, candidateHeight.toDouble(), movement.z),
				boundingBox = stepBase,
				collisions = stepShapes,
			)
			if (candidate.horizontalDistanceSqr() > normal.horizontalDistanceSqr()) {
				val landingAdjustment = boundingBox.minY - stepBase.minY
				return candidate.subtract(0.0, landingAdjustment, 0.0)
			}
		}

		return normal
	}

	private fun clip(
		movement: Vec3,
		boundingBox: AABB,
		collisions: BlockCollisions,
	): Vec3 {
		if (collisions.isEmpty) return movement

		var adjusted = Vec3.ZERO
		for (axis in Direction.axisStepOrder(movement)) {
			val component = movement.get(axis)
			if (component == 0.0) continue
			val offset = collisions.maxOffset(axis, boundingBox.move(adjusted), component)
			adjusted = adjusted.with(axis, offset)
		}
		return adjusted
	}

	private val BUFFERS: ThreadLocal<BlockCollisions> = ThreadLocal.withInitial(::BlockCollisions)
}
