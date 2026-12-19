package com.nekiplay.neopathfinder.pathing.rollout

import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationInput

/** Owned by one anchor in one search revision. Only the planner inserts between worker rounds. */
internal class FramePrefixes(val revision: Long) {
	class Node(val frame: SimulatedTrajectoryFrame? = null) {
		private var first: Node? = null
		private var branches: HashMap<MovementSimulationInput, Node>? = null

		operator fun get(input: MovementSimulationInput): Node? {
			val child = first ?: return null
			return if (child.frame?.input == input) child else branches?.get(input)
		}

		fun insert(next: SimulatedTrajectoryFrame): Node {
			get(next.input)?.let { return it }
			val node = Node(next)
			if (first == null) first = node
			else (branches ?: HashMap<MovementSimulationInput, Node>().also { branches = it })[next.input] = node
			return node
		}
	}

	val root = Node()
	private var samples = 0

	fun record(frames: List<SimulatedTrajectoryFrame>) {
		if (samples >= 32) return
		samples++
		var node = root
		for (frame in frames) {
			if (frame.input.use != null || frame.index >= 24) break
			node = node.insert(frame)
		}
	}
}
