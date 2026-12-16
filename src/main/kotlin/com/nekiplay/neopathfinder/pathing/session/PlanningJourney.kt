package com.nekiplay.neopathfinder.pathing.session

import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanner
import com.nekiplay.neopathfinder.pathing.coarse.CoarsePlanningState
import com.nekiplay.neopathfinder.pathing.coarse.SharedEdges
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.physics.MovementSimulationState
import com.nekiplay.neopathfinder.pathing.search.PublishedPath
import com.nekiplay.neopathfinder.pathing.world.snapshot.CellEdit
import com.nekiplay.neopathfinder.pathing.world.snapshot.HazardRules
import com.nekiplay.neopathfinder.pathing.world.store.BaritoneCache
import com.nekiplay.neopathfinder.pathing.world.store.TerrainRecorder
import com.nekiplay.neopathfinder.pathing.world.store.TerrainStores
import com.nekiplay.neopathfinder.pathing.world.streaming.MinecraftTerrainSource
import com.nekiplay.neopathfinder.pathing.world.streaming.PathingWorld
import net.minecraft.client.player.LocalPlayer
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import java.util.concurrent.ConcurrentHashMap

internal class PlanningJourney private constructor(
	private val origin: PlanningPreparation,
	val world: PathingWorld,
	val terrain: TerrainRecorder?,
	remembered: BaritoneCache?,
) {
	var goal: Stance = origin.finalGoal
		private set

	val hazards: HazardRules get() = origin.moveOptions.hazards

	private val coarseView = world.snapshot

	private val goals = origin.waypoints + origin.finalGoal

	private val starts = listOf(origin.start) + origin.waypoints

	private fun buildLegs(remembered: BaritoneCache?): List<CoarsePlanningState> {
		val memory = remembered?.let { coarseView.remembering(it.sectionsExcept(starts + goals), world::readable) }
		val shared = SharedEdges(goals)
		return goals.indices.map { index ->
			val alternatives = if (index == goals.lastIndex) origin.alternatives else emptyList()
			CoarsePlanningState(memory ?: coarseView, origin.moveOptions, starts[index], goals[index], memory = memory, alternatives = alternatives, shared = shared.takeIf { alternatives.isEmpty() })
		}
	}

	val coarse = CoarseService(
		world, goals, { buildLegs(remembered) }, starts, origin.coarseExpansionBudget,
		expandsField = !origin.routeOnly,
	).also { it.start() }

	private val toggleOriginals = ConcurrentHashMap<Long, Boolean>()

	private class CachedPlan(val preparation: PlanningPreparation, val path: PublishedPath, val revision: Long, val obstacles: LongArray)

	@Volatile
	private var cachedPlan: CachedPlan? = null

	fun rememberPlan(preparation: PlanningPreparation, path: PublishedPath) {
		if (preparation.waypoints.isNotEmpty()) return
		if (path.plan.frames.isEmpty()) return
		if (!sameStart(path.plan.initialState, preparation.initial)) return
		val existing = cachedPlan
		if (existing != null && existing.revision == world.revision && existing.obstacles.contentEquals(world.obstacleCells) && existing.path.plan.frames.size >= path.plan.frames.size) return
		cachedPlan = CachedPlan(preparation, path, world.revision, world.obstacleCells.copyOf())
	}

	fun cachedPlan(preparation: PlanningPreparation): PublishedPath? {
		val cached = cachedPlan ?: return null
		if (cached.revision != world.revision || !cached.obstacles.contentEquals(world.obstacleCells)) {
			cachedPlan = null
			return null
		}
		if (!compatiblePlan(cached.preparation, preparation)) return null
		return cached.path
	}

	fun forgetPlan() {
		cachedPlan = null
	}

	private fun compatiblePlan(old: PlanningPreparation, new: PlanningPreparation): Boolean =
		old.finalGoal == new.finalGoal &&
				old.waypoints == new.waypoints &&
				old.moveOptions == new.moveOptions &&
				old.searchDistance == new.searchDistance &&
				old.profile.isCompatibleWith(new.profile) &&
				old.seedConfig == new.seedConfig &&
				sameStart(old.initial, new.initial)

	private fun sameStart(a: MovementSimulationState, b: MovementSimulationState): Boolean =
		a.position == b.position &&
				a.velocity == b.velocity &&
				a.boundingBox == b.boundingBox &&
				a.onGround == b.onGround &&
				a.isSprinting == b.isSprinting &&
				a.isSneaking == b.isSneaking &&
				a.touchingWater == b.touchingWater &&
				a.swimming == b.swimming

	fun recordUse(pos: BlockPos, open: Boolean) {
		val toggle = world.snapshot.toggleAt(pos.x, pos.y, pos.z) ?: return
		toggleOriginals.putIfAbsent(pos.asLong(), !open)
		if (toggle.pairedY != 0) toggleOriginals.putIfAbsent(BlockPos.asLong(pos.x, pos.y + toggle.pairedY, pos.z), !open)
	}

	fun changedToggles(): List<CellEdit> = toggleOriginals.mapNotNull { (key, original) ->
		val x = BlockPos.getX(key)
		val y = BlockPos.getY(key)
		val z = BlockPos.getZ(key)
		world.snapshot.toggleAt(x, y, z)?.takeIf { it.open != original }?.let { CellEdit(x, y, z, it.physics(it.open)) }
	}

	fun retarget(goal: Stance): Boolean {
		if (origin.waypoints.isNotEmpty()) return false
		if (goal == this.goal) return true
		this.goal = goal
		forgetPlan()
		coarse.retarget(goals.lastIndex, goal)
		return true
	}

	fun cancel() {
		coarse.close()
		world.close()
	}

	fun compatibleWith(preparation: PlanningPreparation): Boolean =
		goal == preparation.finalGoal && origin.moveOptions == preparation.moveOptions && origin.searchDistance == preparation.searchDistance &&
				origin.profile.isCompatibleWith(preparation.profile) &&
				origin.waypoints.size >= preparation.waypoints.size &&
				origin.waypoints.takeLast(preparation.waypoints.size) == preparation.waypoints

	fun firstLegFor(preparation: PlanningPreparation): Int = goals.size - (preparation.waypoints.size + 1)

	fun planner(leg: Int): CoarsePlanner = coarse.planner(leg)

	companion object {
		private const val PREWARM_MARGIN_X = 16
		private const val PREWARM_MARGIN_Z = 4

		fun open(preparation: PlanningPreparation, player: LocalPlayer): PlanningJourney {
			val terrain = preparation.dumpDirectory?.let { TerrainRecorder(player.level(), TerrainStores.of(player.level())) }
			val source = MinecraftTerrainSource(
				player.level() as ClientLevel, player, preparation.moveOptions.avoidMobs,
				searchDistance = preparation.searchDistance,
			)
			source.prewarm(listOf(preparation.start) + preparation.waypoints + listOf(preparation.finalGoal), PREWARM_MARGIN_X, PREWARM_MARGIN_Z)
			val world = PathingWorld(preparation.bounds, source, preparation.moveOptions.hazards, terrain)
			val remembered = if (preparation.useBaritoneCache) BaritoneCache.of(player.level()) else null
			return PlanningJourney(preparation, world, terrain, remembered)
		}
	}
}
