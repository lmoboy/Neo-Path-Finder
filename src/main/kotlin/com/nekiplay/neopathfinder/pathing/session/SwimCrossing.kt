package com.nekiplay.neopathfinder.pathing.session

import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanner
import com.nekiplay.neopathfinder.pathing.coarse.CoarseRoutePlan
import com.nekiplay.neopathfinder.pathing.coarse.SimpleMoveLibrary
import com.nekiplay.neopathfinder.pathing.core.MovementId
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.search.MotionPlanResult
import com.nekiplay.neopathfinder.pathing.search.PublishedPath
import com.nekiplay.neopathfinder.pathing.search.SearchConfig
import com.nekiplay.neopathfinder.pathing.search.SearchLoop
import com.nekiplay.neopathfinder.pathing.world.snapshot.CellEdit
import com.nekiplay.neopathfinder.pathing.world.snapshot.SnapshotSimulationEnvironment

/** Aim for the bank beyond a short dive before publishing any part of the crossing. */
internal fun CoarseRoutePlan.swimExit(): Stance? {
	val entry = edges.indexOfFirst { it.movement == MovementId.DIVE }
	if (entry !in 0..6) return null
	val exit = (entry + 1..minOf(entry + 16, edges.lastIndex)).firstOrNull {
		edges[it].movement == MovementId.EXIT_WATER
	} ?: return null
	var end = exit + 1
	while (end < edges.size && end < exit + 4 && edges[end].movement == MovementId.WALK) end++
	return nodes[end]
}

internal fun swimCrossing(
	request: PlanningPreparation,
	view: SnapshotSimulationEnvironment,
	moves: SimpleMoveLibrary,
	exit: Stance,
	revision: Long,
	edits: List<CellEdit>,
	cancelled: () -> Boolean,
): PublishedPath? {
	if (!request.initial.onGround || request.initial.touchingWater || request.routeOnly || exit == request.finalGoal) return null
	val local = CoarsePlanner(view, moves, request.start, exit)
	if (!local.repair(minOf(3000, request.coarseExpansionBudget), cancelled).converged) return null
	local.expandSearchField(cancelled = cancelled)
	val route = local.routePlan(revision, cancelled) ?: return null
	if (route.edges.none { it.movement == MovementId.DIVE }) return null
	val result = SearchLoop(
		route, moves.catalog, local.valueField(), request.initial, request.profile, view,
		request.seedConfig.copy(touchArrival = false),
		SearchConfig(maxExpansions = minOf(4000, request.searchConfig.maxExpansions)),
		cancelled = cancelled, rootEdits = edits,
	).run() as? MotionPlanResult.Success ?: return null
	val end = result.plan.frames.lastOrNull()?.state ?: return null
	if (!end.onGround || end.touchingWater || result.plan.frames.none { it.state.eyeInWater }) return null
	return PublishedPath(
		route, result.plan, result.safeAnchorStance, result.safeAnchorFrame, result.attemptCount,
		System.currentTimeMillis() - request.startedMillis, request.finalGoal, partial = true, publicationSequence = 1,
	)
}
