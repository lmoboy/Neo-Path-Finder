package com.nekiplay.neopathfinder.pathing.world.snapshot

import com.nekiplay.neopathfinder.pathing.core.CellBox
import com.nekiplay.neopathfinder.pathing.core.Stance
import com.nekiplay.neopathfinder.pathing.core.VoxelPos
import com.nekiplay.neopathfinder.pathing.physics.FallRule
import com.nekiplay.neopathfinder.pathing.physics.SimulationEnvironment
import com.nekiplay.neopathfinder.pathing.physics.SimulationSnapshotOutOfBoundsException
import com.nekiplay.neopathfinder.pathing.physics.SnapshotSectionUnavailableException
import com.nekiplay.neopathfinder.pathing.physics.UnsupportedBlockPhysicsException
import com.nekiplay.neopathfinder.pathing.physics.UnsupportedPhysics
import com.nekiplay.neopathfinder.pathing.physics.UnsupportedPhysicsKind
import com.nekiplay.neopathfinder.pathing.physics.Vanilla
import com.nekiplay.neopathfinder.pathing.physics.VanillaBlockCollisionResolver
import com.nekiplay.neopathfinder.pathing.physics.WaterPhysics
import com.nekiplay.neopathfinder.pathing.physics.collisionCandidateRange
import com.nekiplay.neopathfinder.pathing.physics.forEachCollisionCandidate
import com.nekiplay.neopathfinder.pathing.world.CellClass
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxel
import com.nekiplay.neopathfinder.pathing.world.CoarseVoxelView
import com.nekiplay.neopathfinder.pathing.world.CollisionClass
import com.nekiplay.neopathfinder.pathing.world.Medium
import com.nekiplay.neopathfinder.pathing.world.RememberedTerrain
import com.nekiplay.neopathfinder.pathing.world.SECTION_CELL_COUNT
import com.nekiplay.neopathfinder.pathing.world.TerrainJournal
import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.world.phys.shapes.BooleanOp
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import net.minecraft.world.phys.shapes.Shapes
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class SnapshotSimulationEnvironment internal constructor(
	val bounds: SimulationSnapshotBounds,
	private val storeRef: StoreRef,
	private val defaultBlock: SnapshotBlockPhysics?,
	private val onExactMiss: ((Long) -> Unit)? = null,
	private val onRead: ((BlockPos) -> Unit)? = null,
	private val entityRef: EntityCellsRef = EntityCellsRef(),
) : EditableEnvironment, CoarseVoxelView {
	internal constructor(
		bounds: SimulationSnapshotBounds,
		sections: Map<Long, ImmutableSnapshotSection>,
		defaultBlock: SnapshotBlockPhysics?,
	) : this(bounds, StoreRef(SectionStore.of(sections)), defaultBlock)

	internal class StoreRef(@Volatile var source: SectionSource)

	internal class EntityCellsRef(@Volatile var cells: LongOpenHashSet = LongOpenHashSet())

	internal fun entityCells(cells: LongArray) {
		entityRef.cells = LongOpenHashSet(cells)
	}

	override fun entityAt(x: Int, y: Int, z: Int): Boolean = entityRef.cells.contains(BlockPos.asLong(x, y, z))

	internal fun ignoringEntities(): SnapshotSimulationEnvironment =
		SnapshotSimulationEnvironment(bounds, storeRef, defaultBlock, onExactMiss, onRead)

	override fun readBlock(x: Int, y: Int, z: Int): SnapshotBlockPhysics? {
		onRead?.invoke(BlockPos(x, y, z))
		return installedBlock(x, y, z)
	}

	override fun edited(edits: Collection<CellEdit>): SnapshotSimulationEnvironment {
		if (edits.isEmpty()) return this
		val base = store
		val patches = Long2ObjectOpenHashMap<ImmutableSnapshotSection>()
		for (edit in edits) {
			val key = SectionPos.asLong(edit.x shr 4, edit.y shr 4, edit.z shr 4)
			val section = patches[key] ?: base[key] ?: continue
			patches[key] = section.with(edit.x, edit.y, edit.z, edit.physics)
		}
		return SnapshotSimulationEnvironment(bounds, StoreRef(EditedSections(base, patches)), defaultBlock, onExactMiss, onRead, entityRef)
	}

	private val store: SectionSource get() = storeRef.source

	internal fun section(key: Long): ImmutableSnapshotSection? = store[key]

	internal fun peekBlock(pos: BlockPos): SnapshotBlockPhysics? =
		if (pos in bounds) blockIn(pos.x, pos.y, pos.z) { store.peek(it) } else null

	internal fun installedBlock(x: Int, y: Int, z: Int): SnapshotBlockPhysics? = blockIn(x, y, z) { store[it] }

	internal fun install(key: Long, section: ImmutableSnapshotSection) = synchronized(storeRef) {
		storeRef.source = (storeRef.source as SectionStore).with(key, section)
	}

	internal fun install(sections: Long2ObjectMap<ImmutableSnapshotSection>) = synchronized(storeRef) {
		storeRef.source = (storeRef.source as SectionStore).with(sections)
	}

	internal fun removeSections(keys: LongArrayList) = synchronized(storeRef) {
		storeRef.source = (storeRef.source as SectionStore).without(keys)
	}

	internal val sectionCount: Int get() = store.size

	internal fun forEachInstalledBlock(action: (Long, SnapshotBlockPhysics) -> Unit) {
		store.forEachSection { key, section ->
			val sectionX = SectionPos.x(key)
			val sectionY = SectionPos.y(key)
			val sectionZ = SectionPos.z(key)
			for (localY in 0..15) for (localZ in 0..15) for (localX in 0..15) {
				val x = (sectionX shl 4) + localX
				val y = (sectionY shl 4) + localY
				val z = (sectionZ shl 4) + localZ
				if (bounds.contains(x, y, z)) action(BlockPos.asLong(x, y, z), section[x, y, z])
			}
		}
	}

	override val simulableStanceY: IntRange = bounds.simulableStanceY

	override val revision: Any get() = store.revision

	override val journal: TerrainJournal? get() = store.journal

	override val mayBounce: Boolean get() = store.mayBounce

	override fun mayBounceWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
		store.bouncyWithin(minX, minY, minZ, maxX, maxY, maxZ)

	override fun maySoftLandWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
		store.softWithin(minX, minY, minZ, maxX, maxY, maxZ)

	override val maySoftLand: Boolean get() = store.maySoftLand

	override fun cursor(): CoarseVoxelView = SectionCursor(this) { store[it] }

	internal fun remembering(remembered: (Long) -> ImmutableSnapshotSection?, loaded: (Int, Int) -> Boolean): RememberingView =
		RememberingView(remembered, loaded)

	override fun classifySection(sectionX: Int, sectionY: Int, sectionZ: Int, planes: Array<LongArray>) {
		if (!classifySectionIn(sectionX, sectionY, sectionZ, planes) { store[it] }) {
			super.classifySection(sectionX, sectionY, sectionZ, planes)
		}
	}

	private inline fun classifySectionIn(
		sectionX: Int,
		sectionY: Int,
		sectionZ: Int,
		planes: Array<LongArray>,
		sectionAt: (Long) -> ImmutableSnapshotSection?,
	): Boolean {
		val minX = sectionX shl 4
		val minY = sectionY shl 4
		val minZ = sectionZ shl 4
		if (!bounds.contains(minX, minY, minZ) || !bounds.contains(minX + 15, minY + 15, minZ + 15)) return false
		val section = sectionAt(SectionPos.asLong(sectionX, sectionY, sectionZ))
		if (section != null) section.classify(planes)
		else (defaultBlock?.cellClass ?: CellClass.SPECIAL).fill(planes)
		return true
	}

	override fun isKnown(x: Int, y: Int, z: Int): Boolean = isKnownIn(x, y, z, store::isKnown)

	override fun isUnknown(x: Int, y: Int, z: Int): Boolean = isUnknownIn(x, y, z, store::isKnown)

	override fun forEachKnownSection(action: (Long) -> Unit) = store.forEachKnownKey(action)

	override fun voxel(x: Int, y: Int, z: Int): CoarseVoxel = voxelIn(x, y, z) { store[it] }

	override fun collisionShape(x: Int, y: Int, z: Int): VoxelShape = collisionShapeIn(x, y, z) { store[it] }

	override fun collisionBoxes(x: Int, y: Int, z: Int): DoubleArray = collisionBoxesIn(x, y, z) { store[it] }

	override fun collisionClass(x: Int, y: Int, z: Int): CollisionClass = collisionClassIn(x, y, z) { store[it] }

	override fun slipperiness(pos: BlockPos): Double = blockAt(pos).slipperiness

	override fun velocityMultiplier(pos: BlockPos): Double = blockAt(pos).velocityMultiplier

	override fun jumpVelocityMultiplier(pos: BlockPos): Double = blockAt(pos).jumpVelocityMultiplier

	override fun bounceFactor(pos: BlockPos): Double = blockAt(pos).bounceFactor

	override fun dampensSteppingSpeed(pos: BlockPos): Boolean = blockAt(pos).dampensSteppingSpeed

	override fun honey(pos: BlockPos): Boolean = blockAt(pos).honey

	override fun mayContainHoney(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
		store.honeyWithin(minX, minY, minZ, maxX, maxY, maxZ)

	override fun hotFloor(pos: BlockPos): Boolean = blockAt(pos).hotFloor

	override fun fallRule(pos: BlockPos): FallRule = blockAt(pos).fallRule

	override fun fallRule(x: Int, y: Int, z: Int): FallRule = fallRuleIn(x, y, z) { store[it] }

	override fun bubbles(x: Int, y: Int, z: Int): Boolean = bubblesIn(x, y, z) { store[it] }

	override fun honey(x: Int, y: Int, z: Int): Boolean = honeyIn(x, y, z) { store[it] }

	override fun toggleAt(x: Int, y: Int, z: Int): DoorToggle? = toggleIn(x, y, z) { store[it] }

	override fun mayToggleWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
		togglesIn(minX, minY, minZ, maxX, maxY, maxZ) { store[it] }

	override fun mayContainHotFloor(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
		store.hotWithin(minX, minY, minZ, maxX, maxY, maxZ)

	override fun isFenceLike(pos: BlockPos): Boolean = blockAt(pos).fenceLike

	override fun water(pos: BlockPos): WaterPhysics? = blockAt(pos).water

	override fun mayContainWater(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
		store.waterWithin(minX, minY, minZ, maxX, maxY, maxZ)

	override fun mayContainBubbles(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
		store.bubblesWithin(minX, minY, minZ, maxX, maxY, maxZ)

	override fun containsFluid(box: AABB): Boolean {
		val cell = BlockPos.MutableBlockPos()
		for (x in Mth.floor(box.minX) until Mth.ceil(box.maxX)) {
			for (y in Mth.floor(box.minY) until Mth.ceil(box.maxY)) {
				for (z in Mth.floor(box.minZ) until Mth.ceil(box.maxZ)) {
					val block = blockAt(cell.set(x, y, z))
					if (block.water != null || block.unsupportedPhysics?.kind == UnsupportedPhysicsKind.FLUID) return true
				}
			}
		}
		return false
	}

	override fun lavaWithin(box: AABB): Boolean {
		val cell = BlockPos.MutableBlockPos()
		for (x in Mth.floor(box.minX) until Mth.ceil(box.maxX)) {
			for (y in Mth.floor(box.minY) until Mth.ceil(box.maxY)) {
				for (z in Mth.floor(box.minZ) until Mth.ceil(box.maxZ)) {
					if (!bounds.contains(x, y, z)) continue
					val section = store[SectionPos.asLong(x shr 4, y shr 4, z shr 4)] ?: continue
					onRead?.invoke(cell.set(x, y, z))
					if (!section.unsupported) continue
					val unsupported = section[x, y, z].unsupportedPhysics ?: continue
					if (unsupported.kind == UnsupportedPhysicsKind.FLUID && unsupported.blockId == LAVA_ID) return true
				}
			}
		}
		return false
	}

	override fun isClimbable(pos: BlockPos): Boolean {
		onRead?.invoke(pos)
		return blockIn(pos.x, pos.y, pos.z) { store[it] }?.coarseVoxel?.medium == Medium.CLIMBABLE
	}

	override fun adjustMovementForCollisions(
		movement: Vec3,
		boundingBox: AABB,
		onGround: Boolean,
		stepHeight: Double,
	): Vec3 = VanillaBlockCollisionResolver.adjust(movement, boundingBox, onGround, stepHeight) { query, collisions ->
		forEachCollisionShape(query) { pos, shape -> collisions.add(pos.x, pos.y, pos.z, shape) }
	}.also { moved -> rejectUnsupportedContact(boundingBox, moved) }

	override fun findSupportingBlockPos(box: AABB, entityPos: Vec3): BlockPos? {
		var best: BlockPos? = null
		var bestDistance = Double.MAX_VALUE
		forEachNearBlock(box, maxMargins = 3) { pos, _, block ->
			if (!block.collides || !block.intersectsCollisionBox(box, pos.x, pos.y, pos.z)) return@forEachNearBlock
			val candidate = pos.immutable()
			val distance = candidate.distToCenterSqr(entityPos)
			if (distance < bestDistance || (distance == bestDistance && (best == null || best < candidate))) {
				best = candidate
				bestDistance = distance
			}
		}
		return best
	}

	override fun isSpaceEmpty(box: AABB): Boolean {
		var query: VoxelShape? = null
		var empty = true
		// Still visit every dependency, including unavailable sections.
		forEachCollisionShape(box) { pos, shape ->
			if (empty) {
				val target = query ?: Shapes.create(box).also { query = it }
				val moved = shape.move(pos.x.toDouble(), pos.y.toDouble(), pos.z.toDouble())
				empty = !Shapes.joinIsNotEmpty(moved, target, BooleanOp.AND)
			}
		}
		return empty
	}

	fun trackingView(): TrackedSnapshotSimulationEnvironment = TrackedSnapshotSimulationEnvironment(this)

	private fun observedBy(onRead: (BlockPos) -> Unit) =
		SnapshotSimulationEnvironment(bounds, storeRef, defaultBlock, onExactMiss, onRead, entityRef)

	private inline fun forEachCollisionShape(query: AABB, action: (BlockPos, VoxelShape) -> Unit) =
		forEachNearBlock(query, maxMargins = 1) { pos, margins, block ->
			if (!block.collides || margins == 1 && !block.exceedsCube) return@forEachNearBlock
			if (block.intersectsCollisionBox(query, pos.x, pos.y, pos.z)) action(pos, block.collisionShape)
		}

	private fun containedShapes(
		sections: PinnedSections, maxMargins: Int,
		x0: Int, y0: Int, z0: Int, x1: Int, y1: Int, z1: Int,
	): Boolean {
		if (onRead != null || !bounds.contains(x0, y0, z0) || !bounds.contains(x1, y1, z1)) return false
		for (sy in (y0 shr 4)..(y1 shr 4)) for (sz in (z0 shr 4)..(z1 shr 4)) for (sx in (x0 shr 4)..(x1 shr 4)) {
			val x = sx shl 4
			val y = sy shl 4
			val z = sz shl 4
			val left = maxOf(x, x0)
			val bottom = maxOf(y, y0)
			val front = maxOf(z, z0)
			val right = minOf(x + 15, x1)
			val top = minOf(y + 15, y1)
			val back = minOf(z + 15, z1)
			// Shape queries omit diagonal margins. Never load a skipped section.
			if (maxMargins == 1) {
				var margins = if (left == right) 1 else 0
				if (bottom == top) margins++
				if (front == back) margins++
				if (margins > 1) continue
			}
			val section = sections.at(SectionPos.asLong(sx, sy, sz)) ?: return false
			if (section.mayOverhang(left, bottom, front, right, top, back)) return false
		}
		return true
	}

	private inline fun forEachNearBlock(query: AABB, maxMargins: Int, action: (BlockPos, Int, SnapshotBlockPhysics) -> Unit) {
		val sections = PinnedSections(store)
		val minX = Mth.floor(query.minX - Vanilla.COLLISION_EPSILON)
		val maxX = Mth.floor(query.maxX + Vanilla.COLLISION_EPSILON)
		val minY = Mth.floor(query.minY - Vanilla.COLLISION_EPSILON)
		val maxY = Mth.floor(query.maxY + Vanilla.COLLISION_EPSILON)
		val minZ = Mth.floor(query.minZ - Vanilla.COLLISION_EPSILON)
		val maxZ = Mth.floor(query.maxZ + Vanilla.COLLISION_EPSILON)
		val pos = BlockPos.MutableBlockPos()
		if (containedShapes(sections, maxMargins, minX - 1, minY - 1, minZ - 1, maxX + 1, maxY + 1, maxZ + 1)) {
			for (y in minY..maxY) for (z in minZ..maxZ) for (x in minX..maxX) {
				pos.set(x, y, z)
				action(pos, 0, exactBlock(pos, sections::at))
			}
			return
		}
		for (y in minY - 1..maxY + 1) {
			// A collision halo below the build floor cannot contribute a shape.
			if (y < minY && y < bounds.minY) continue
			val marginY = if (y < minY || y > maxY) 1 else 0
			for (z in minZ - 1..maxZ + 1) {
				val marginYZ = marginY + if (z < minZ || z > maxZ) 1 else 0
				if (marginYZ > maxMargins) continue
				for (x in minX - 1..maxX + 1) {
					val margins = marginYZ + if (x < minX || x > maxX) 1 else 0
					if (margins > maxMargins) continue
					pos.set(x, y, z)
					if (margins > 0 && onRead == null && pos in bounds &&
						sections.at(SectionPos.asLong(x shr 4, y shr 4, z shr 4))?.exceeding == false
					) continue
					onRead?.invoke(pos)
					action(pos, margins, exactBlock(pos, sections::at))
				}
			}
		}
	}

	private fun blockAt(pos: BlockPos): SnapshotBlockPhysics {
		onRead?.invoke(pos)
		return exactBlock(pos) { store[it] }
	}

	private fun rejectUnsupportedContact(start: AABB, moved: Vec3) {
		val box = start.expandTowards(moved)
		val pinned = store
		val entities = entityRef.cells
		if (onRead == null && clearOfUnsupported(box, pinned) && (entities.isEmpty() || clearOfEntities(box, entities))) return
		val sections = PinnedSections(pinned)
		val end = start.move(moved)
		forEachCollisionCandidate(box) { pos ->
			if (!box.intersectsUnitBlock(pos.x, pos.y, pos.z)) return@forEachCollisionCandidate
			onRead?.invoke(pos)
			val unsupported = exactBlock(pos, sections::at).unsupportedPhysics
				?: ENTITY.takeIf { entities.contains(BlockPos.asLong(pos.x, pos.y, pos.z)) }
				?: return@forEachCollisionCandidate
			if (unsupported.kind == UnsupportedPhysicsKind.POWDER_SNOW && start.intersectsUnitBlock(pos.x, pos.y, pos.z) && !standsIn(start, pos) && !standsIn(end, pos)) {
				return@forEachCollisionCandidate
			}
			throw UnsupportedBlockPhysicsException(pos.immutable(), unsupported)
		}
		rejectRestingOnPowderSnow(end, sections)
	}

	private fun rejectRestingOnPowderSnow(end: AABB, sections: PinnedSections) {
		val y = Math.round(end.minY).toInt()
		if (kotlin.math.abs(end.minY - y) > Vanilla.COLLISION_EPSILON) return
		val cell = BlockPos.MutableBlockPos()
		var powder: BlockPos? = null
		var physics: UnsupportedPhysics? = null
		for (x in Mth.floor(end.minX) until Mth.ceil(end.maxX)) for (z in Mth.floor(end.minZ) until Mth.ceil(end.maxZ)) {
			cell.set(x, y - 1, z)
			onRead?.invoke(cell)
			val below = exactBlock(cell, sections::at)
			val unsupported = below.unsupportedPhysics
			if (unsupported?.kind == UnsupportedPhysicsKind.POWDER_SNOW) {
				powder = cell.immutable()
				physics = unsupported
			} else if (!below.collisionShape.isEmpty) {
				return
			}
		}
		if (powder != null && physics != null) throw UnsupportedBlockPhysicsException(powder, physics)
	}

	private fun standsIn(box: AABB, pos: BlockPos): Boolean =
		Mth.floor((box.minX + box.maxX) * 0.5) == pos.x && Mth.floor(box.minY) == pos.y && Mth.floor((box.minZ + box.maxZ) * 0.5) == pos.z

	private fun clearOfEntities(box: AABB, entities: LongOpenHashSet): Boolean {
		for (x in Mth.floor(box.minX)..Mth.floor(box.maxX)) {
			for (y in Mth.floor(box.minY)..Mth.floor(box.maxY)) {
				for (z in Mth.floor(box.minZ)..Mth.floor(box.maxZ)) {
					if (entities.contains(BlockPos.asLong(x, y, z)) && box.intersectsUnitBlock(x, y, z)) return false
				}
			}
		}
		return true
	}

	private fun clearOfUnsupported(box: AABB, pinned: SectionSource): Boolean = collisionCandidateRange(box) { minX, minY, minZ, maxX, maxY, maxZ ->
		if (!bounds.contains(minX, minY, minZ) || !bounds.contains(maxX, maxY, maxZ)) return false
		for (sectionX in (minX shr 4)..(maxX shr 4)) for (sectionY in (minY shr 4)..(maxY shr 4)) for (sectionZ in (minZ shr 4)..(maxZ shr 4)) {
			val section = pinned[SectionPos.asLong(sectionX, sectionY, sectionZ)] ?: return false
			if (section.unsupported) return false
		}
		true
	}

	private inline fun exactBlock(pos: BlockPos, sectionAt: (Long) -> ImmutableSnapshotSection?): SnapshotBlockPhysics {
		if (pos !in bounds) throw SimulationSnapshotOutOfBoundsException(pos.immutable())
		val key = SectionPos.asLong(pos.x shr 4, pos.y shr 4, pos.z shr 4)
		return sectionAt(key)?.get(pos.x, pos.y, pos.z) ?: defaultBlock ?: missingExact(pos, key)
	}

	private fun missingExact(pos: BlockPos, key: Long): Nothing {
		onExactMiss?.invoke(key)
		throw SnapshotSectionUnavailableException(pos.x shr 4, pos.y shr 4, pos.z shr 4)
	}

	private inline fun blockIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): SnapshotBlockPhysics? =
		sectionAt(SectionPos.asLong(x shr 4, y shr 4, z shr 4))?.get(x, y, z) ?: defaultBlock

	private inline fun isKnownIn(x: Int, y: Int, z: Int, known: (Long) -> Boolean): Boolean =
		bounds.contains(x, y, z) && (defaultBlock != null || known(SectionPos.asLong(x shr 4, y shr 4, z shr 4)))

	private inline fun isUnknownIn(x: Int, y: Int, z: Int, known: (Long) -> Boolean): Boolean =
		bounds.contains(x, y, z) && defaultBlock == null && !known(SectionPos.asLong(x shr 4, y shr 4, z shr 4))

	private inline fun voxelIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): CoarseVoxel {
		if (!bounds.contains(x, y, z)) return CoarseVoxel.UNKNOWN
		val block = blockIn(x, y, z, sectionAt) ?: return CoarseVoxel.UNKNOWN
		return if (block.unsupportedPhysics == null) block.coarseVoxel else CoarseVoxel.HAZARD
	}

	private inline fun collisionShapeIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): VoxelShape {
		if (!bounds.contains(x, y, z)) return Shapes.block()
		return blockIn(x, y, z, sectionAt)?.coarseShape ?: Shapes.empty()
	}

	private inline fun collisionBoxesIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): DoubleArray {
		if (!bounds.contains(x, y, z)) return SnapshotBlockPhysics.FULL_CUBE.coarseBoxes
		return blockIn(x, y, z, sectionAt)?.coarseBoxes ?: SnapshotBlockPhysics.AIR.coarseBoxes
	}

	private inline fun fallRuleIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): FallRule {
		if (!bounds.contains(x, y, z)) return FallRule.NORMAL
		return blockIn(x, y, z, sectionAt)?.fallRule ?: FallRule.NORMAL
	}

	private inline fun bubblesIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): Boolean =
		bounds.contains(x, y, z) && blockIn(x, y, z, sectionAt)?.water?.bubbles != null

	private inline fun honeyIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): Boolean =
		bounds.contains(x, y, z) && blockIn(x, y, z, sectionAt)?.honey == true

	private inline fun toggleIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): DoorToggle? =
		if (bounds.contains(x, y, z)) blockIn(x, y, z, sectionAt)?.toggle else null

	private inline fun togglesIn(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): Boolean {
		if (!store.mayToggle) return false
		for (sectionX in (minX shr 4)..(maxX shr 4)) for (sectionY in (minY shr 4)..(maxY shr 4)) for (sectionZ in (minZ shr 4)..(maxZ shr 4)) {
			if (sectionAt(SectionPos.asLong(sectionX, sectionY, sectionZ))?.toggling == true) return true
		}
		return false
	}

	private inline fun collisionClassIn(x: Int, y: Int, z: Int, sectionAt: (Long) -> ImmutableSnapshotSection?): CollisionClass {
		if (!bounds.contains(x, y, z)) return CollisionClass.FULL
		return blockIn(x, y, z, sectionAt)?.collisionClass ?: CollisionClass.EMPTY
	}

	private fun AABB.intersectsUnitBlock(x: Int, y: Int, z: Int): Boolean =
		maxX > x && minX < x + 1.0 &&
				maxY > y && minY < y + 1.0 &&
				maxZ > z && minZ < z + 1.0


	private class PinnedSections(private val store: SectionSource) {
		private var resolved = false
		private var key = 0L
		private var section: ImmutableSnapshotSection? = null

		fun at(key: Long): ImmutableSnapshotSection? {
			if (!resolved || key != this.key) {
				this.key = key
				section = store[key]
				resolved = true
			}
			return section
		}
	}

	internal inner class RememberingView(
		private val remembered: (Long) -> ImmutableSnapshotSection?,
		private val loaded: (Int, Int) -> Boolean,
	) : CoarseVoxelView, RememberedTerrain {
		@Volatile
		private var forgotten = false

		private val recalled = ConcurrentHashMap.newKeySet<Long>()

		@Volatile
		private var epoch = Any()

		@Volatile
		private var epochRevision: Pair<Any, Any>? = null

		override val simulableStanceY: IntRange get() = this@SnapshotSimulationEnvironment.simulableStanceY

		override val revision: Any
			get() {
				val current = store.revision
				val stamp = epoch
				epochRevision?.takeIf { it.first === current && it.second === stamp }?.let { return it }
				return (current to stamp).also { epochRevision = it }
			}

		override val journal: TerrainJournal? get() = store.journal

		override fun differences(arrived: CellBox): List<CellBox> {
			if (forgotten || recalled.isEmpty()) return emptyList()
			val changes = ArrayList<CellBox>()
			for (sx in (arrived.xs.first shr 4)..(arrived.xs.last shr 4)) for (sz in (arrived.zs.first shr 4)..(arrived.zs.last shr 4)) {
				for (sy in (maxOf(arrived.ys.first, bounds.minY) shr 4)..(minOf(arrived.ys.last, bounds.maxY) shr 4)) {
					val key = SectionPos.asLong(sx, sy, sz)
					if (key !in recalled) continue
					val memory = remembered(key) ?: continue
					val real = store[key] ?: continue
					var low = SECTION_CELL_COUNT
					var minX = 15
					var minZ = 15
					var maxX = 0
					var maxZ = 0
					var high = -1
					memory.forEachDifference(real) { index ->
						if (low == SECTION_CELL_COUNT) low = index
						high = index
						minX = minOf(minX, index and 15)
						maxX = maxOf(maxX, index and 15)
						minZ = minOf(minZ, (index ushr 4) and 15)
						maxZ = maxOf(maxZ, (index ushr 4) and 15)
					}
					if (high < 0) continue
					changes += CellBox(
						(sx shl 4) + minX..(sx shl 4) + maxX,
						(sy shl 4) + (low ushr 8)..(sy shl 4) + (high ushr 8),
						(sz shl 4) + minZ..(sz shl 4) + maxZ,
					)
				}
			}
			return changes
		}

		override fun recall(around: Stance): List<CellBox> {
			if (forgotten) return emptyList()
			val boxes = ArrayList<CellBox>()
			for (sx in (around.x shr 4) - RECALL_CHUNKS..(around.x shr 4) + RECALL_CHUNKS) {
				for (sz in (around.z shr 4) - RECALL_CHUNKS..(around.z shr 4) + RECALL_CHUNKS) {
					if (loaded(sx, sz)) continue
					for (sy in (around.y shr 4) - 1..(around.y shr 4) + 1) {
						val key = SectionPos.asLong(sx, sy, sz)
						if (store.isKnown(key) || key in recalled || remembered(key) == null || !recalled.add(key)) continue
						boxes += CellBox((sx shl 4)..(sx shl 4) + 15, (sy shl 4)..(sy shl 4) + 15, (sz shl 4)..(sz shl 4) + 15)
					}
				}
			}
			val journal = store.journal
			if (journal == null) {
				if (boxes.isNotEmpty()) epoch = Any()
			} else for (box in boxes) journal.record(box)
			return boxes
		}

		override fun forget(): Boolean {
			if (forgotten || recalled.all(store::isKnown)) return false
			forgotten = true
			val journal = store.journal
			if (journal == null) epoch = Any() else for (key in recalled) {
				if (store.isKnown(key)) continue
				val x = SectionPos.x(key) shl 4
				val y = SectionPos.y(key) shl 4
				val z = SectionPos.z(key) shl 4
				journal.record(x, y, z, x + 15, y + 15, z + 15)
			}
			return true
		}

		override fun forEachKnownSection(action: (Long) -> Unit) {
			store.forEachKnownKey(action)
			if (!forgotten) recalled.forEach { key -> if (!store.isKnown(key)) action(key) }
		}

		override val mayBounce: Boolean get() = store.mayBounce

		override fun mayBounceWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			store.bouncyWithin(minX, minY, minZ, maxX, maxY, maxZ)

		override fun maySoftLandWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			store.softWithin(minX, minY, minZ, maxX, maxY, maxZ)

		override val maySoftLand: Boolean get() = store.maySoftLand

		override fun cursor(): CoarseVoxelView = SectionCursor(this, ::at)

		override fun voxel(x: Int, y: Int, z: Int): CoarseVoxel = voxelIn(x, y, z, ::at)

		override fun collisionShape(x: Int, y: Int, z: Int): VoxelShape = collisionShapeIn(x, y, z, ::at)

		override fun collisionBoxes(x: Int, y: Int, z: Int): DoubleArray = collisionBoxesIn(x, y, z, ::at)

		override fun collisionClass(x: Int, y: Int, z: Int): CollisionClass = collisionClassIn(x, y, z, ::at)

		override fun fallRule(x: Int, y: Int, z: Int): FallRule = fallRuleIn(x, y, z, ::at)

		override fun bubbles(x: Int, y: Int, z: Int): Boolean = bubblesIn(x, y, z, ::at)

		override fun honey(x: Int, y: Int, z: Int): Boolean = honeyIn(x, y, z, ::at)

		override fun toggleAt(x: Int, y: Int, z: Int): DoorToggle? = toggleIn(x, y, z, ::at)

		override fun mayToggleWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			togglesIn(minX, minY, minZ, maxX, maxY, maxZ, ::at)

		override fun mayContainHoney(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			store.honeyWithin(minX, minY, minZ, maxX, maxY, maxZ)

		override fun isKnown(x: Int, y: Int, z: Int): Boolean = isKnownIn(x, y, z, ::known)

		override fun isUnknown(x: Int, y: Int, z: Int): Boolean = isUnknownIn(x, y, z, ::known)

		override fun classifySection(sectionX: Int, sectionY: Int, sectionZ: Int, planes: Array<LongArray>) {
			if (!classifySectionIn(sectionX, sectionY, sectionZ, planes, ::at)) {
				super.classifySection(sectionX, sectionY, sectionZ, planes)
			}
		}

		private fun known(key: Long): Boolean = store.isKnown(key) || !forgotten && key in recalled

		private fun at(key: Long): ImmutableSnapshotSection? = store[key] ?: if (forgotten || key !in recalled) null else remembered(key)
	}

	private inner class SectionCursor(
		private val owner: CoarseVoxelView,
		private val sectionAt: (Long) -> ImmutableSnapshotSection?,
	) : CoarseVoxelView {
		private var cached: Any? = null
		private var cachedVersion = 0L
		private var filled = 0L
		private val keys = LongArray(CURSOR_SLOTS)
		private val sections = arrayOfNulls<ImmutableSnapshotSection>(CURSOR_SLOTS)

		override val simulableStanceY: IntRange get() = this@SnapshotSimulationEnvironment.simulableStanceY

		override val revision: Any? get() = owner.revision

		override val journal: TerrainJournal? = owner.journal

		override val terrain: Any get() = owner.terrain

		override val mayBounce: Boolean get() = store.mayBounce

		override fun mayBounceWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			store.bouncyWithin(minX, minY, minZ, maxX, maxY, maxZ)

		override fun maySoftLandWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			store.softWithin(minX, minY, minZ, maxX, maxY, maxZ)

		override val maySoftLand: Boolean get() = store.maySoftLand

		override fun voxel(x: Int, y: Int, z: Int): CoarseVoxel = voxelIn(x, y, z, ::at)

		override fun collisionShape(x: Int, y: Int, z: Int): VoxelShape = collisionShapeIn(x, y, z, ::at)

		override fun collisionBoxes(x: Int, y: Int, z: Int): DoubleArray = collisionBoxesIn(x, y, z, ::at)

		override fun collisionClass(x: Int, y: Int, z: Int): CollisionClass = collisionClassIn(x, y, z, ::at)

		override fun fallRule(x: Int, y: Int, z: Int): FallRule = fallRuleIn(x, y, z, ::at)

		override fun bubbles(x: Int, y: Int, z: Int): Boolean = bubblesIn(x, y, z, ::at)

		override fun honey(x: Int, y: Int, z: Int): Boolean = honeyIn(x, y, z, ::at)

		override fun toggleAt(x: Int, y: Int, z: Int): DoorToggle? = toggleIn(x, y, z, ::at)

		override fun mayToggleWithin(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			togglesIn(minX, minY, minZ, maxX, maxY, maxZ, ::at)

		override fun mayContainHoney(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): Boolean =
			store.honeyWithin(minX, minY, minZ, maxX, maxY, maxZ)

		override fun isKnown(x: Int, y: Int, z: Int): Boolean = owner.isKnown(x, y, z)

		override fun isUnknown(x: Int, y: Int, z: Int): Boolean = owner.isUnknown(x, y, z)

		override fun classifySection(sectionX: Int, sectionY: Int, sectionZ: Int, planes: Array<LongArray>) {
			if (!classifySectionIn(sectionX, sectionY, sectionZ, planes, ::at)) {
				super.classifySection(sectionX, sectionY, sectionZ, planes)
			}
		}

		private fun at(key: Long): ImmutableSnapshotSection? {
			val journal = journal
			if (journal != null) {
				val version = journal.version
				if (version != cachedVersion) {
					cachedVersion = version
					filled = 0L
				}
			} else {
				val current = owner.revision
				if (current !== cached) {
					cached = current
					filled = 0L
				}
			}
			val slot = (((key ushr 42).toInt() and 3) shl 4) or ((key.toInt() and 3) shl 2) or ((key ushr 20).toInt() and 3)
			if (filled and (1L shl slot) != 0L && keys[slot] == key) return sections[slot]
			val section = sectionAt(key)
			keys[slot] = key
			sections[slot] = section
			filled = filled or (1L shl slot)
			return section
		}
	}

	class TrackedSnapshotSimulationEnvironment private constructor(
		private val frameReads: HashSet<VoxelPos>,
		snapshot: SnapshotSimulationEnvironment,
	) : EditableEnvironment by snapshot.observedBy({ pos -> frameReads += VoxelPos(pos.x, pos.y, pos.z) }) {
		internal constructor(snapshot: SnapshotSimulationEnvironment) : this(HashSet(), snapshot)

		fun takeFrameDependencies(): Set<VoxelPos> =
			Collections.unmodifiableSet(HashSet(frameReads)).also { frameReads.clear() }
	}

	companion object {
		private val ENTITY = UnsupportedPhysics(UnsupportedPhysicsKind.ENTITY, "entity")

		private const val CURSOR_SLOTS = 64

		private const val LAVA_ID = "minecraft:lava"

		private const val RECALL_CHUNKS = 2

		internal fun live(
			bounds: SimulationSnapshotBounds,
			source: SectionSource,
			onExactMiss: (Long) -> Unit,
		): SnapshotSimulationEnvironment =
			SnapshotSimulationEnvironment(bounds, StoreRef(source), defaultBlock = null, onExactMiss = onExactMiss)

		internal fun streaming(
			bounds: SimulationSnapshotBounds,
			onExactMiss: (Long) -> Unit,
		): SnapshotSimulationEnvironment =
			SnapshotSimulationEnvironment(bounds, StoreRef(SectionStore.EMPTY), defaultBlock = null, onExactMiss = onExactMiss)

		fun synthetic(
			bounds: SimulationSnapshotBounds,
			blocks: Map<BlockPos, SnapshotBlockPhysics>,
		): SnapshotSimulationEnvironment {
			blocks.keys.forEach { pos -> require(pos in bounds) { "Synthetic block $pos lies outside $bounds" } }
			return SnapshotSimulationEnvironment(bounds, ImmutableSnapshotSection.sectionsOf(blocks), SnapshotBlockPhysics.AIR)
		}
	}
}
