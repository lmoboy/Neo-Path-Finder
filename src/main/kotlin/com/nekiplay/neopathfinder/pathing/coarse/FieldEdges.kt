package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.actions.CoarseEdge
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.streaming.WorldEventBatch

class FieldEdges(private val view: CoarseVoxelView, private val moves: SimpleMoveLibrary, goals: List<Stance> = emptyList()) {
	private val cache = CoarseEdgeCache(view.cursor(), moves, goals)

	private var activeLabels: FieldLabels? = null
	private val guides = HashMap<Stance, List<CoarseEdge>>()

	fun field(goal: Stance, labels: FieldLabels, revision: Long): CoarseValueField =
		CoarseValueField(view, moves, goal, labels::label, cache::edgesFrom, { revision }) { stance ->
			if (labels !== activeLabels || guides.size >= MAX_GUIDES) {
				guides.clear()
				activeLabels = labels
			}
			guides.getOrPut(stance) { cache.guideEdges(stance, labels) }
		}

	fun invalidate(batch: WorldEventBatch) {
		guides.clear()
		cache.invalidate(batch.changed, arrivalsOnly = false)
		cache.invalidate(batch.arrived, arrivalsOnly = true)
	}

	private companion object {
		const val MAX_GUIDES = 1024
	}
}
