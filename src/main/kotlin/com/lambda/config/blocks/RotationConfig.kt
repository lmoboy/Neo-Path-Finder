package com.lambda.config.blocks

import com.lambda.interaction.managers.rotating.RotationMode


interface RotationConfig {
	val rotationMode: RotationMode
	val turnSpeed: Double
	val turnAcceleration: Double
	val turnNoise: Double

	object Instant : RotationConfig {
		override val rotationMode = RotationMode.Sync
		override val turnSpeed = 180.0
		override val turnAcceleration = 360.0
		override val turnNoise = 0.0
	}

	/** Human-like turn rate: reaches a 90° corner in a few ticks and never snaps. */
	object Human : SmoothRotationConfig(turnSpeed = 40.0, turnAcceleration = 80.0, turnNoise = 2.5)

	/** Faster but still rate-limited: keeps more manoeuvres available at the cost of realism. */
	object Steady : SmoothRotationConfig(turnSpeed = 70.0, turnAcceleration = 140.0, turnNoise = 1.0)
}

/**
 * A rate-limited rotation profile. Units are degrees per tick and degrees per
 * tick squared, matching what [com.lambda.interaction.managers.rotating.MouseHand]
 * consumes: the planner and the executor both derive their cap from [turnSpeed],
 * so a plan can never contain a turn the executor is unable to reproduce exactly.
 */
open class SmoothRotationConfig(
	override val turnSpeed: Double,
	override val turnAcceleration: Double,
	override val turnNoise: Double,
	override val rotationMode: RotationMode = RotationMode.Sync,
) : RotationConfig {
	init {
		require(turnSpeed.isFinite() && turnSpeed > 0.0) { "turnSpeed must be finite and positive: $turnSpeed" }
		require(turnAcceleration.isFinite() && turnAcceleration > 0.0) {
			"turnAcceleration must be finite and positive: $turnAcceleration"
		}
		require(turnNoise.isFinite() && turnNoise >= 0.0) { "turnNoise must be finite and non-negative: $turnNoise" }
		require(rotationMode != RotationMode.Silent) {
			"RotationMode.Silent cannot steer movement; use Sync, Lock or Follow"
		}
	}
}
