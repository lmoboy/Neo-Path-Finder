package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.FallLimits
import com.nekiplay.neopathfinder.pathing.session.defaultStartupMoveOptions
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.CollisionClass
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape

object MoveLibraryPrewarm {
	@JvmStatic
	fun startDefault() {
		val thread = Thread({
			runCatching {
				val options = defaultStartupMoveOptions()
				CoarsePlanningState.prewarm(options)
				if (options.fallLimits != FallLimits.IMMUNE) {
					CoarsePlanningState.prewarm(options.copy(fallLimits = FallLimits.IMMUNE))
				}
				warmCoarsePlanner(options)
			}.onFailure { failure ->
				System.err.println("[NeoPathfinder] Move library prewarm failed: " + failure)
			}
		}, "NeoPathfinder-MovePrewarm")
		thread.isDaemon = true
		thread.start()
	}

	private fun warmCoarsePlanner(options: SimpleMoveOptions) {
		val library = CoarsePlanningState.libraryFor(options)
		val view = WarmFlatView()
		val planner = CoarsePlanner(view, library, Stance(0, 0, 0), Stance(0, 0, 8))
		planner.repair(maxExpansions = 20_000)
		planner.routePlan(snapshotRevision = 1L)
	}

	internal class WarmFlatView : CoarseVoxelView {
		override fun voxel(x: Int, y: Int, z: Int): CoarseVoxel =
			if (y <= -1) CoarseVoxel.FULL_BLOCK else CoarseVoxel.AIR

		override fun collisionShape(x: Int, y: Int, z: Int): VoxelShape =
			if (y <= -1) Shapes.block() else Shapes.empty()

		override fun collisionClass(x: Int, y: Int, z: Int): CollisionClass =
			if (y <= -1) CollisionClass.FULL else CollisionClass.EMPTY

		override val mayBounce: Boolean get() = false
		override fun mayBounceWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean = false
		override val maySoftLand: Boolean get() = false
		override fun maySoftLandWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean = false
		override fun mayContainHoney(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean = false
		override fun isKnown(x: Int, y: Int, z: Int): Boolean = true
	}
}
