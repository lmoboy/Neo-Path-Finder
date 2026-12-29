package com.nekiplay.neopathfinder.pathing.coarse

import com.lambda.interaction.managers.rotating.Rotation
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints
import com.nekiplay.neopathfinder.pathing.actions.SimpleMoveOptions
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.FallLimits
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.physics.PlayerPhysicsProfile
import com.nekiplay.neopathfinder.pathing.search.MotionPlanResult
import com.nekiplay.neopathfinder.pathing.search.SearchConfig
import com.nekiplay.neopathfinder.pathing.search.SearchLoop
import com.nekiplay.neopathfinder.pathing.session.defaultStartupMoveOptions
import com.nekiplay.neopathfinder.pathing.world.snapshot.SimulationSnapshotBounds
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotBlockPhysics
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3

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
				val sprint = options.copy(jumpPenaltyTicks = 0.0, allowNeoJumps = false)
				CoarsePlanningState.prewarm(sprint)
				CoarsePlanningState.prewarm(sprint.copy(fallLimits = FallLimits.IMMUNE))
				// Exercise braking and prefix certification without sending input to the client.
				warmPlanner(sprint, warmApproach = true) { _, _ -> }
			}.onFailure { failure ->
				System.err.println("[NeoPathfinder] Move library prewarm failed: " + failure)
			}
		}, "NeoPathfinder-MovePrewarm")
		thread.isDaemon = true
		thread.start()
	}

	internal fun warmPlanner(
		options: SimpleMoveOptions,
		config: SearchConfig = SearchConfig(maxExpansions = 512),
		parallelism: Int = 1,
		warmApproach: Boolean = false,
		onPublish: ((MotionPlanResult.Success, Boolean) -> Unit)? = null,
	): MotionPlanResult? {
		val library = CoarsePlanningState.libraryFor(options)
		// Exercise snapshot reads, graph repair, rollout and certification away from the live world.
		val view = SnapshotSimulationEnvironment.synthetic(
			SimulationSnapshotBounds(-64, -64, -64, 64, 64, 96),
			buildMap {
				for (x in -12..12) for (z in -12..64) put(BlockPos(x, -1, z), SnapshotBlockPhysics.FULL_CUBE)
			},
		)
		val planner = CoarsePlanner(view, library, Stance(0, 0, 0), Stance(0, 0, 32))
		if (warmApproach) {
			// Exercise the long-route queue and its packed cell table before the first command.
			forwardRoute(view, library, Stance(-6, 0, 0), Stance(6, 0, 60), 0) { false }
			// Prime rising and off-axis launch sweeps away from the render thread.
			val stairs = SnapshotSimulationEnvironment.synthetic(view.bounds, buildMap {
				for (z in 0..40) for (x in -3..3) {
					if (z % 8 !in 4..5) put(BlockPos(x, z / 8 - 1, z), SnapshotBlockPhysics.FULL_CUBE)
				}
			})
			for (x in -2..2) {
				approachRoute(stairs, library, Stance(x, 0, 0), Stance(0, 5, 40), 0) { false }
			}
		}
		if (!planner.repair(maxExpansions = 4000).converged) return null
		// The first live search usually follows a revalidated route before
		// graph repair finishes. Exercise that path on the synthetic floor.
		val restored = if (warmApproach) {
			val nodes = List(33) { Stance(0, 0, it) }
			restoreGuidance(view, library, nodes, nodes.last(), 1L) { false }
		} else null
		val route = restored ?: planner.routePlan(snapshotRevision = 1L) ?: return null
		val field = if (restored != null) FieldEdges(view, library).field(route.goal, route.walkLabels(), 1L) else planner.valueField()
		val profile = PlayerPhysicsProfile(0.1, 0.3, 0.08, 0.42, 0.6, 0.0, false, 0.6, 1.8)
		val initial = MovementSimulationState.synthetic(profile, Vec3(0.5, 0.0, 0.5), Rotation.ZERO)
		return SearchLoop(
			route, library.catalog, field, initial, profile, view,
			MotionConstraints(), config, onPublish, parallelism = parallelism,
		).run()
	}
}
