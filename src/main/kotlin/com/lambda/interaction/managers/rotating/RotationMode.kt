package com.lambda.interaction.managers.rotating

/**
 * @property Silent Spoofs the server-side rotation; the camera never moves.
 * @property Sync Spoofs the server-side rotation and feeds it back into client movement.
 * @property Lock Moves the real camera with the path while keeping the silent body pass,
 * so vanilla movement and server prediction stay correct.
 */
enum class RotationMode(val displayName: String) {
	Silent("Silent"),
	Sync("Sync"),
	Lock("Lock"),
	/** Turn the camera along horizontal travel after movement physics has finished. */
	Follow("Follow"),
}

// Ignore stationary drift and teleport-sized changes. Keep yaw continuous across ±180°.
internal fun travelYaw(yaw: Float, dx: Double, dz: Double, turnSpeed: Double): Float {
	if (dx * dx + dz * dz !in 0.0001..16.0) return yaw
	val heading = Math.toDegrees(kotlin.math.atan2(-dx, dz))
	val delta = net.minecraft.util.Mth.wrapDegrees(heading - yaw)
	return yaw + delta.coerceIn(-turnSpeed, turnSpeed).toFloat()
}
